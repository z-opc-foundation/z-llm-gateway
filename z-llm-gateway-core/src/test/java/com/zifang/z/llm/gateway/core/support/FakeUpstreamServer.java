package com.zifang.z.llm.gateway.core.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地假上游 — 一个只认 OpenAI 兼容协议的 HTTP 服务.
 *
 * <p>存在的理由: 真实上游 E2E 只在配了 key 的环境能跑, 其余 vendor 没有"真连通"的证据;
 * 这里起一个本地 HTTP 服务, 让网关**按真实协议**发请求、按真实响应回转 ——
 * 覆盖到的是 HTTP 层 (路径、鉴权头、请求体形状、响应解析、SSE 分帧), 而不只是
 * 进程内的假 provider。响应里的 usage 也是可断言的, 因此计量链路能被验证。
 */
public class FakeUpstreamServer implements AutoCloseable {

    private final HttpServer server;
    private final List<String> requestBodies = new CopyOnWriteArrayList<>();
    private final List<String> authHeaders = new CopyOnWriteArrayList<>();
    private final AtomicInteger callCount = new AtomicInteger();

    public FakeUpstreamServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handleChat);
        server.setExecutor(null);
        server.start();
    }

    /** 上游 base URL (kernel provider 会往 {base}/chat/completions 发). */
    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    public int callCount() {
        return callCount.get();
    }

    public List<String> requestBodies() {
        return requestBodies;
    }

    public String lastRequestBody() {
        return requestBodies.isEmpty() ? null : requestBodies.get(requestBodies.size() - 1);
    }

    public String lastAuthorizationHeader() {
        return authHeaders.isEmpty() ? null : authHeaders.get(authHeaders.size() - 1);
    }

    private void handleChat(HttpExchange exchange) throws IOException {
        callCount.incrementAndGet();
        String body = read(exchange.getRequestBody());
        requestBodies.add(body);
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        authHeaders.add(auth == null ? "" : auth);

        if (body.contains("\"stream\":true")) {
            respondSse(exchange);
            return;
        }
        String json = "{\"id\":\"chatcmpl-fake-1\",\"object\":\"chat.completion\","
                + "\"created\":1700000000,\"model\":\"gpt-4o\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                + "\"content\":\"fake upstream reply\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7,\"total_tokens\":18}}";
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }

    private void respondSse(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            write(out, "data: {\"id\":\"chatcmpl-fake-1\",\"object\":\"chat.completion.chunk\","
                    + "\"created\":1700000000,\"model\":\"gpt-4o\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\","
                    + "\"content\":\"fake \"},\"finish_reason\":null}]}");
            write(out, "data: {\"id\":\"chatcmpl-fake-1\",\"object\":\"chat.completion.chunk\","
                    + "\"created\":1700000000,\"model\":\"gpt-4o\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"streamed reply\"},"
                    + "\"finish_reason\":null}]}");
            write(out, "data: {\"id\":\"chatcmpl-fake-1\",\"object\":\"chat.completion.chunk\","
                    + "\"created\":1700000000,\"model\":\"gpt-4o\","
                    + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7,\"total_tokens\":18}}");
            write(out, "data: [DONE]");
        }
    }

    private static void write(OutputStream out, String line) throws IOException {
        out.write((line + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static String read(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) > 0) {
            buf.write(chunk, 0, n);
        }
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
