package com.surprising.wallet.chain.evm;

import com.surprising.wallet.common.rpc.JsonRpcWebSocketPool;
import com.surprising.wallet.service.ChainRpcNodeService;
import jakarta.annotation.PreDestroy;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.web3j.protocol.Web3jService;
import org.web3j.protocol.http.HttpService;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Component
public final class EvmHttpServiceFactory implements AutoCloseable {
    private final OkHttpClient client;
    private final JsonRpcWebSocketPool wsPool;
    private final boolean ownsWsPool;

    public EvmHttpServiceFactory() {
        this(HttpService.getOkHttpClientBuilder().build(), Optional.empty());
    }

    EvmHttpServiceFactory(OkHttpClient client) {
        this(client, Optional.empty());
    }

    @Autowired
    public EvmHttpServiceFactory(Optional<JsonRpcWebSocketPool> wsPool) {
        this(HttpService.getOkHttpClientBuilder().build(), wsPool);
    }

    EvmHttpServiceFactory(OkHttpClient client, Optional<JsonRpcWebSocketPool> wsPool) {
        this.client = Objects.requireNonNull(client, "client");
        if (wsPool != null && wsPool.isPresent()) {
            this.wsPool = wsPool.get();
            this.ownsWsPool = false;
        } else {
            this.wsPool = new JsonRpcWebSocketPool(new ObjectMapper());
            this.ownsWsPool = true;
        }
    }

    public HttpService create(String rpcUrl) {
        return new HttpService(rpcUrl, client);
    }

    public HttpService create(String rpcUrl, Map<String, String> headers) {
        HttpService service = create(rpcUrl);
        if (headers != null && !headers.isEmpty()) {
            service.addHeaders(headers);
        }
        return service;
    }

    /**
     * 按 URL 协议自动创建 Web3jService：{@code ws://}/{@code wss://} 走持久化多路复用长连接池，
     * {@code http://}/{@code https://} 复用共享 OkHttpClient。
     */
    public Web3jService createService(String rpcUrl) {
        return createService(rpcUrl, Map.of());
    }

    public Web3jService createService(String rpcUrl, Map<String, String> headers) {
        if (ChainRpcNodeService.isWebSocketUrl(rpcUrl)) {
            return new PooledWebSocketWeb3jService(wsPool, rpcUrl, headers);
        }
        return create(rpcUrl, headers);
    }

    @Override
    @PreDestroy
    public void close() {
        if (ownsWsPool) {
            wsPool.close();
        }
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdown();
    }
}
