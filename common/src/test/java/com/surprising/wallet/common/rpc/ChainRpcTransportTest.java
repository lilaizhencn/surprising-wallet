package com.surprising.wallet.common.rpc;

import com.sun.net.httpserver.HttpServer;
import com.surprising.wallet.common.chain.ChainRpcNode;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ChainRpcTransportTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void switchesProviderAutomaticallyAndAppliesCooldown() throws Exception {
        AtomicInteger primaryHits = new AtomicInteger();
        AtomicInteger backupHits = new AtomicInteger();

        HttpServer primary = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        primary.createContext("/", ex -> {
            primaryHits.incrementAndGet();
            byte[] err = "upstream overloaded".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(503, err.length);
            ex.getResponseBody().write(err);
            ex.close();
        });
        primary.start();

        HttpServer backup = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backup.createContext("/", ex -> {
            backupHits.incrementAndGet();
            byte[] ok = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"0x1234\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
        });
        backup.start();

        try (JsonRpcWebSocketPool wsPool = new JsonRpcWebSocketPool(mapper, Duration.ofSeconds(3), Duration.ofSeconds(3), 0)) {
            ChainRpcProperties props = new ChainRpcProperties();
            props.setDefaultTimeout(Duration.ofSeconds(3));
            props.setCooldownAfterFailures(2);
            props.setCooldownDuration(Duration.ofSeconds(30));

            ChainRpcNode node1 = ChainRpcNode.builder()
                    .id(1L).chain("ETH").network("sepolia").environment("*")
                    .nodeLabel("primary-rpc").purpose("rpc").connectionType("HTTP_JSON_RPC")
                    .rpcUrl("http://127.0.0.1:" + primary.getAddress().getPort())
                    .priority(10).enabled(true).build();
            ChainRpcNode node2 = ChainRpcNode.builder()
                    .id(2L).chain("ETH").network("sepolia").environment("*")
                    .nodeLabel("backup-rpc").purpose("rpc").connectionType("HTTP_JSON_RPC")
                    .rpcUrl("http://127.0.0.1:" + backup.getAddress().getPort())
                    .priority(20).enabled(true).build();

            ChainRpcRegistry registry = ChainRpcRegistry.ofNodes("test2", List.of(node1, node2));
            ChainRpcTransport transport = new ChainRpcTransport(registry, wsPool, mapper, props);

            // First 2 calls try primary -> fail -> seamlessly switch to backup
            assertEquals("0x1234", transport.jsonRpcResult("ETH", "sepolia", "eth_blockNumber", List.of()).asText());
            assertEquals("0x1234", transport.jsonRpcResult("ETH", "sepolia", "eth_blockNumber", List.of()).asText());
            assertEquals(2, primaryHits.get());
            assertEquals(2, backupHits.get());
            assertTrue(transport.isInCooldown(node1));

            // 3rd call skips cooled-down primary and hits backup directly
            assertEquals("0x1234", transport.jsonRpcResult("ETH", "sepolia", "eth_blockNumber", List.of()).asText());
            assertEquals(2, primaryHits.get());
            assertEquals(3, backupHits.get());
        } finally {
            primary.stop(0);
            backup.stop(0);
        }
    }

    @Test
    void masksSensitiveTokensInUrlForReadOnlyDisplay() {
        assertEquals("https://eth-sepolia.g.alchemy.com/v2/abcd****",
                ChainRpcTransport.maskUrl("https://eth-sepolia.g.alchemy.com/v2/abcdefghijklmnop123456"));
        assertEquals("wss://ethereum-rpc.publicnode.com",
                ChainRpcTransport.maskUrl("wss://ethereum-rpc.publicnode.com"));
        assertEquals("tron-grpc.publicnode.com:443",
                ChainRpcTransport.maskUrl("tron-grpc.publicnode.com:443"));
    }

    @Test
    void isolatesScopeKeyByProviderChainAndNetwork() {
        ChainRpcNode eth = ChainRpcNode.builder().chain("ETH").network("mainnet")
                .nodeLabel("publicnode-eth").rpcUrl("wss://ethereum-rpc.publicnode.com").build();
        ChainRpcNode sol = ChainRpcNode.builder().chain("SOLANA").network("mainnet")
                .nodeLabel("publicnode-sol").rpcUrl("wss://solana-rpc.publicnode.com").build();
        assertNotEquals(ChainRpcTransport.scopeKey(eth), ChainRpcTransport.scopeKey(sol));
    }
}
