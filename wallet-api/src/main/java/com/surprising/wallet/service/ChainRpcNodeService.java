package com.surprising.wallet.service;

import com.surprising.wallet.common.chain.ChainRpcNode;
import com.surprising.wallet.common.rpc.ChainRpcProperties;
import com.surprising.wallet.common.rpc.ChainRpcRegistry;
import com.surprising.wallet.common.rpc.ChainRpcTransport;
import com.surprising.wallet.common.rpc.JsonRpcWebSocketPool;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 链 RPC 节点服务（轻量委托给 common 模块的 {@link ChainRpcTransport} 与 {@link ChainRpcRegistry}）。
 */
@Service
public class ChainRpcNodeService {
    private final ChainRpcTransport transport;

    @Autowired
    public ChainRpcNodeService(ChainRpcTransport transport) {
        this.transport = transport;
    }

    /** 便于单元测试直接用内存节点列表构造，无需数据库。 */
    public static ChainRpcNodeService forNodes(String environment, List<ChainRpcNode> nodes, ObjectMapper objectMapper) {
        ChainRpcProperties properties = new ChainRpcProperties();
        ChainRpcRegistry registry = ChainRpcRegistry.ofNodes(environment, nodes);
        JsonRpcWebSocketPool wsPool = new JsonRpcWebSocketPool(objectMapper);
        return new ChainRpcNodeService(new ChainRpcTransport(registry, wsPool, objectMapper, properties));
    }

    public ChainRpcTransport transport() {
        return transport;
    }

    public ChainRpcRegistry registry() {
        return transport.registry();
    }

    public List<ChainRpcNode> enabledNodes(String chain, String network) {
        return transport.registry().enabledNodes(chain, network, "rpc");
    }

    public List<ChainRpcNode> enabledNodes(String chain, String network, String purpose) {
        return transport.registry().enabledNodes(chain, network, purpose);
    }

    public String primaryRpcUrl(String chain, String network) {
        List<ChainRpcNode> nodes = enabledNodes(chain, network);
        if (nodes.isEmpty()) {
            throw new IllegalStateException("missing enabled rpc node for " + chain + "/" + network);
        }
        return nodes.get(0).getRpcUrl();
    }

    public JsonNode jsonRpc(String chain, String network, String method, Object params) {
        return transport.jsonRpc(chain, network, method, params);
    }

    public JsonNode jsonRpcResult(String chain, String network, String method, Object params) {
        return transport.jsonRpcResult(chain, network, method, params);
    }

    public HttpResponse<String> restGet(String chain, String network, String purpose, String path) {
        return transport.restGet(chain, network, purpose, path);
    }

    public HttpResponse<String> restPost(String chain, String network, String purpose, String path, String jsonBody) {
        return transport.restPost(chain, network, purpose, path, jsonBody);
    }

    public <T> T withFailover(String chain, String network, Function<ChainRpcNode, T> request) {
        return transport.execute(chain, network, "rpc", request);
    }

    public <T> T withFailover(String chain, String network, String purpose, Function<ChainRpcNode, T> request) {
        return transport.execute(chain, network, purpose, request);
    }

    public <T> T withProviderLimit(ChainRpcNode node, ProviderLimitedRequest<T> request) throws Exception {
        return transport.withProviderLimit(node, request::execute);
    }

    @FunctionalInterface
    public interface ProviderLimitedRequest<T> {
        T execute() throws Exception;
    }

    public Map<String, String> authHeaders(ChainRpcNode node) {
        return transport.authHeaders(node);
    }

    public HttpRequest.Builder applyAuthHeaders(HttpRequest.Builder builder, ChainRpcNode node) {
        authHeaders(node).forEach(builder::header);
        return builder;
    }

    public static boolean isWebSocketUrl(String rpcUrl) {
        return ChainRpcTransport.isWebSocketUrl(rpcUrl);
    }

    public static String abbreviate(String value) {
        return ChainRpcTransport.abbreviate(value);
    }

    static String scopeKey(ChainRpcNode node) {
        return ChainRpcTransport.scopeKey(node);
    }
}
