package io.github.internetbugs.localainotif;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Offline contract, using a real org.json implementation on the JVM and no Android stubs. */
public final class OnlineClientContractTest {
    private static final String ENDPOINT = "https://gateway.invalid";
    private static final String MODEL = "fixture-model";
    private static final String KEY = "fixture-key";
    private static final String PROMPT = "样例明文\n\"测试\"";
    private static final int TIMEOUT_MS = 10_000;
    private static final String SESSION = "nf_0123456789abcdef0123456789abcdef";

    public static void main(String[] args) throws Exception {
        urls();
        openCode();
        reasoningEffort();
        requestAndOutput();
        responseShapes();
        failures();
        bounds();
        cancelBeforeConnect();
        cancelWhileOpening();
        cancelActiveWithoutBlocking();
        System.out.println("OnlineClient contract passed");
    }

    private static void urls() {
        for (String suffix : new String[] {"", "/", "/v1", "/v1/"}) {
            equal(ENDPOINT + "/v1/chat/completions", OnlineClient.validateUrl(ENDPOINT + suffix));
        }
        equal("https://Gateway.invalid:443/custom%2Fpath/chat/completions/",
                OnlineClient.validateUrl(" HTTPS://Gateway.invalid:443/custom%2Fpath/chat/completions/ "));
        check(OnlineClient.sameOrigin(ENDPOINT + "/v1", "HTTPS://GATEWAY.invalid:443/other"));
        check(!OnlineClient.sameOrigin(ENDPOINT, ENDPOINT + ":8443"));
        check(!OnlineClient.sameOrigin(ENDPOINT, "https://different.invalid"));
        check(!OnlineClient.sameOrigin(ENDPOINT, "http://gateway.invalid"));
        check(!OnlineClient.sameOrigin(ENDPOINT, null));
        for (String invalid : new String[] {null, "", "http://gateway.invalid", "//gateway.invalid",
                "https:///v1", "https://name:pass@gateway.invalid", ENDPOINT + "?", ENDPOINT + "#",
                ENDPOINT + "?token=fixture-key", ENDPOINT + ":0", ENDPOINT + ":65536",
                ENDPOINT + ":", "https://gateway.invalid\\@different.invalid/", ENDPOINT + "/" + "a".repeat(2048)}) {
            try {
                OnlineClient.validateUrl(invalid);
                throw new AssertionError("Invalid URL accepted");
            } catch (IllegalArgumentException failure) {
                equal("Invalid HTTPS endpoint", failure.getMessage());
                check(failure.getCause() == null);
            }
        }
    }

    private static void requestAndOutput() throws Exception {
        FakeConnection connection = fake(200, reply("stop",
                " <THINK>internal <analysis>nested</analysis></THINK> 结果 <think>tail"));
        OnlineClient client = new OnlineClient(endpoint -> {
            equal(ENDPOINT + "/v1/chat/completions", endpoint.toExternalForm());
            return connection;
        });
        equal("结果", generate(client));
        equal(1, connection.outputCalls.get());
        equal(1, connection.statusCalls.get());
        equal(1, connection.disconnects.get());
        equal("POST", connection.requestMethod);
        check(connection.getDoOutput());
        check(!connection.getInstanceFollowRedirects());
        check(!connection.getUseCaches());
        check(connection.getConnectTimeout() > 0 && connection.getConnectTimeout() <= TIMEOUT_MS);
        check(connection.getReadTimeout() > 0 && connection.getReadTimeout() <= TIMEOUT_MS);
        equal("application/json; charset=utf-8", connection.getRequestProperty("Content-Type"));
        equal("Bearer " + KEY, connection.getRequestProperty("Authorization"));
        equal(connection.output.size(), connection.requestLength);
        String json = connection.output.toString(StandardCharsets.UTF_8);
        check(!json.contains(KEY));
        JSONObject request = new JSONObject(json);
        equal(5, request.length());
        equal(MODEL, request.getString("model"));
        equal(64, request.getInt("max_tokens"));
        equal(0.2d, request.getDouble("temperature"));
        check(!request.getBoolean("stream"));
        JSONArray messages = request.getJSONArray("messages");
        equal(1, messages.length());
        JSONObject message = messages.getJSONObject(0);
        equal(2, message.length());
        equal("user", message.getString("role"));
        equal(PROMPT, message.getString("content"));
        expectFailure("config", () -> generate(client));

        equal("answer", generate(using(fake(200, reply("stop", "implicit reasoning</think>answer")))));
        equal("first  last", generate(using(fake(200,
                reply("stop", "first <think>one</think><THINKING any=\"value\">two</THINKING> last")))));
    }

    private static void failures() throws Exception {
        for (int status : new int[] {301, 302, 307, 308, 400, 401, 403, 404, 422, 429, 500, 503}) {
            FakeConnection connection = fake(status, "sensitive error body");
            String code = switch (status) {
                case 401, 403 -> "auth";
                case 429 -> "rate";
                case 500, 503 -> "server";
                default -> "invalid";
            };
            expectFailure(code, () -> generate(using(connection)));
            equal(1, connection.statusCalls.get());
            equal(0, connection.inputCalls.get());
            equal(1, connection.disconnects.get());
        }

        for (String invalid : new String[] {"", "{}", "[]", "{not JSON", reply("stop", "answer") + "{}",
                reply("stop", "answer").replace('"', '\''), reply("stop", "answer") + "\u0000",
                reply("content_filter", "partial answer"),
                reply("tool_calls", "partial answer"), reply(false, "answer"), reply(JSONObject.NULL, "answer"),
                reply("stop", "<think>reasoning</think>"), reply("stop", "<think>unclosed reasoning"),
                "[".repeat(500) + "]".repeat(500)}) {
            expectFailure("invalid", () -> generate(using(fake(200, invalid))));
        }
        FakeConnection malformedUtf8 = new FakeConnection(new URL(ENDPOINT), 200,
                new byte[] {(byte) 0xc3, 0x28});
        expectFailure("invalid", () -> generate(using(malformedUtf8)));
        expectFailure("network", () -> generate(new OnlineClient(endpoint -> {
            throw new IOException("sensitive URL and credentials must not escape");
        })));
        expectFailure("timeout", () -> generate(new OnlineClient(endpoint -> {
            throw new SocketTimeoutException("sensitive URL and credentials must not escape");
        })));
    }

    private static void responseShapes() throws Exception {
        String parts = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":["
                + "{\"type\":\"text\",\"text\":\"第一段\"},{\"type\":\"text\",\"text\":\"第二段\"}]}}]}";
        equal("第一段第二段", generate(using(fake(200, parts))));
        equal("answer", generate(using(fake(200, "{\"choices\":[{\"message\":{\"content\":\"answer\"}}]}"))));
        equal("partial answer", generate(using(fake(200, reply("length", "partial answer")))));
        expectFailure("truncated", () -> generate(using(fake(200, reply("length", "   ")))));
        expectFailure("empty", () -> generate(using(fake(200, reply("stop", "   \n")))));
        expectFailure("format", () -> generate(using(fake(200, reply("stop", 123)))));
        expectFailure("format", () -> generate(using(fake(200, reply("stop", new JSONObject().put("text", "answer"))))));
        expectFailure("empty", () -> generate(using(fake(200, reply("stop", JSONObject.NULL)))));
        expectFailure("empty", () -> generate(using(fake(200,
                "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"reasoning_content\":\"secret\"}}]}"))));
        String events = "data: {\"choices\":[{\"delta\":{\"content\":\"你\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"好\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n";
        equal("你好", generate(using(fake(200, events))));
        String cut = "data: {\"choices\":[{\"delta\":{\"content\":\"半\"},\"finish_reason\":\"length\"}]}\n";
        equal("半", generate(using(fake(200, cut))));
        String blankCut = "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}\n";
        expectFailure("truncated", () -> generate(using(fake(200, blankCut))));
    }

    private static void bounds() throws Exception {
        OnlineClient.ConnectionFactory noConnection = endpoint -> {
            throw new AssertionError("Invalid request should not open a connection");
        };
        expectFailure("timeout", () -> new OnlineClient(noConnection).generate(
                ENDPOINT, MODEL, KEY, PROMPT, 64, 0.2d, 0));
        expectFailure("config", () -> new OnlineClient(noConnection).generate(
                "http://gateway.invalid", MODEL, KEY, PROMPT, 64, 0.2d, TIMEOUT_MS));
        expectFailure("config", () -> new OnlineClient(noConnection).generate(
                ENDPOINT, MODEL, "key\r\ninjected-header: value", PROMPT, 64, 0.2d, TIMEOUT_MS));
        expectFailure("invalid", () -> new OnlineClient(noConnection).generate(
                ENDPOINT, MODEL, KEY, "界".repeat(48 * 1024 / 3), 64, 0.2d, TIMEOUT_MS));

        FakeConnection declared = fake(200, reply("stop", "answer"));
        declared.declaredBytes = 32 * 1024 + 1;
        expectFailure("invalid", () -> generate(using(declared)));
        equal(0, declared.inputCalls.get());

        String response = reply("stop", "answer");
        String atLimit = response + " ".repeat(32 * 1024 - response.getBytes(StandardCharsets.UTF_8).length);
        equal("answer", generate(using(fake(200, atLimit))));
        FakeConnection streaming = fake(200, atLimit + " ".repeat(100));
        expectFailure("invalid", () -> generate(using(streaming)));
        equal(32 * 1024 + 1, streaming.bytesRead);
    }

    private static void cancelBeforeConnect() throws Exception {
        OnlineClient client = new OnlineClient(endpoint -> {
            throw new AssertionError("Pre-cancelled request opened a connection");
        });
        client.cancel();
        client.cancel();
        expectFailure("cancelled", () -> generate(client));
    }

    private static void cancelWhileOpening() throws Exception {
        CountDownLatch opening = new CountDownLatch(1);
        CountDownLatch publishConnection = new CountDownLatch(1);
        FakeConnection connection = fake(200, reply("stop", "answer"));
        OnlineClient client = new OnlineClient(endpoint -> {
            opening.countDown();
            await(publishConnection);
            return connection;
        });
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = runInWorker(workerFailure, () -> expectFailure("cancelled", () -> generate(client)));
        try {
            await(opening);
            client.cancel();
        } finally {
            publishConnection.countDown();
        }
        finish(worker, workerFailure);
        equal(0, connection.outputCalls.get());
        equal(1, connection.disconnects.get());
    }

    private static void cancelActiveWithoutBlocking() throws Exception {
        CountDownLatch readingStatus = new CountDownLatch(1);
        CountDownLatch cancelReturned = new CountDownLatch(1);
        CountDownLatch disconnectEntered = new CountDownLatch(1);
        CountDownLatch releaseDisconnect = new CountDownLatch(1);
        CountDownLatch disconnected = new CountDownLatch(1);
        FakeConnection connection = new FakeConnection(new URL(ENDPOINT), 200, new byte[0]) {
            @Override public int getResponseCode() throws IOException {
                readingStatus.countDown();
                await(disconnected);
                throw new IOException("cancel interrupted the connection");
            }

            @Override public void disconnect() {
                super.disconnect();
                disconnectEntered.countDown();
                await(releaseDisconnect);
                disconnected.countDown();
            }
        };
        OnlineClient client = using(connection);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        AtomicReference<Throwable> cancelFailure = new AtomicReference<>();
        Thread requestThread = runInWorker(workerFailure, () -> expectFailure("cancelled", () -> generate(client)));
        await(readingStatus);
        Thread cancelThread = runInWorker(cancelFailure, () -> {
            client.cancel();
            client.cancel();
            cancelReturned.countDown();
        });
        try {
            await(disconnectEntered);
            await(cancelReturned);
        } finally {
            releaseDisconnect.countDown();
        }
        finish(cancelThread, cancelFailure);
        finish(requestThread, workerFailure);
        equal(1, connection.disconnects.get());
        equal(0, connection.inputCalls.get());
    }

    private static String generate(OnlineClient client) throws OnlineClient.Failure {
        return client.generate(ENDPOINT, MODEL, KEY, PROMPT, 64, 0.2d, TIMEOUT_MS, SESSION);
    }

    private static String generate(OnlineClient client, String endpoint,
            OnlineStore.Effort effort) throws OnlineClient.Failure {
        return client.generate(endpoint, MODEL, KEY, PROMPT, 64, 0.2d, TIMEOUT_MS, SESSION, effort);
    }

    private static void reasoningEffort() throws Exception {
        FakeConnection generic = fake(200, reply("stop", "答案"));
        equal("答案", generate(using(generic), ENDPOINT, OnlineStore.Effort.MEDIUM));
        equal("medium", new JSONObject(generic.output.toString(StandardCharsets.UTF_8)).getString("reasoning_effort"));

        FakeConnection openCode = fake(200, reply("stop", "答案"));
        equal("答案", generate(using(openCode), "https://opencode.ai/inference/go", OnlineStore.Effort.HIGH));
        JSONObject openCodeBody = new JSONObject(openCode.output.toString(StandardCharsets.UTF_8));
        equal("high", openCodeBody.getString("reasoning_effort"));
        check(!openCodeBody.has("temperature"));

        FakeConnection deepSeekOff = fake(200, reply("stop", "答案"));
        generate(using(deepSeekOff), "https://api.deepseek.com", OnlineStore.Effort.OFF);
        JSONObject offBody = new JSONObject(deepSeekOff.output.toString(StandardCharsets.UTF_8));
        equal("disabled", offBody.getJSONObject("thinking").getString("type"));
        check(!offBody.has("reasoning_effort"));

        FakeConnection deepSeekHigh = fake(200, reply("stop", "答案"));
        generate(using(deepSeekHigh), "https://api.deepseek.com", OnlineStore.Effort.HIGH);
        equal("max", new JSONObject(deepSeekHigh.output.toString(StandardCharsets.UTF_8))
                .getString("reasoning_effort"));

        FakeConnection miniMaxOff = fake(200, reply("stop", "答案"));
        generate(using(miniMaxOff), "https://api.minimax.io/v1", OnlineStore.Effort.OFF);
        equal("disabled", new JSONObject(miniMaxOff.output.toString(StandardCharsets.UTF_8))
                .getJSONObject("thinking").getString("type"));

        FakeConnection rejected = fake(400,
                "{\"error\":{\"type\":\"invalid_request_error\",\"param\":\"reasoning_effort\"}}");
        FakeConnection accepted = fake(200, reply("stop", "好"));
        AtomicInteger attempts = new AtomicInteger();
        equal("好", new OnlineClient(endpoint -> attempts.getAndIncrement() == 0 ? rejected : accepted)
                .generate(ENDPOINT, MODEL, KEY, PROMPT, 64, 0.2d, TIMEOUT_MS, SESSION, OnlineStore.Effort.HIGH));
        check(new JSONObject(rejected.output.toString(StandardCharsets.UTF_8)).has("reasoning_effort"));
        check(!new JSONObject(accepted.output.toString(StandardCharsets.UTF_8)).has("reasoning_effort"));
    }

    private static void openCode() throws Exception {
        String go = "https://opencode.ai/inference/go";
        equal(go + "/openai/v1/chat/completions", OnlineClient.validateUrl(go));
        equal(go + "/openai/v1/chat/completions", OnlineClient.validateUrl(go + "/"));
        equal(go + "/openai/v1/chat/completions", OnlineClient.validateUrl(go + "/openai/v1"));
        equal(go + "/openai/v1/chat/completions", OnlineClient.validateUrl(go + "/v1/"));
        equal(go + "/openai/v1/chat/completions", OnlineClient.validateUrl(go + "/openai/v1/chat/completions"));
        equal("https://opencode.ai/inference/openai/v1/chat/completions",
                OnlineClient.validateUrl("https://opencode.ai/inference"));
        check(OnlineClient.isOpenCode(go) && OnlineClient.isOpenCode("HTTPS://OpenCode.ai/inference"));
        check(!OnlineClient.isOpenCode(ENDPOINT) && !OnlineClient.isOpenCode("https://opencode.ai.invalid"));
        check(OnlineClient.newSessionId().matches("nf_[0-9a-f]{32}")
                && !OnlineClient.newSessionId().equals(OnlineClient.newSessionId()));

        FakeConnection missing = fake(400,
                "{\"type\":\"error\",\"error\":{\"type\":\"MissingSessionID\",\"message\":\"provider secret\"}}");
        FakeConnection success = fake(200, reply("stop", "答案"));
        AtomicInteger opened = new AtomicInteger();
        String answer = new OnlineClient(endpoint -> {
            equal(go + "/openai/v1/chat/completions", endpoint.toExternalForm());
            return opened.getAndIncrement() == 0 ? missing : success;
        }).generate(go, MODEL, KEY, PROMPT, 64, 0.2d, TIMEOUT_MS, SESSION);
        equal("答案", answer);
        equal(2, opened.get());
        for (FakeConnection connection : new FakeConnection[] {missing, success}) {
            equal("LocalAiNotif/" + Config.MODULE_VERSION_NAME, connection.getRequestProperty("User-Agent"));
            equal(SESSION, connection.getRequestProperty("x-opencode-session"));
            JSONObject body = new JSONObject(connection.output.toString(StandardCharsets.UTF_8));
            check(!body.has("temperature"));
            equal(64, body.getInt("max_tokens"));
            check(!body.getBoolean("stream"));
            equal(4, body.length());
        }

        FakeConnection repeated = fake(400,
                "{\"type\":\"error\",\"error\":{\"type\":\"MissingSessionID\"}}");
        FakeConnection repeatedAgain = fake(400,
                "{\"type\":\"error\",\"error\":{\"type\":\"MissingSessionID\"}}");
        AtomicInteger attempts = new AtomicInteger();
        expectFailure("session", () -> new OnlineClient(
                endpoint -> attempts.getAndIncrement() == 0 ? repeated : repeatedAgain)
                .generate(go, MODEL, KEY, PROMPT, 64, 0.2d, TIMEOUT_MS, SESSION));
        equal(2, attempts.get());

        for (Object[] row : new Object[][] {
                {400, "{\"type\":\"error\",\"error\":{\"type\":\"MissingSessionID\"}}", "session"},
                {403, "{\"error\":{\"type\":\"EntitlementError\"}}", "entitlement"},
                {401, "{\"error\":{\"type\":\"authentication_error\"}}", "auth"},
                {400, "{\"error\":{\"type\":\"model_rejected_request\"}}", "rejected"},
                {429, "{}", "rate"}, {503, "{}", "server"}}) {
            int status = (int) row[0];
            FakeConnection first = fake(status, (String) row[1]);
            FakeConnection fallback = fake(status, (String) row[1]);
            AtomicInteger calls = new AtomicInteger();
            expectFailure((String) row[2], () -> new OnlineClient(
                    endpoint -> calls.getAndIncrement() == 0 ? first : fallback)
                    .generate(go, MODEL, KEY, PROMPT, 64, 0.2d, TIMEOUT_MS, SESSION));
        }
    }

    private static OnlineClient using(FakeConnection connection) {
        return new OnlineClient(endpoint -> connection);
    }

    static FakeConnection fake(int status, String body) {
        try {
            return new FakeConnection(new URL(ENDPOINT), status, body.getBytes(StandardCharsets.UTF_8));
        } catch (java.net.MalformedURLException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static String reply(Object finish, Object content) throws Exception {
        JSONObject message = new JSONObject().put("content", content).put("reasoning_content", "not an answer");
        JSONObject choice = new JSONObject().put("finish_reason", finish).put("message", message);
        return new JSONObject().put("choices", new JSONArray().put(choice)).toString();
    }

    @FunctionalInterface
    private interface Action { void run() throws Exception; }

    private static void expectFailure(String code, Action action) throws Exception {
        try {
            action.run();
            throw new AssertionError("Expected failure: " + code);
        } catch (OnlineClient.Failure actual) {
            equal(code, actual.code);
            equal(code, actual.getMessage());
            check(actual.getCause() == null && actual.getSuppressed().length == 0);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(3, TimeUnit.SECONDS));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private static Thread runInWorker(AtomicReference<Throwable> failure, Action action) {
        Thread worker = new Thread(() -> {
            try {
                action.run();
            } catch (Throwable unexpected) {
                failure.set(unexpected);
            }
        });
        worker.setDaemon(true);
        worker.start();
        return worker;
    }

    private static void finish(Thread worker, AtomicReference<Throwable> failure) throws Exception {
        worker.join(3_000);
        check(!worker.isAlive());
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + " but was " + actual);
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Contract assertion failed");
    }

    static class FakeConnection extends HttpURLConnection {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final AtomicInteger outputCalls = new AtomicInteger();
        final AtomicInteger inputCalls = new AtomicInteger();
        final AtomicInteger errorCalls = new AtomicInteger();
        final AtomicInteger statusCalls = new AtomicInteger();
        final AtomicInteger disconnects = new AtomicInteger();
        private final int status;
        private final byte[] response;
        String requestMethod;
        int requestLength;
        long declaredBytes = -1;
        int bytesRead;

        FakeConnection(URL url, int status, byte[] response) {
            super(url);
            this.status = status;
            this.response = response;
        }

        @Override public void connect() { throw new AssertionError("Fake must never connect"); }
        @Override public void disconnect() { disconnects.incrementAndGet(); }
        @Override public boolean usingProxy() { return false; }
        @Override public void setRequestMethod(String method) { requestMethod = method; }
        @Override public void setFixedLengthStreamingMode(int length) { requestLength = length; }
        @Override public long getContentLengthLong() { return declaredBytes; }
        @Override public InputStream getErrorStream() {
            errorCalls.incrementAndGet();
            return new ByteArrayInputStream(response);
        }

        @Override public OutputStream getOutputStream() {
            outputCalls.incrementAndGet();
            return output;
        }

        @Override public int getResponseCode() throws IOException {
            statusCalls.incrementAndGet();
            return status;
        }

        @Override public InputStream getInputStream() {
            inputCalls.incrementAndGet();
            return new ByteArrayInputStream(response) {
                @Override public int read(byte[] buffer, int offset, int length) {
                    int read = super.read(buffer, offset, length);
                    if (read > 0) bytesRead += read;
                    return read;
                }
            };
        }
    }
}
