package io.github.internetbugs.localainotif;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single-use HTTPS chat-completions transport. Never logs request or server data.
 * Reference for endpoint normalization and bounded chat completions: An8andex's HyperDigest,
 * SummaryApiClient (GPL-3.0), https://github.com/An8andex/LocalAiNotif-For-HyperOS.
 */
final class OnlineClient {
    private static final int MAX_REQUEST_BYTES = 48 * 1024;
    private static final int MAX_RESPONSE_BYTES = 32 * 1024;
    private static final int MAX_ERROR_BYTES = 8 * 1024;
    private static final int MAX_JSON_DEPTH = 64;
    private static final String DEFAULT_PATH = "/v1/chat/completions";
    private static final String OPEN_CODE_HOST = "opencode.ai";
    private static final Pattern SESSION_HEADER_VALUE = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern THINKING_TAG = Pattern.compile(
            "<(/?)(think(?:ing)?|analysis|reasoning)(?=[\\s/>]|$)[^>]*(?:>|$)",
            Pattern.CASE_INSENSITIVE);

    private final ConnectionFactory factory;
    private final AtomicBoolean used = new AtomicBoolean();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicReference<HttpURLConnection> active = new AtomicReference<>();
    private String lastRequest = "", lastReasoning = "";

    /** Last bounded request body and reply reasoning, for the synthetic settings test only. */
    record Probe(String request, String reasoning, String answer, String failure) {}

    @FunctionalInterface
    interface ConnectionFactory {
        HttpURLConnection open(URL endpoint) throws IOException;
    }

    OnlineClient() {
        this(endpoint -> (HttpURLConnection) endpoint.openConnection());
    }

    OnlineClient(ConnectionFactory factory) {
        this.factory = factory;
    }

    static String validateUrl(String raw) throws IllegalArgumentException {
        URI uri = parseUrl(raw);
        String path = openCodePath(uri);
        return "https://" + uri.getRawAuthority() + path;
    }

    private static String openCodePath(URI uri) {
        String path = uri.getRawPath();
        if (path.isEmpty() || "/".equals(path) || "/v1".equals(path) || "/v1/".equals(path)) {
            return DEFAULT_PATH;
        }
        if (!OPEN_CODE_HOST.equalsIgnoreCase(uri.getHost())) return path;
        // OpenCode documents .../inference[/go]/openai/v1/chat/completions; accept the
        // base URLs people actually paste and never guess any other custom path.
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if ("/inference".equals(path) || "/inference/go".equals(path)) {
            return path + "/openai/v1/chat/completions";
        }
        if (path.endsWith("/openai/v1")) return path + "/chat/completions";
        if (path.matches("/inference(?:/go)?/v1")) {
            return path.substring(0, path.length() - "/v1".length()) + "/openai/v1/chat/completions";
        }
        return path;
    }

    static boolean isOpenCode(String raw) {
        try {
            return OPEN_CODE_HOST.equalsIgnoreCase(parseUrl(raw).getHost());
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    /** Opaque, random and prefixed by this app so it never impersonates OpenCode's own IDs. */
    static String newSessionId() {
        byte[] random = new byte[16];
        RANDOM.nextBytes(random);
        StringBuilder id = new StringBuilder("nf_");
        for (byte value : random) {
            id.append(Character.forDigit((value >> 4) & 0xf, 16)).append(Character.forDigit(value & 0xf, 16));
        }
        return id.toString();
    }

    static boolean sameOrigin(String first, String second) {
        try {
            URI a = parseUrl(first);
            URI b = parseUrl(second);
            return a.getHost().equalsIgnoreCase(b.getHost()) && effectivePort(a) == effectivePort(b);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static URI parseUrl(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.length() <= 2048) {
            try {
                URI uri = new URI(value);
                if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                        && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                        && uri.getRawFragment() == null && !uri.getRawAuthority().endsWith(":")
                        && uri.getPort() != 0 && uri.getPort() <= 65535) {
                    return uri;
                }
            } catch (URISyntaxException invalid) {
                // Never propagate an exception containing the original endpoint.
            }
        }
        throw new IllegalArgumentException("Invalid HTTPS endpoint");
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() < 0 ? 443 : uri.getPort();
    }

    static final class Failure extends Exception {
        private static final long serialVersionUID = 1L;

        final String code;

        private Failure(String code) {
            super(code, null, false, false);
            this.code = code;
        }
    }

    String generate(String url, String model, String key, String prompt,
            int maxTokens, double temperature, int timeoutMs) throws Failure {
        return generate(url, model, key, prompt, maxTokens, temperature, timeoutMs, null);
    }

    String generate(String url, String model, String key, String prompt,
            int maxTokens, double temperature, int timeoutMs, String sessionId) throws Failure {
        return generate(url, model, key, prompt, maxTokens, temperature, timeoutMs, sessionId, null);
    }

    String generate(String url, String model, String key, String prompt,
            int maxTokens, double temperature, int timeoutMs, String sessionId,
            OnlineStore.Effort effort) throws Failure {
        long started = System.nanoTime();
        if (cancelled.get()) throw new Failure("cancelled");
        if (!used.compareAndSet(false, true)) throw new Failure("config");
        if (timeoutMs <= 0) throw new Failure("timeout");
        long deadline = started + timeoutMs * 1_000_000L;

        URL endpoint;
        boolean openCode;
        try {
            endpoint = new URL(validateUrl(url));
            openCode = OPEN_CODE_HOST.equalsIgnoreCase(endpoint.getHost());
        } catch (IOException | IllegalArgumentException invalid) {
            throw new Failure("config");
        }
        String session = openCode
                ? sessionId != null && SESSION_HEADER_VALUE.matcher(sessionId).matches() ? sessionId : newSessionId()
                : null;
        boolean temperatureField = !openCode;
        boolean reasoning = effort != null;
        for (int attempt = 0; ; attempt++) {
            try {
                return attempt(endpoint, model, key, prompt, maxTokens, temperature,
                        temperatureField, session, reasoning ? effort : null, deadline);
            } catch (Failure failed) {
                // MissingSessionID can be retried once; official endpoints already omit the
                // sampling fields that reasoning models reject. A rejected reasoning field is
                // dropped once rather than losing the whole answer.
                boolean retry = attempt == 0 && !cancelled.get() && deadline - System.nanoTime() > 0
                        && (("session".equals(failed.code) && session != null)
                        || ("rejected".equals(failed.code) && reasoning));
                if (!retry) throw failed;
                if ("rejected".equals(failed.code)) reasoning = false;
            }
        }
    }

    Probe probe(String url, String model, String key, String prompt, int maxTokens,
            double temperature, int timeoutMs, String sessionId, OnlineStore.Effort effort) {
        lastRequest = "";
        lastReasoning = "";
        try {
            String answer = generate(url, model, key, prompt, maxTokens, temperature, timeoutMs, sessionId, effort);
            return new Probe(lastRequest, lastReasoning, answer, null);
        } catch (Failure failed) {
            return new Probe(lastRequest, lastReasoning, "", failed.code);
        }
    }

    private String attempt(URL endpoint, String model, String key, String prompt, int maxTokens,
            double temperature, boolean temperatureField, String session,
            OnlineStore.Effort effort, long deadline) throws Failure {
        byte[] payload = requestBody(model, key, prompt, maxTokens, temperature, temperatureField, endpoint, effort);
        lastRequest = new String(payload, StandardCharsets.UTF_8);
        remainingMs(deadline);
        HttpURLConnection connection = null;
        String answer;
        try {
            connection = factory.open(endpoint);
            active.set(connection);
            remainingMs(deadline);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setAllowUserInteraction(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty("Authorization", "Bearer " + key);
            if (session != null) {
                // Identify this client and keep one opaque session per task for routing and caching.
                connection.setRequestProperty("User-Agent", "LocalAiNotif/" + Config.MODULE_VERSION_NAME);
                connection.setRequestProperty("x-opencode-session", session);
            }
            connection.setFixedLengthStreamingMode(payload.length);
            int timeLeft = remainingMs(deadline);
            connection.setConnectTimeout(timeLeft);
            connection.setReadTimeout(timeLeft);
            remainingMs(deadline);
            try (OutputStream output = connection.getOutputStream()) {
                remainingMs(deadline);
                output.write(payload);
            }

            connection.setReadTimeout(remainingMs(deadline));
            int status = connection.getResponseCode();
            remainingMs(deadline);
            if (status < 200 || status >= 300) {
                // Read only the bounded error type; the provider's message is never kept.
                throw new Failure(errorCode(status, connection, deadline));
            }
            if (connection.getContentLengthLong() > MAX_RESPONSE_BYTES) throw new Failure("invalid");

            try (InputStream input = connection.getInputStream()) {
                answer = parseAnswer(readResponse(input, deadline));
            }
        } catch (SocketTimeoutException timeout) {
            remainingMs(deadline);
            throw new Failure("timeout");
        } catch (IOException | RuntimeException failed) {
            remainingMs(deadline);
            throw new Failure("network");
        } catch (Failure failed) {
            remainingMs(deadline);
            throw failed;
        } finally {
            if (connection != null && active.compareAndSet(connection, null)) {
                disconnectQuietly(connection);
            }
        }
        remainingMs(deadline);
        return answer;
    }

    /** Only whitelisted type names influence control flow; provider messages are never kept. */
    private String errorCode(int status, HttpURLConnection connection, long deadline) {
        String type = connection == null ? null : errorType(connection, deadline);
        if ("MissingSessionID".equals(type)) return "session";
        if ("model_rejected_request".equals(type)) return "rejected";
        if ("authentication_error".equals(type) || status == 401) return "auth";
        if ("EntitlementError".equals(type)) return "entitlement";
        if (status == 403) return "auth";
        if (status == 429) return "rate";
        if (status >= 500 && status < 600) return "server";
        return "invalid";
    }

    private String errorType(HttpURLConnection connection, long deadline) {
        try (InputStream error = connection.getErrorStream()) {
            if (error == null) return null;
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            while (body.size() < MAX_ERROR_BYTES) {
                remainingMs(deadline);
                int count = error.read(buffer, 0, Math.min(buffer.length, MAX_ERROR_BYTES - body.size()));
                if (count < 0) break;
                body.write(buffer, 0, count);
            }
            String text = StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(body.toByteArray())).toString();
            Object envelope = new JSONObject(text).opt("error");
            Object type = envelope instanceof JSONObject ? ((JSONObject) envelope).opt("type") : null;
            Object parameter = envelope instanceof JSONObject ? ((JSONObject) envelope).opt("param") : null;
            if ("invalid_request_error".equals(type) && parameter instanceof String field
                    && ("reasoning_effort".equals(field) || "thinking".equals(field) || "temperature".equals(field))) {
                return "model_rejected_request";
            }
            return type instanceof String ? (String) type : null;
        } catch (IOException | JSONException | RuntimeException | Failure unreadable) {
            return null;
        }
    }

    /** Mark cancellation immediately, even before a connection has been constructed. */
    void cancel() {
        cancelled.set(true);
        HttpURLConnection connection = active.getAndSet(null);
        if (connection != null) {
            // disconnect() can take an internal HTTP/socket lock; never call it on the caller.
            Thread cleanup = new Thread(() -> disconnectQuietly(connection), "online-api-cancel");
            cleanup.setDaemon(true);
            cleanup.start();
        }
    }

    private int remainingMs(long deadline) throws Failure {
        if (cancelled.get() || Thread.currentThread().isInterrupted()) throw new Failure("cancelled");
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new Failure("timeout");
        return (int) ((nanos + 999_999L) / 1_000_000L);
    }

    private static void disconnectQuietly(HttpURLConnection connection) {
        try {
            connection.disconnect();
        } catch (RuntimeException ignored) {
            // Best effort; do not surface platform messages or overwrite the original failure.
        }
    }

    private static byte[] requestBody(String model, String key, String prompt,
            int maxTokens, double temperature, boolean temperatureField, URL endpoint,
            OnlineStore.Effort effort) throws Failure {
        if (model == null || model.isBlank() || prompt == null || prompt.isBlank()
                || maxTokens <= 0 || !Double.isFinite(temperature)
                || key == null || key.isEmpty()) {
            throw new Failure("config");
        }
        for (int i = 0; i < key.length(); i++) {
            if (key.charAt(i) <= ' ' || key.charAt(i) > '~') throw new Failure("config");
        }
        if (model.length() > MAX_REQUEST_BYTES || prompt.length() > MAX_REQUEST_BYTES) {
            throw new Failure("invalid");
        }
        try {
            JSONObject message = new JSONObject().put("role", "user").put("content", prompt);
            JSONObject body = new JSONObject().put("model", model).put("max_tokens", maxTokens)
                    .put("messages", new JSONArray().put(message)).put("stream", false);
            // Some reasoning models reject sampling fields outright; default is safer.
            if (temperatureField) body.put("temperature", temperature);
            reasoning(body, endpoint, effort);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            if (payload.length > MAX_REQUEST_BYTES) throw new Failure("invalid");
            return payload;
        } catch (JSONException invalid) {
            throw new Failure("config");
        }
    }

    /** One control, mapped to what each named provider actually accepts. */
    private static void reasoning(JSONObject body, URL endpoint, OnlineStore.Effort effort) throws JSONException {
        if (effort == null) return;
        String host = endpoint.getHost() == null ? "" : endpoint.getHost().toLowerCase(Locale.ROOT);
        boolean deepSeek = "deepseek.com".equals(host) || host.endsWith(".deepseek.com");
        boolean miniMax = host.contains("minimax");
        if (effort == OnlineStore.Effort.OFF) {
            if (deepSeek || miniMax) body.put("thinking", new JSONObject().put("type", "disabled"));
            else body.put("reasoning_effort", "none");
            return;
        }
        // DeepSeek accepts only low/high/max; medium maps to its high tier and high to max.
        String level = deepSeek ? switch (effort) {
            case LOW -> "low";
            case HIGH -> "max";
            default -> "high";
        } : effort.wire;
        body.put("reasoning_effort", level);
    }

    private byte[] readResponse(InputStream input, long deadline) throws IOException, Failure {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        while (true) {
            remainingMs(deadline);
            // Ask for at most one byte beyond the cap, including when the size is unknown.
            int count = input.read(buffer, 0, Math.min(buffer.length, MAX_RESPONSE_BYTES + 1 - response.size()));
            remainingMs(deadline);
            if (count < 0) return response.toByteArray();
            if (response.size() + count > MAX_RESPONSE_BYTES) throw new Failure("invalid");
            response.write(buffer, 0, count);
        }
    }

    /** Apply the same depth and grammar limit to JSON nested inside a classification answer. */
    static boolean validJson(String text) {
        try {
            new JsonSyntax(text).check();
            return true;
        } catch (Failure invalid) { return false; }
    }

    private String parseAnswer(byte[] response) throws Failure {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response)).toString();
            // Some gateways stream even when stream=false; aggregate the deltas safely.
            if (text.stripLeading().startsWith("data:")) return parseEvents(text);
            new JsonSyntax(text).check();
            JSONObject root = new JSONObject(text);
            if (!root.isNull("error")) throw new Failure("invalid");
            JSONArray choices = root.optJSONArray("choices");
            JSONObject choice = choices == null ? null : choices.optJSONObject(0);
            if (choice == null) throw new Failure("invalid");
            // Many compatible gateways omit the field; an explicit non-stop reason is a failure.
            Object finish = choice.opt("finish_reason");
            if (choice.has("finish_reason") && !"stop".equals(finish) && !"length".equals(finish))
                throw new Failure("invalid");
            JSONObject message = choice.optJSONObject("message");
            lastReasoning = reasoningText(message);
            Object rawContent = message == null ? null : message.opt("content");
            if (rawContent == null || JSONObject.NULL.equals(rawContent)) throw new Failure("empty");
            String content = textContent(rawContent);
            if (content == null) throw new Failure("format");
            String answer = stripThinking(content);
            // A length-limited reply is still usable if it has text; the task guard decides.
            if (answer.isBlank()) throw new Failure("length".equals(finish) ? "truncated"
                    : content.isBlank() ? "empty" : "invalid");
            return answer;
        } catch (CharacterCodingException | JSONException invalid) {
            throw new Failure("invalid");
        }
    }

    /** Reasoning fields are display-only; they never become the answer. */
    private static String reasoningText(JSONObject message) {
        if (message == null) return "";
        for (String field : new String[] {"reasoning_content", "reasoning"}) {
            String text = textContent(message.opt(field));
            if (text != null && !text.isBlank()) return text;
        }
        return "";
    }

    /** OpenAI-compatible content is a string, but some gateways send text parts. */
    private static String textContent(Object content) {
        if (content instanceof String) return (String) content;
        if (!(content instanceof JSONArray parts)) return null;
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            Object part = parts.opt(i);
            if (part instanceof String) {
                text.append((String) part);
            } else if (part instanceof JSONObject block) {
                Object value = block.opt("text");
                if (!(value instanceof String)) value = block.opt("content");
                if (value instanceof String) text.append((String) value);
            }
        }
        return text.toString();
    }

    /** Bounded fallback for an SSE body: only answer deltas and the final finish reason. */
    private String parseEvents(String text) throws Failure {
        StringBuilder answer = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        String finish = null;
        for (String line : text.split("\n")) {
            String stripped = line.strip();
            if (!stripped.startsWith("data:")) continue;
            String data = stripped.substring("data:".length()).strip();
            if (data.isEmpty() || "[DONE]".equals(data)) continue;
            try {
                JSONArray choices = new JSONObject(data).optJSONArray("choices");
                JSONObject choice = choices == null ? null : choices.optJSONObject(0);
                if (choice == null) continue;
                JSONObject delta = choice.optJSONObject("delta");
                String content = textContent(delta == null ? null : delta.opt("content"));
                if (content != null) answer.append(content);
                String thought = reasoningText(delta);
                if (!thought.isEmpty()) reasoning.append(thought);
                if (choice.opt("finish_reason") instanceof String reason) finish = reason;
            } catch (JSONException malformed) {
                // Ignore one malformed event; the final answer still has to pass the checks below.
            }
        }
        lastReasoning = reasoning.toString();
        String cleaned = stripThinking(answer.toString());
        if (cleaned.isBlank()) throw new Failure("length".equals(finish) ? "truncated" : "empty");
        return cleaned;
    }

    private static String stripThinking(String content) {
        Matcher tags = THINKING_TAG.matcher(content);
        ArrayDeque<String> open = new ArrayDeque<>();
        StringBuilder answer = new StringBuilder();
        int start = 0;
        while (tags.find()) {
            String name = tags.group(2).toLowerCase(Locale.ROOT);
            if (tags.group(1).isEmpty()) {
                if (open.isEmpty()) answer.append(content, start, tags.start());
                if (!tags.group().endsWith("/>")) open.push(name);
            } else if (open.isEmpty()) {
                // An unpaired closing tag can follow reasoning that was implicitly opened.
                answer.setLength(0);
            } else if (name.equals(open.peek())) {
                open.pop();
            }
            start = tags.end();
        }
        if (open.isEmpty()) answer.append(content, start, content.length());
        return answer.toString().strip();
    }

    /** Preflight strict JSON framing and bound recursion before Android's lenient parser runs. */
    private static final class JsonSyntax {
        private final String text;
        private int pos;

        JsonSyntax(String text) { this.text = text; }

        void check() throws Failure {
            value(0);
            if (next() != -1) throw new Failure("invalid");
        }

        private void value(int depth) throws Failure {
            if (depth >= MAX_JSON_DEPTH) throw new Failure("invalid");
            switch (next()) {
                case '{':
                    pos++;
                    if (take('}')) return;
                    do {
                        if (!take('"')) throw new Failure("invalid");
                        string();
                        if (!take(':')) throw new Failure("invalid");
                        value(depth + 1);
                    } while (take(','));
                    if (!take('}')) throw new Failure("invalid");
                    break;
                case '[':
                    pos++;
                    if (take(']')) return;
                    do { value(depth + 1); } while (take(','));
                    if (!take(']')) throw new Failure("invalid");
                    break;
                case '"': pos++; string(); break;
                case 't': literal("true"); break;
                case 'f': literal("false"); break;
                case 'n': literal("null"); break;
                default: number();
            }
        }

        private void string() throws Failure {
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') return;
                if (c < ' ') break;
                if (c != '\\') continue;
                if (pos == text.length()) break;
                char escape = text.charAt(pos++);
                if (escape == 'u') {
                    for (int i = 0; i < 4; i++) {
                        if (pos == text.length() || !hex(text.charAt(pos++))) throw new Failure("invalid");
                    }
                } else if ("\"\\/bfnrt".indexOf(escape) < 0) break;
            }
            throw new Failure("invalid");
        }

        private void literal(String keyword) throws Failure {
            if (!text.startsWith(keyword, pos)) throw new Failure("invalid");
            pos += keyword.length();
        }

        private void number() throws Failure {
            if (at('-')) pos++;
            if (at('0')) pos++;
            else digits();
            if (at('.')) { pos++; digits(); }
            if (at('e') || at('E')) {
                pos++;
                if (at('-') || at('+')) pos++;
                digits();
            }
        }

        private void digits() throws Failure {
            int start = pos;
            while (pos < text.length() && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') pos++;
            if (start == pos) throw new Failure("invalid");
        }

        private static boolean hex(char c) {
            return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
        }

        private boolean at(char c) { return pos < text.length() && text.charAt(pos) == c; }

        private boolean take(char c) {
            if (next() != c) return false;
            pos++;
            return true;
        }

        private int next() {
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return c;
                pos++;
            }
            return -1;
        }
    }
}
