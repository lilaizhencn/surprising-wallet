package com.surprising.wallet.common.rpc;

import com.surprising.wallet.common.chain.ChainRpcNode;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * 统一链 RPC 传输与多平台自动切换门面。
 *
 * <p>封装 WS/HTTP 协议路由、多平台故障转移、连续失败冷却（熔断）、并发信号量、速率节流与认证头拼装。
 * 业务层只需关心请求方法与返回数据，不感知底层协议与节点平台。</p>
 */
@Slf4j
public class ChainRpcTransport {
    private final ChainRpcRegistry registry;
    private final JsonRpcWebSocketPool wsPool;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Duration defaultTimeout;
    private final int maxConcurrentPerScope;
    private final int cooldownAfterFailures;
    private final long cooldownMillis;

    private final Map<String, AtomicLong> lastRequestMillisByScope = new ConcurrentHashMap<>();
    private final Map<String, Semaphore> scopeLimiters = new ConcurrentHashMap<>();
    private final Map<String, FailureState> failureStates = new ConcurrentHashMap<>();

    public ChainRpcTransport(ChainRpcRegistry registry,
                             JsonRpcWebSocketPool wsPool,
                             ObjectMapper objectMapper,
                             ChainRpcProperties properties) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.wsPool = Objects.requireNonNull(wsPool, "wsPool");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.defaultTimeout = properties != null && properties.getDefaultTimeout() != null
                ? properties.getDefaultTimeout() : Duration.ofSeconds(15);
        this.maxConcurrentPerScope = properties != null
                ? Math.max(1, properties.getMaxConcurrentRequests()) : 4;
        this.cooldownAfterFailures = properties != null
                ? Math.max(0, properties.getCooldownAfterFailures()) : 3;
        this.cooldownMillis = properties != null && properties.getCooldownDuration() != null
                ? Math.max(0L, properties.getCooldownDuration().toMillis()) : 30_000L;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(defaultTimeout)
                .build();
    }

    public ChainRpcRegistry registry() {
        return registry;
    }

    public JsonRpcWebSocketPool webSocketPool() {
        return wsPool;
    }

    /**
     * 发送标准 JSON-RPC 2.0 请求，自动在 WS / HTTP 以及多平台节点间切换。
     * 返回完整 JSON-RPC 响应对象（含 result 或 error）。
     */
    public JsonNode jsonRpc(String chain, String network, String method, Object params) {
        return jsonRpc(chain, network, "rpc", method, params);
    }

    public JsonNode jsonRpc(String chain, String network, String purpose, String method, Object params) {
        return execute(chain, network, purpose, node -> callJsonRpcOnNode(node, method, params));
    }

    /**
     * 发送标准 JSON-RPC 2.0 请求并直接提取 {@code result}；若返回 {@code error} 则抛异常触发切换。
     */
    public JsonNode jsonRpcResult(String chain, String network, String method, Object params) {
        return jsonRpcResult(chain, network, "rpc", method, params);
    }

    public JsonNode jsonRpcResult(String chain, String network, String purpose, String method, Object params) {
        return execute(chain, network, purpose, node -> {
            JsonNode payload = callJsonRpcOnNode(node, method, params);
            if (payload.hasNonNull("error")) {
                throw new IllegalStateException("JSON-RPC " + method + " error: " + abbreviate(payload.get("error").toString()));
            }
            return payload.get("result");
        });
    }

    /** 在指定单个节点上执行 JSON-RPC 调用（自动判断 WS 或 HTTP）。 */
    public JsonNode callJsonRpcOnNode(ChainRpcNode node, String method, Object params) {
        try {
            if (isWebSocketUrl(node.getRpcUrl())) {
                return wsPool.call(node.getRpcUrl(), authHeaders(node), method, params);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("jsonrpc", "2.0");
            body.put("id", 1);
            body.put("method", method);
            body.put("params", params == null ? List.of() : params);
            String jsonBody = objectMapper.writeValueAsString(body);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(node.getRpcUrl()))
                    .timeout(defaultTimeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
            authHeaders(node).forEach(builder::header);
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("JSON-RPC " + method + " HTTP " + response.statusCode()
                        + ": " + abbreviate(response.body()));
            }
            return objectMapper.readTree(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("JSON-RPC " + method + " interrupted", e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("JSON-RPC " + method + " failed on " + node.getNodeLabel()
                    + ": " + e.getMessage(), e);
        }
    }

    /** 发送 REST GET 请求，自动多平台切换与限流。 */
    public HttpResponse<String> restGet(String chain, String network, String purpose, String path) {
        return execute(chain, network, purpose, node -> sendRest(node, "GET", path, null));
    }

    /** 发送 REST POST JSON 请求，自动多平台切换与限流。 */
    public HttpResponse<String> restPost(String chain, String network, String purpose, String path, String jsonBody) {
        return execute(chain, network, purpose, node -> sendRest(node, "POST", path, jsonBody));
    }

    public HttpResponse<String> sendRest(ChainRpcNode node, String method, String path, String jsonBody) {
        try {
            String base = node.getRpcUrl().replaceAll("/+$", "");
            String suffix = path == null ? "" : (path.startsWith("/") || path.isEmpty() ? path : "/" + path);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + suffix))
                    .timeout(defaultTimeout)
                    .header("Accept", "application/json");
            authHeaders(node).forEach(builder::header);
            if ("POST".equals(method)) {
                if (jsonBody != null) {
                    builder.header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
                } else {
                    builder.POST(HttpRequest.BodyPublishers.noBody());
                }
            } else {
                builder.GET();
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 500 || response.statusCode() == 429) {
                throw new IllegalStateException("REST " + method + " " + suffix + " HTTP " + response.statusCode()
                        + ": " + abbreviate(response.body()));
            }
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("REST request interrupted", e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("REST request failed on " + node.getNodeLabel() + ": " + e.getMessage(), e);
        }
    }

    /** 带多平台自动切换、冷却跳过、并发限流与速率节流执行自定义节点回调。 */
    public <T> T execute(String chain, String network, Function<ChainRpcNode, T> callback) {
        return execute(chain, network, "rpc", callback);
    }

    public <T> T execute(String chain, String network, String purpose, Function<ChainRpcNode, T> callback) {
        List<ChainRpcNode> candidates = registry.enabledNodes(chain, network, purpose);
        if (candidates.isEmpty()) {
            throw new IllegalStateException("missing enabled rpc node for " + chain + "/" + network + " purpose=" + purpose);
        }
        List<ChainRpcNode> ordered = orderByCooldown(candidates);
        RuntimeException last = null;
        for (ChainRpcNode node : ordered) {
            try {
                T result = withProviderLimit(node, () -> callback.apply(node));
                recordSuccess(node);
                return result;
            } catch (RuntimeException e) {
                last = e;
                recordFailure(node);
                if (ordered.size() == 1) {
                    throw e;
                }
                log.warn("RPC node failed, switching next: chain={} network={} label={} url={} error={}",
                        chain, network, node.getNodeLabel(), maskUrl(node.getRpcUrl()), e.getMessage());
            } catch (Exception e) {
                RuntimeException wrapped = new IllegalStateException("RPC request failed: " + e.getMessage(), e);
                last = wrapped;
                recordFailure(node);
                if (ordered.size() == 1) {
                    throw wrapped;
                }
                log.warn("RPC node failed, switching next: chain={} network={} label={} url={} error={}",
                        chain, network, node.getNodeLabel(), maskUrl(node.getRpcUrl()), e.getMessage());
            }
        }
        throw last == null
                ? new IllegalStateException("all rpc nodes failed for " + chain + "/" + network)
                : last;
    }

    public <T> T withProviderLimit(ChainRpcNode node, CheckedSupplier<T> action) throws Exception {
        String scope = scopeKey(node);
        Semaphore limiter = scopeLimiters.computeIfAbsent(scope, ignored -> new Semaphore(maxConcurrentPerScope, true));
        try {
            limiter.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("RPC provider concurrency wait interrupted: " + scope, e);
        }
        try {
            throttle(scope, node);
            return action.get();
        } finally {
            limiter.release();
        }
    }

    @FunctionalInterface
    public interface CheckedSupplier<T> {
        T get() throws Exception;
    }

    /** 判断节点当前是否处于失败冷却期。 */
    public boolean isInCooldown(ChainRpcNode node) {
        if (cooldownAfterFailures <= 0 || cooldownMillis <= 0) {
            return false;
        }
        FailureState state = failureStates.get(nodeKey(node));
        return state != null && state.cooldownUntilMillis > System.currentTimeMillis();
    }

    private List<ChainRpcNode> orderByCooldown(List<ChainRpcNode> nodes) {
        if (nodes.size() <= 1 || cooldownAfterFailures <= 0 || cooldownMillis <= 0) {
            return nodes;
        }
        long now = System.currentTimeMillis();
        List<ChainRpcNode> healthy = new ArrayList<>(nodes.size());
        List<ChainRpcNode> cooling = new ArrayList<>();
        for (ChainRpcNode node : nodes) {
            FailureState state = failureStates.get(nodeKey(node));
            if (state != null && state.cooldownUntilMillis > now) {
                cooling.add(node);
            } else {
                healthy.add(node);
            }
        }
        if (healthy.isEmpty()) {
            return nodes;
        }
        healthy.addAll(cooling);
        return healthy;
    }

    private void recordSuccess(ChainRpcNode node) {
        failureStates.remove(nodeKey(node));
    }

    private void recordFailure(ChainRpcNode node) {
        if (cooldownAfterFailures <= 0 || cooldownMillis <= 0) {
            return;
        }
        failureStates.compute(nodeKey(node), (k, current) -> {
            int failures = (current == null ? 0 : current.consecutiveFailures) + 1;
            long until = failures >= cooldownAfterFailures ? System.currentTimeMillis() + cooldownMillis : 0L;
            return new FailureState(failures, until);
        });
    }

    private static String nodeKey(ChainRpcNode node) {
        return trim(node.getChain()) + "|" + trim(node.getNetwork()) + "|" + trim(node.getNodeLabel()) + "|" + trim(node.getRpcUrl());
    }

    private record FailureState(int consecutiveFailures, long cooldownUntilMillis) {}

    public Map<String, String> authHeaders(ChainRpcNode node) {
        Map<String, String> headers = new LinkedHashMap<>();
        String apiKey = trim(node.getApiKey());
        if (!apiKey.isBlank()) {
            String headerName = trim(node.getAuthHeaderName());
            String authType = trim(node.getAuthType());
            if (headerName.isBlank()) {
                headerName = "bearer".equalsIgnoreCase(authType) ? "Authorization" : "X-API-Key";
            }
            String value = "bearer".equalsIgnoreCase(authType) ? "Bearer " + apiKey : apiKey;
            headers.put(headerName, value);
        }
        String username = trim(node.getUsername());
        String password = trim(node.getPassword());
        if (!username.isBlank() || !password.isBlank()) {
            String token = Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
            headers.put("Authorization", "Basic " + token);
        }
        return headers;
    }

    private void throttle(String scopeKey, ChainRpcNode node) {
        int intervalMs = node.getMinRequestIntervalMs() == null ? 0 : node.getMinRequestIntervalMs();
        if (intervalMs <= 0) {
            return;
        }
        AtomicLong last = lastRequestMillisByScope.computeIfAbsent(scopeKey, ignored -> new AtomicLong(0L));
        while (true) {
            long now = System.currentTimeMillis();
            long previous = last.get();
            long nextAllowed = previous + intervalMs;
            long waitMs = nextAllowed - now;
            if (waitMs > 0) {
                try {
                    Thread.sleep(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("RPC rate limit sleep interrupted", e);
                }
            }
            long candidate = Math.max(System.currentTimeMillis(), nextAllowed);
            if (last.compareAndSet(previous, candidate)) {
                return;
            }
        }
    }

    public static boolean isWebSocketUrl(String rpcUrl) {
        if (rpcUrl == null || rpcUrl.isBlank()) {
            return false;
        }
        String lower = rpcUrl.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("ws://") || lower.startsWith("wss://");
    }

    /** 脱敏 URL 中的路径 token 或 query 参数，供日志与只读界面安全展示。 */
    public static String maskUrl(String rpcUrl) {
        String value = trim(rpcUrl);
        if (value.isBlank()) {
            return value;
        }
        try {
            URI uri = URI.create(value.contains("://") ? value : "https://" + value);
            String host = uri.getHost();
            if (host == null) {
                return value;
            }
            String schemePrefix = value.contains("://") ? uri.getScheme() + "://" : "";
            String portPart = uri.getPort() > 0 ? ":" + uri.getPort() : "";
            String path = uri.getRawPath();
            if (path != null && path.length() > 1) {
                String[] segments = path.split("/");
                StringBuilder masked = new StringBuilder();
                for (String seg : segments) {
                    if (seg.isEmpty()) continue;
                    masked.append('/');
                    if (seg.length() >= 16 && !seg.contains(".")) {
                        masked.append(seg, 0, 4).append("****");
                    } else {
                        masked.append(seg);
                    }
                }
                return schemePrefix + host + portPart + masked;
            }
            return schemePrefix + host + portPart;
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    public static String abbreviate(String value) {
        if (value == null || value.isBlank()) {
            return "<empty>";
        }
        return value.length() <= 500 ? value : value.substring(0, 500) + "...";
    }

    public static String scopeKey(ChainRpcNode node) {
        String base = providerKey(node);
        String chain = trim(node.getChain()).toLowerCase(Locale.ROOT);
        String network = trim(node.getNetwork()).toLowerCase(Locale.ROOT);
        if (chain.isBlank() && network.isBlank()) {
            return base;
        }
        return base + ":" + chain + ":" + network;
    }

    private static String providerKey(ChainRpcNode node) {
        String fromLabel = providerFromText(node.getNodeLabel());
        if (!fromLabel.isBlank()) {
            return fromLabel;
        }
        String fromUrl = providerFromText(node.getRpcUrl());
        if (!fromUrl.isBlank()) {
            return fromUrl;
        }
        String host = host(node.getRpcUrl());
        if (host.isBlank()) {
            return "node:" + (node.getId() == null ? "unknown" : node.getId());
        }
        return "host:" + rootDomain(host);
    }

    private static String providerFromText(String value) {
        String text = trim(value).toLowerCase(Locale.ROOT);
        if (text.isBlank()) return "";
        for (String p : List.of("publicnode", "alchemy", "infura", "helius", "nownodes", "getblock",
                "blockpi", "drpc", "quicknode", "chainstack", "ankr", "blastapi",
                "llamarpc", "1rpc", "meowrpc", "cloudflare", "tatum", "monero",
                "toncenter", "aptoslabs", "trongrid")) {
            if (text.contains(p)) return p;
        }
        if (text.contains("xrpl") || text.contains("ripple")) return "xrpl";
        return "";
    }

    private static String host(String rpcUrl) {
        String value = trim(rpcUrl);
        if (value.isBlank()) return "";
        try {
            URI uri = URI.create(value.contains("://") ? value : "https://" + value);
            return uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static String rootDomain(String host) {
        String normalized = host.startsWith("www.") ? host.substring(4) : host;
        String[] parts = normalized.split("\\.");
        if (parts.length <= 2 || normalized.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) {
            return normalized;
        }
        return parts[parts.length - 2] + "." + parts[parts.length - 1];
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
