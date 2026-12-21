package com.surprising.wallet.chain.evm;

import com.surprising.wallet.common.rpc.JsonRpcWebSocketPool;
import org.web3j.protocol.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/**
 * 基于 {@link JsonRpcWebSocketPool} 的 Web3j 持久化多路复用 WebSocket 传输实现。
 *
 * <p>{@link #close()} 为空操作，避免业务层调用 {@code web3j.shutdown()} 时断开底层共享长连接。</p>
 */
final class PooledWebSocketWeb3jService extends Service {
    private final JsonRpcWebSocketPool wsPool;
    private final String rpcUrl;
    private final Map<String, String> headers;

    PooledWebSocketWeb3jService(JsonRpcWebSocketPool wsPool, String rpcUrl, Map<String, String> headers) {
        super(false);
        this.wsPool = Objects.requireNonNull(wsPool, "wsPool");
        this.rpcUrl = Objects.requireNonNull(rpcUrl, "rpcUrl");
        this.headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    @Override
    protected InputStream performIO(String payload) throws IOException {
        String response = wsPool.sendRawJsonRpc(rpcUrl, headers, payload);
        return new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void close() {
        // 底层长连接由 JsonRpcWebSocketPool 统一保活、复用与停机关闭。
    }
}
