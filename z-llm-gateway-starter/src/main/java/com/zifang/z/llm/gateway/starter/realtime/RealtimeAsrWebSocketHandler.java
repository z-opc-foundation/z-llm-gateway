package com.zifang.z.llm.gateway.starter.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zifang.z.llm.gateway.api.dto.ApiKey;
import com.zifang.z.llm.gateway.core.realtime.RealtimeAsrTarget;
import com.zifang.z.llm.gateway.core.usage.CallRecordSink;
import com.zifang.z.llm.gateway.core.usage.RealtimeAsrMeter;
import com.zifang.z.llm.gateway.core.usage.UsageLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 实时 ASR WebSocket 代理：客户端 ⇄ 网关 ⇄ 上游实时 ASR（DashScope 兼容协议）。
 *
 * <p>客户端用网关 AK 完成握手鉴权后，网关用解析到的上游 endpoint + apiKey 建连；
 * 文本事件与二进制 PCM 帧原样双向转发，并把客户端首帧 {@code run-task} 的
 * {@code payload.model} 绑定为配置的上游模型名。
 */
public class RealtimeAsrWebSocketHandler extends AbstractWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(RealtimeAsrWebSocketHandler.class);

    private static final int MAX_TEXT_BUFFER = 1024 * 1024;
    private static final int MAX_BINARY_BUFFER = 4 * 1024 * 1024;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    static final ExecutorService sendExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "z-llm-realtime-asr-send");
        t.setDaemon(true);
        return t;
    });

    private final Map<String, UpstreamConnection> connections = new ConcurrentHashMap<>();
    private final RealtimeAsrMeter meter;

    public RealtimeAsrWebSocketHandler() {
        this(null, null);
    }

    public RealtimeAsrWebSocketHandler(UsageLedger usageLedger, CallRecordSink callRecordSink) {
        this.meter = usageLedger == null && callRecordSink == null
                ? null : new RealtimeAsrMeter(usageLedger, callRecordSink);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        Object attr = session.getAttributes().get(RealtimeAsrHandshakeInterceptor.ATTR_TARGET);
        RealtimeAsrTarget target = attr instanceof RealtimeAsrTarget
                ? (RealtimeAsrTarget) attr : null;
        if (target == null) {
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        Object keyAttr = session.getAttributes().get(RealtimeAsrHandshakeInterceptor.ATTR_API_KEY);
        ApiKey apiKey = keyAttr instanceof ApiKey ? (ApiKey) keyAttr : null;
        RealtimeAsrMeter.Session meterSession = meter == null ? null : meter.start(apiKey, target);
        UpstreamConnection conn = new UpstreamConnection(session, target, meterSession);
        connections.put(session.getId(), conn);
        try {
            UpstreamListener listener = new UpstreamListener(this, conn);
            URI upstreamUri = URI.create(target.getEndpoint());
            conn.upstreamFuture = httpClient.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + target.getApiKey())
                    .buildAsync(upstreamUri, listener);
            log.info("[z-llm] Realtime ASR upstream connecting: model={}, endpoint={}",
                    target.getModel(), target.getEndpoint());
        } catch (Exception e) {
            connections.remove(session.getId());
            conn.settleMeter(true, "upstream_connect_failed");
            log.warn("[z-llm] Realtime ASR upstream connect failed: model={}, error={}",
                    target.getModel(), e.getMessage());
            closeQuietly(session, CloseStatus.SERVER_ERROR.withReason("upstream connect failed"));
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        UpstreamConnection conn = connections.get(session.getId());
        if (conn == null) {
            return;
        }
        String payload = bindRunTaskModel(message.getPayload(), conn.target.getUpstreamModel());
        conn.enqueueText(payload);
        conn.flush();
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        UpstreamConnection conn = connections.get(session.getId());
        if (conn == null) {
            return;
        }
        ByteBuffer payload = message.getPayload();
        byte[] bytes = new byte[payload.remaining()];
        payload.duplicate().get(bytes);
        conn.addAudioBytes(bytes.length);
        conn.enqueueBinary(bytes);
        conn.flush();
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.warn("[z-llm] Realtime ASR transport error: {}", exception.getMessage());
        UpstreamConnection conn = connections.remove(session.getId());
        if (conn != null) {
            conn.settleMeter(true, "transport_error");
            conn.closeUpstreamQuietly();
        }
        closeQuietly(session, CloseStatus.SERVER_ERROR);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        UpstreamConnection conn = connections.remove(session.getId());
        if (conn != null) {
            boolean failed = status != null && status.getCode() > 0
                    && status.getCode() != CloseStatus.NORMAL.getCode()
                    && status.getCode() != 1005;
            conn.settleMeter(failed, failed ? "closed_" + status.getCode() : null);
            conn.closeUpstreamQuietly();
            log.debug("[z-llm] Realtime ASR closed: model={}, status={}",
                    conn.target.getModel(), status);
        }
    }

    void forwardToClient(UpstreamConnection conn, String text) {
        WebSocketSession client = conn.client;
        try {
            synchronized (client) {
                if (client.isOpen()) {
                    client.sendMessage(new TextMessage(text));
                }
            }
        } catch (Exception e) {
            log.warn("[z-llm] Realtime ASR client text send failed: {}", e.getMessage());
            fail(conn, CloseStatus.SERVER_ERROR.withReason("client send failed"));
        }
    }

    void forwardToClient(UpstreamConnection conn, byte[] bytes) {
        WebSocketSession client = conn.client;
        try {
            synchronized (client) {
                if (client.isOpen()) {
                    client.sendMessage(new BinaryMessage(bytes));
                }
            }
        } catch (Exception e) {
            log.warn("[z-llm] Realtime ASR client binary send failed: {}", e.getMessage());
            fail(conn, CloseStatus.SERVER_ERROR.withReason("client send failed"));
        }
    }

    void onUpstreamClosed(UpstreamConnection conn, int statusCode, String reason) {
        connections.remove(conn.client.getId());
        boolean failed = statusCode > 0 && statusCode != WebSocket.NORMAL_CLOSURE && statusCode != 1005;
        conn.settleMeter(failed, failed ? "upstream_closed_" + statusCode : null);
        CloseStatus status = mapCloseStatus(statusCode, reason);
        log.debug("[z-llm] Realtime ASR upstream closed: model={}, code={}",
                conn.target.getModel(), statusCode);
        closeQuietly(conn.client, status);
    }

    void onUpstreamError(UpstreamConnection conn, Throwable error) {
        conn.settleMeter(true, "upstream_error");
        log.warn("[z-llm] Realtime ASR upstream error: model={}, error={}",
                conn.target.getModel(), error != null ? error.getMessage() : "unknown");
        connections.remove(conn.client.getId());
        conn.closeUpstreamQuietly();
        closeQuietly(conn.client, CloseStatus.SERVER_ERROR);
    }

    private void fail(UpstreamConnection conn, CloseStatus status) {
        connections.remove(conn.client.getId());
        conn.settleMeter(true, "relay_failed");
        conn.closeUpstreamQuietly();
        closeQuietly(conn.client, status);
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        if (session == null) {
            return;
        }
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.close(status);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static CloseStatus mapCloseStatus(int code, String reason) {
        if (code <= 0) {
            return CloseStatus.NORMAL;
        }
        String phrase = reason;
        if (phrase != null && phrase.length() > 120) {
            phrase = phrase.substring(0, 120);
        }
        try {
            return new CloseStatus(code, phrase);
        } catch (Exception e) {
            return CloseStatus.NORMAL;
        }
    }

    /** 把客户端首帧 run-task 的 payload.model 绑定为配置的上游模型名。 */
    static String bindRunTaskModel(String payload, String upstreamModel) {
        if (payload == null || upstreamModel == null || upstreamModel.isEmpty()
                || payload.indexOf("run-task") < 0) {
            return payload;
        }
        try {
            JsonNode root = JSON.readTree(payload);
            if (root == null || !root.isObject()) {
                return payload;
            }
            JsonNode header = root.get("header");
            if (header != null && header.isObject()
                    && "run-task".equals(header.path("action").asText())) {
                JsonNode payloadNode = root.get("payload");
                ObjectNode obj = payloadNode != null && payloadNode.isObject()
                        ? (ObjectNode) payloadNode
                        : ((ObjectNode) root).putObject("payload");
                obj.put("model", upstreamModel);
                return JSON.writeValueAsString(root);
            }
        } catch (Exception ignored) {
        }
        return payload;
    }

    /** JDK WebSocket 上游监听：把上游文本/二进制回推给客户端。 */
    private static final class UpstreamListener implements WebSocket.Listener {
        private final RealtimeAsrWebSocketHandler handler;
        private final UpstreamConnection conn;
        private final StringBuilder textBuffer = new StringBuilder();
        private final java.io.ByteArrayOutputStream binaryBuffer = new java.io.ByteArrayOutputStream();

        UpstreamListener(RealtimeAsrWebSocketHandler handler, UpstreamConnection conn) {
            this.handler = handler;
            this.conn = conn;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            conn.attachUpstream(webSocket);
            webSocket.request(1);
            log.info("[z-llm] Realtime ASR upstream connected: model={}", conn.target.getModel());
            conn.flush();
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            textBuffer.append(data);
            if (last) {
                String complete = textBuffer.toString();
                textBuffer.setLength(0);
                conn.listenerExecutor.execute(() -> handler.forwardToClient(conn, complete));
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            binaryBuffer.write(chunk, 0, chunk.length);
            if (last) {
                byte[] complete = binaryBuffer.toByteArray();
                binaryBuffer.reset();
                conn.listenerExecutor.execute(() -> handler.forwardToClient(conn, complete));
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            handler.onUpstreamClosed(conn, statusCode, reason);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            handler.onUpstreamError(conn, error);
        }
    }

    /**
     * 单客户端到上游的连接状态：上游未就绪时暂存帧（有界），就绪后按序发送。
     */
    static final class UpstreamConnection {
        final WebSocketSession client;
        final RealtimeAsrTarget target;
        final RealtimeAsrMeter.Session meter;
        final ExecutorService listenerExecutor;
        private final Object lock = new Object();
        private final Deque<Object> pending = new ArrayDeque<>();
        private int pendingBytes;
        private volatile WebSocket upstream;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        CompletableFuture<WebSocket> upstreamFuture;

        UpstreamConnection(WebSocketSession client, RealtimeAsrTarget target,
                           RealtimeAsrMeter.Session meter) {
            this.client = client;
            this.target = target;
            this.meter = meter;
            this.listenerExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "z-llm-realtime-asr-down");
                t.setDaemon(true);
                return t;
            });
        }

        void addAudioBytes(long bytes) {
            if (meter != null) {
                meter.addAudioBytes(bytes);
            }
        }

        void settleMeter(boolean failed, String errorCode) {
            if (meter != null) {
                meter.settle(failed, errorCode);
            }
        }

        void attachUpstream(WebSocket webSocket) {
            synchronized (lock) {
                this.upstream = webSocket;
            }
        }

        void enqueueText(String payload) {
            synchronized (lock) {
                if (pending.size() < 256) {
                    pending.addLast(payload);
                }
            }
        }

        void enqueueBinary(byte[] bytes) {
            synchronized (lock) {
                if (pendingBytes + bytes.length <= MAX_BINARY_BUFFER) {
                    pending.addLast(bytes);
                    pendingBytes += bytes.length;
                }
            }
        }

        /** 顺序发送：同一时刻只有一个发送任务在链上，保证优先级/顺序。 */
        void flush() {
            WebSocket ws = this.upstream;
            if (ws == null || closed.get()) {
                return;
            }
            sendExecutor.submit(() -> drainSend(ws));
        }

        private void drainSend(WebSocket ws) {
            while (true) {
                Object frame;
                synchronized (lock) {
                    if (closed.get() || upstream == null) {
                        return;
                    }
                    frame = pending.pollFirst();
                    if (frame == null) {
                        return;
                    }
                    if (frame instanceof byte[]) {
                        pendingBytes -= ((byte[]) frame).length;
                    }
                }
                try {
                    if (frame instanceof String) {
                        ws.sendText((String) frame, true).get(10, TimeUnit.SECONDS);
                    } else if (frame instanceof byte[]) {
                        ws.sendBinary(ByteBuffer.wrap((byte[]) frame), true).get(10, TimeUnit.SECONDS);
                    }
                } catch (Exception e) {
                    log.warn("[z-llm] Realtime ASR upstream send failed: {}", e.getMessage());
                    closeUpstreamQuietly();
                    closeQuietly(client, CloseStatus.SERVER_ERROR.withReason("upstream send failed"));
                    return;
                }
            }
        }

        void closeUpstreamQuietly() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            WebSocket ws = upstream;
            upstream = null;
            synchronized (lock) {
                pending.clear();
                pendingBytes = 0;
            }
            if (ws != null) {
                try {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "client closed");
                } catch (Exception ignored) {
                }
            }
            listenerExecutor.shutdownNow();
            if (upstreamFuture != null) {
                upstreamFuture.cancel(true);
            }
        }
    }
}
