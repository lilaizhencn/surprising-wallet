package com.surprising.wallet.chain.rpc;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 持久化多路复用 JSON-RPC WebSocket 连接池。
 *
 * <p>按 {@code (rpcUrl, authHeaders)} 维度复用长连接，支持：</p>
 * <ul>
 *   <li>并发请求按唯一 wire ID 多路复用，自动映射并还原调用方原始 {@code id}</li>
 *   <li>完整重组分片 WebSocket 文本帧（{@code last == false}）</li>
 *   <li>定时 Ping 心跳保活，提前清理半开死连接</li>
 *   <li>断线/异常自动驱逐并快速失败在途请求，配合上层 failover 与透明重连</li>
 * </ul>
 */
@Slf4j
@Component
public class JsonRpcWebSocketPool implements AutoCloseable {
    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final long DEFAULT_HEARTBEAT_SECONDS = 20L;
    private static final ByteBuffer PING_PAYLOAD = ByteBuffer.wrap("ping".getBytes(StandardCharsets.UTF_8));

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final ConcurrentHashMap<EndpointKey, ManagedConnection> connections = new ConcurrentHashMap<>();
    private final AtomicLong wireIdGenerator = new AtomicLong(0L);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ScheduledExecutorService heartbeatScheduler;

    public JsonRpcWebSocketPool(ObjectMapper objectMapper) {
        this(objectMapper, DEFAULT_CONNECT_TIMEOUT, DEFAULT_REQUEST_TIMEOUT, DEFAULT_HEARTBEAT_SECONDS);
    }

    public JsonRpcWebSocketPool(ObjectMapper objectMapper,
                                Duration connectTimeout,
                                Duration requestTimeout,
                                long heartbeatSeconds) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.connectTimeout = Objects.requireNonNull(connectTimeout, "connectTimeout");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .build();
        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "wallet-ws-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        if (heartbeatSeconds > 0) {
            this.heartbeatScheduler.scheduleWithFixedDelay(
                    this::sendHeartbeats, heartbeatSeconds, heartbeatSeconds, TimeUnit.SECONDS);
        }
    }

    /**
     * 发送标准 JSON-RPC 2.0 方法调用，返回解析后的完整响应体（含 {@code result} 或 {@code error}）。
     */
    public JsonNode call(String rpcUrl, Map<String, String> headers, String method, List<?> params) throws IOException {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("jsonrpc", "2.0");
        payload.put("id", 1L);
        payload.put("method", method);
        payload.set("params", objectMapper.valueToTree(params == null ? List.of() : params));
        return executeObjectRequest(rpcUrl, headers, payload, false);
    }

    /**
     * 发送原始 JSON-RPC 2.0 请求文本并返回响应文本，透明重写并还原 {@code id} 字段以支持多路复用。
     */
    public String sendRawJsonRpc(String rpcUrl, Map<String, String> headers, String rawJsonPayload) throws IOException {
        JsonNode parsed;
        try {
            parsed = objectMapper.readTree(rawJsonPayload);
        } catch (Exception e) {
            throw new IOException("Invalid JSON-RPC request payload", e);
        }
        if (!(parsed instanceof ObjectNode requestNode)) {
            throw new IOException("WebSocket JSON-RPC pool only supports JSON object requests");
        }
        JsonNode response = executeObjectRequest(rpcUrl, headers, requestNode, true);
        try {
            return objectMapper.writeValueAsString(response);
        } catch (Exception e) {
            throw new IOException("Failed to serialize JSON-RPC WebSocket response", e);
        }
    }

    private JsonNode executeObjectRequest(String rpcUrl,
                                          Map<String, String> headers,
                                          ObjectNode requestNode,
                                          boolean restoreOriginalId) throws IOException {
        if (closed.get()) {
            throw new IOException("WebSocket pool is closed");
        }
        EndpointKey key = EndpointKey.of(rpcUrl, headers);
        ManagedConnection connection = getOrConnect(key);

        JsonNode originalId = requestNode.get("id");
        long wireId = wireIdGenerator.incrementAndGet();
        requestNode.put("id", wireId);

        String wirePayload;
        try {
            wirePayload = objectMapper.writeValueAsString(requestNode);
        } catch (Exception e) {
            throw new IOException("Failed to serialize JSON-RPC WebSocket request", e);
        }

        JsonNode response;
        try {
            response = connection.sendAndAwait(wireId, wirePayload, requestTimeout);
        } catch (IOException firstError) {
            evictConnection(key, connection, firstError);
            throw firstError;
        }

        if (restoreOriginalId && response instanceof ObjectNode responseObject && originalId != null) {
            responseObject.set("id", originalId);
        }
        return response;
    }

    private ManagedConnection getOrConnect(EndpointKey key) throws IOException {
        ManagedConnection existing = connections.get(key);
        if (existing != null && existing.isOpen()) {
            return existing;
        }
        // Per-endpoint creation synchronized via compute to avoid duplicate handshakes under concurrency
        final IOException[] connectFailure = new IOException[1];
        ManagedConnection resolved = connections.compute(key, (k, current) -> {
            if (current != null && current.isOpen()) {
                return current;
            }
            if (current != null) {
                current.closeQuietly(new IOException("Replaced stale WebSocket connection"));
            }
            try {
                return openConnection(k);
            } catch (IOException e) {
                connectFailure[0] = e;
                return null;
            }
        });
        if (connectFailure[0] != null) {
            throw connectFailure[0];
        }
        if (resolved == null || !resolved.isOpen()) {
            throw new IOException("Unable to open WebSocket connection to " + key.rpcUrl());
        }
        return resolved;
    }

    private ManagedConnection openConnection(EndpointKey key) throws IOException {
        ManagedConnection connection = new ManagedConnection(key);
        WebSocket.Builder builder = httpClient.newWebSocketBuilder()
                .connectTimeout(connectTimeout);
        key.headers().forEach(builder::header);
        try {
            WebSocket socket = builder.buildAsync(URI.create(key.rpcUrl()), connection)
                    .get(connectTimeout.toMillis(), TimeUnit.MILLISECONDS);
            connection.attach(socket);
            log.debug("Opened pooled WebSocket JSON-RPC connection: url={}", key.rpcUrl());
            return connection;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("WebSocket connect interrupted: " + key.rpcUrl(), e);
        } catch (TimeoutException e) {
            throw new IOException("WebSocket connect timed out: " + key.rpcUrl(), e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IOException("WebSocket connect failed for " + key.rpcUrl() + ": " + cause.getMessage(), cause);
        }
    }

    private void evictConnection(EndpointKey key, ManagedConnection connection, Throwable reason) {
        connections.remove(key, connection);
        connection.closeQuietly(reason);
    }

    private void sendHeartbeats() {
        if (closed.get()) {
            return;
        }
        for (Map.Entry<EndpointKey, ManagedConnection> entry : connections.entrySet()) {
            ManagedConnection connection = entry.getValue();
            if (!connection.isOpen()) {
                evictConnection(entry.getKey(), connection, new IOException("WebSocket closed during heartbeat"));
                continue;
            }
            if (!connection.sendPing()) {
                log.debug("WebSocket heartbeat ping failed, evicting connection: url={}", entry.getKey().rpcUrl());
                evictConnection(entry.getKey(), connection, new IOException("WebSocket heartbeat ping failed"));
            }
        }
    }

    public int activeConnectionCount() {
        int count = 0;
        for (ManagedConnection connection : connections.values()) {
            if (connection.isOpen()) {
                count++;
            }
        }
        return count;
    }

    public void evictByUrl(String rpcUrl) {
        if (rpcUrl == null || rpcUrl.isBlank()) {
            return;
        }
        String normalized = rpcUrl.trim();
        for (Map.Entry<EndpointKey, ManagedConnection> entry : connections.entrySet()) {
            if (normalized.equals(entry.getKey().rpcUrl())) {
                evictConnection(entry.getKey(), entry.getValue(), new IOException("WebSocket connection evicted"));
            }
        }
    }

    @Override
    @PreDestroy
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        heartbeatScheduler.shutdownNow();
        IOException shutdownError = new IOException("WebSocket pool shutting down");
        for (Map.Entry<EndpointKey, ManagedConnection> entry : connections.entrySet()) {
            evictConnection(entry.getKey(), entry.getValue(), shutdownError);
        }
        connections.clear();
    }

    private record EndpointKey(String rpcUrl, Map<String, String> headers) {
        static EndpointKey of(String rpcUrl, Map<String, String> headers) {
            String normalizedUrl = Objects.requireNonNull(rpcUrl, "rpcUrl").trim();
            if (headers == null || headers.isEmpty()) {
                return new EndpointKey(normalizedUrl, Map.of());
            }
            TreeMap<String, String> sorted = new TreeMap<>(headers);
            return new EndpointKey(normalizedUrl, Map.copyOf(sorted));
        }
    }

    private final class ManagedConnection implements WebSocket.Listener {
        private final EndpointKey key;
        private final ConcurrentHashMap<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
        private final ReentrantLock sendLock = new ReentrantLock();
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final StringBuilder textBuffer = new StringBuilder(4096);
        private volatile WebSocket socket;

        private ManagedConnection(EndpointKey key) {
            this.key = key;
        }

        void attach(WebSocket socket) {
            this.socket = socket;
        }

        boolean isOpen() {
            WebSocket current = this.socket;
            return open.get() && current != null && !current.isOutputClosed() && !current.isInputClosed();
        }

        JsonNode sendAndAwait(long wireId, String wirePayload, Duration timeout) throws IOException {
            WebSocket current = this.socket;
            if (!open.get() || current == null) {
                throw new IOException("WebSocket is not open: " + key.rpcUrl());
            }
            CompletableFuture<JsonNode> future = new CompletableFuture<>();
            pending.put(wireId, future);
            try {
                sendText(current, wirePayload, timeout);
                return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("WebSocket RPC interrupted: " + key.rpcUrl(), e);
            } catch (TimeoutException e) {
                throw new IOException("WebSocket RPC timed out after " + timeout.toMillis() + "ms: " + key.rpcUrl(), e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                throw new IOException("WebSocket RPC failed: " + (cause == null ? e.getMessage() : cause.getMessage()), cause);
            } finally {
                pending.remove(wireId, future);
            }
        }

        private void sendText(WebSocket current, String wirePayload, Duration timeout) throws IOException {
            sendLock.lock();
            try {
                if (!open.get()) {
                    throw new IOException("WebSocket closed before send: " + key.rpcUrl());
                }
                current.sendText(wirePayload, true)
                        .get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("WebSocket send interrupted: " + key.rpcUrl(), e);
            } catch (TimeoutException e) {
                throw new IOException("WebSocket send timed out: " + key.rpcUrl(), e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                throw new IOException("WebSocket send failed: " + cause.getMessage(), cause);
            } finally {
                sendLock.unlock();
            }
        }

        boolean sendPing() {
            WebSocket current = this.socket;
            if (!isOpen() || current == null) {
                return false;
            }
            sendLock.lock();
            try {
                if (!isOpen()) {
                    return false;
                }
                current.sendPing(PING_PAYLOAD.duplicate()).get(5, TimeUnit.SECONDS);
                return true;
            } catch (Exception e) {
                return false;
            } finally {
                sendLock.unlock();
            }
        }

        void closeQuietly(Throwable reason) {
            if (!open.compareAndSet(false, false)) {
                // already closing/closed; still fail any residual futures
            }
            open.set(false);
            IOException failure = reason instanceof IOException io
                    ? io
                    : new IOException(reason == null ? "WebSocket closed" : reason.getMessage(), reason);
            for (Map.Entry<Long, CompletableFuture<JsonNode>> entry : pending.entrySet()) {
                if (pending.remove(entry.getKey(), entry.getValue())) {
                    entry.getValue().completeExceptionally(failure);
                }
            }
            WebSocket current = this.socket;
            if (current != null) {
                try {
                    current.abort();
                } catch (Exception ignored) {
                }
            }
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            textBuffer.append(data);
            if (last) {
                String message = textBuffer.toString();
                textBuffer.setLength(0);
                dispatchMessage(message);
            }
            webSocket.request(1);
            return null;
        }

        private void dispatchMessage(String message) {
            try {
                JsonNode node = objectMapper.readTree(message);
                JsonNode idNode = node.get("id");
                if (idNode != null && idNode.canConvertToLong()) {
                    long id = idNode.asLong();
                    CompletableFuture<JsonNode> future = pending.remove(id);
                    if (future != null) {
                        future.complete(node);
                    }
                }
            } catch (Exception e) {
                log.debug("Ignoring malformed WebSocket JSON-RPC message from {}: {}", key.rpcUrl(), e.getMessage());
            }
        }

        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            sendLock.lock();
            try {
                if (open.get()) {
                    webSocket.sendPong(message);
                }
            } catch (Exception ignored) {
            } finally {
                sendLock.unlock();
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            log.debug("WebSocket closed by peer: url={} code={} reason={}", key.rpcUrl(), statusCode, reason);
            evictConnection(key, this, new IOException(
                    "WebSocket closed by peer (" + statusCode + "): " + (reason == null ? "" : reason)));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            log.debug("WebSocket transport error: url={} error={}", key.rpcUrl(), error.getMessage());
            evictConnection(key, this, error);
        }
    }
}
