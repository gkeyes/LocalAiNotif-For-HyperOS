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
    private static final int MAX_JSON_DEPTH = 64;
    private static final String DEFAULT_PATH = "/v1/chat/completions";
    private static final Pattern THINKING_TAG = Pattern.compile(
            "<(/?)(think(?:ing)?|analysis|reasoning)(?=[\\s/>]|$)[^>]*(?:>|$)",
            Pattern.CASE_INSENSITIVE);

    private final ConnectionFactory factory;
    private final AtomicBoolean used = new AtomicBoolean();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicReference<HttpURLConnection> active = new AtomicReference<>();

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
        String path = uri.getRawPath();
        if (path.isEmpty() || "/".equals(path) || "/v1".equals(path) || "/v1/".equals(path)) {
            path = DEFAULT_PATH;
        }
        return "https://" + uri.getRawAuthority() + path;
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
        long started = System.nanoTime();
        if (cancelled.get()) throw new Failure("cancelled");
        if (!used.compareAndSet(false, true)) throw new Failure("config");
        if (timeoutMs <= 0) throw new Failure("timeout");
        long deadline = started + timeoutMs * 1_000_000L;

        URL endpoint;
        try {
            endpoint = new URL(validateUrl(url));
        } catch (IOException | IllegalArgumentException invalid) {
            throw new Failure("config");
        }
        byte[] payload = requestBody(model, key, prompt, maxTokens, temperature);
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
            if (status == 401 || status == 403) throw new Failure("auth");
            if (status == 429) throw new Failure("rate");
            if (status >= 500 && status < 600) throw new Failure("server");
            if (status < 200 || status >= 300) throw new Failure("invalid");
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
            int maxTokens, double temperature) throws Failure {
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
                    .put("temperature", temperature).put("messages", new JSONArray().put(message))
                    .put("stream", false);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            if (payload.length > MAX_REQUEST_BYTES) throw new Failure("invalid");
            return payload;
        } catch (JSONException invalid) {
            throw new Failure("config");
        }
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

    private static String parseAnswer(byte[] response) throws Failure {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response)).toString();
            new JsonSyntax(text).check();
            JSONObject root = new JSONObject(text);
            if (!root.isNull("error")) throw new Failure("invalid");
            JSONArray choices = root.optJSONArray("choices");
            JSONObject choice = choices == null ? null : choices.optJSONObject(0);
            if (choice == null || !"stop".equals(choice.opt("finish_reason"))) throw new Failure("invalid");
            JSONObject message = choice.optJSONObject("message");
            if (message == null || !(message.opt("content") instanceof String)) throw new Failure("invalid");
            String answer = stripThinking((String) message.opt("content"));
            if (answer.isBlank()) throw new Failure("invalid");
            return answer;
        } catch (CharacterCodingException | JSONException invalid) {
            throw new Failure("invalid");
        }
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
