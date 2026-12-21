package com.surprising.wallet.chain.rpc;

import com.sun.net.httpserver.HttpServer;
import com.surprising.wallet.chain.evm.EvmHttpServiceFactory;
import com.surprising.wallet.chain.solana.SolanaRpcClient;
import com.surprising.wallet.common.chain.AccountChainProfile;
import com.surprising.wallet.common.chain.ChainRpcNode;
import com.surprising.wallet.repository.ChainProfileRepository;
import com.surprising.wallet.repository.ChainRpcNodeRepository;
import com.surprising.wallet.service.ChainRpcNodeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.Web3jService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JsonRpcWebSocketPoolTest {
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private final ObjectMapper mapper = new ObjectMapper();
    private LocalWsRpcServer wsServer;
    private HttpServer httpServer;

    @AfterEach
    void tearDown() throws Exception {
        if (wsServer != null) {
            wsServer.close();
        }
        if (httpServer != null) {
            httpServer.stop(0);
        }
    }

    @Test
    void reusesSingleWebSocketAcrossConcurrentWeb3jCallsAndPreservesOriginalIds() throws Exception {
        wsServer = new LocalWsRpcServer(mapper);
        wsServer.start();

        try (JsonRpcWebSocketPool pool = new JsonRpcWebSocketPool(mapper, Duration.ofSeconds(5), Duration.ofSeconds(5), 0);
             EvmHttpServiceFactory factory = new EvmHttpServiceFactory(Optional.of(pool));
             ExecutorService workers = Executors.newFixedThreadPool(8)) {

            Map<String, String> headers = Map.of("Authorization", "Bearer ws-secret");
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                futures.add(workers.submit(() -> {
                    Web3jService service = factory.createService(wsServer.url(), headers);
                    Web3j web3j = Web3j.build(service);
                    try {
                        return web3j.web3ClientVersion().send().getWeb3ClientVersion();
                    } finally {
                        web3j.shutdown();
                    }
                }));
            }
            for (Future<String> future : futures) {
                assertEquals("ws-test-client", future.get(10, TimeUnit.SECONDS));
            }
            assertEquals(1, wsServer.handshakes.get(), "all 20 concurrent calls must reuse one WebSocket");
            assertEquals(1, pool.activeConnectionCount());
            assertEquals("Bearer ws-secret", wsServer.lastAuthHeader.get());
        }
    }

    @Test
    void reconnectsTransparentlyAfterPeerDisconnects() throws Exception {
        wsServer = new LocalWsRpcServer(mapper);
        wsServer.start();

        try (JsonRpcWebSocketPool pool = new JsonRpcWebSocketPool(mapper, Duration.ofSeconds(5), Duration.ofSeconds(5), 0)) {
            JsonNode first = pool.call(wsServer.url(), Map.of(), "web3_clientVersion", List.of());
            assertEquals("ws-test-client", first.path("result").asText());
            assertEquals(1, wsServer.handshakes.get());

            wsServer.dropCurrentClient();
            // Wait briefly for close notification to propagate or next call to evict stale socket
            Thread.sleep(100);

            JsonNode second;
            try {
                second = pool.call(wsServer.url(), Map.of(), "web3_clientVersion", List.of());
            } catch (IOException evictedOnStaleWrite) {
                second = pool.call(wsServer.url(), Map.of(), "web3_clientVersion", List.of());
            }
            assertEquals("ws-test-client", second.path("result").asText());
            assertTrue(wsServer.handshakes.get() >= 2, "pool must establish a fresh WebSocket after peer disconnect");
        }
    }

    @Test
    void solanaClientUsesWebSocketPrimaryAndFailsOverToHttpBackup() throws Exception {
        wsServer = new LocalWsRpcServer(mapper);
        wsServer.start();

        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":999}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        httpServer.start();
        String httpUrl = "http://127.0.0.1:" + httpServer.getAddress().getPort();

        ChainProfileRepository profiles = mock(ChainProfileRepository.class);
        when(profiles.findAccountByChain("SOLANA")).thenReturn(Optional.of(
                AccountChainProfile.builder().chain("SOLANA").network("mainnet").enabled(true).build()));
        ChainRpcNodeRepository repo = mock(ChainRpcNodeRepository.class);

        ChainRpcNode wsNode = ChainRpcNode.builder()
                .chain("SOLANA").network("mainnet").nodeLabel("publicnode-solana-mainnet-ws")
                .connectionType("WS_JSON_RPC").rpcUrl(wsServer.url()).priority(10).enabled(true).build();
        ChainRpcNode httpNode = ChainRpcNode.builder()
                .chain("SOLANA").network("mainnet").nodeLabel("publicnode-solana-mainnet-http")
                .connectionType("HTTP_JSON_RPC").rpcUrl(httpUrl).priority(20).enabled(true).build();
        when(repo.listRuntimeNodes("SOLANA", "mainnet", "prod", "rpc")).thenReturn(List.of(wsNode, httpNode));

        ChainRpcNodeService nodeService = new ChainRpcNodeService(repo, "prod", 4);
        try (JsonRpcWebSocketPool pool = new JsonRpcWebSocketPool(mapper, Duration.ofSeconds(3), Duration.ofSeconds(3), 0)) {
            SolanaRpcClient solana = new SolanaRpcClient(mapper, profiles, nodeService, Optional.of(pool));

            // 1) Primary WS succeeds
            assertEquals(777L, solana.getSlot());
            assertEquals(1, wsServer.handshakes.get());

            // 2) Stop WS server -> automatic failover to HTTP backup
            wsServer.close();
            wsServer = null;
            assertEquals(999L, solana.getSlot());
        }
    }

    @Test
    void providerLimitIsolatesDifferentChainsSharingPublicNode() throws Exception {
        ChainRpcNodeRepository repo = mock(ChainRpcNodeRepository.class);
        ChainRpcNodeService nodeService = new ChainRpcNodeService(repo, "prod", 1);

        ChainRpcNode ethNode = ChainRpcNode.builder()
                .chain("ETH").network("mainnet").nodeLabel("publicnode-eth-mainnet-ws")
                .rpcUrl("wss://ethereum-rpc.publicnode.com").minRequestIntervalMs(0).build();
        ChainRpcNode bnbNode = ChainRpcNode.builder()
                .chain("BNB").network("mainnet").nodeLabel("publicnode-bnb-mainnet-ws")
                .rpcUrl("wss://bsc-rpc.publicnode.com").minRequestIntervalMs(0).build();

        CountDownLatch bothEntered = new CountDownLatch(2);
        AtomicBoolean concurrent = new AtomicBoolean(false);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> f1 = executor.submit(() -> {
                try {
                    nodeService.withProviderLimit(ethNode, () -> {
                        bothEntered.countDown();
                        if (bothEntered.await(2, TimeUnit.SECONDS)) {
                            concurrent.set(true);
                        }
                        return "eth";
                    });
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            Future<?> f2 = executor.submit(() -> {
                try {
                    nodeService.withProviderLimit(bnbNode, () -> {
                        bothEntered.countDown();
                        if (bothEntered.await(2, TimeUnit.SECONDS)) {
                            concurrent.set(true);
                        }
                        return "bnb";
                    });
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
        }
        assertTrue(concurrent.get(), "ETH and BNB on PublicNode must not block each other");
    }

    /** Minimal RFC 6455 text-frame WebSocket JSON-RPC server for deterministic unit testing. */
    private static final class LocalWsRpcServer implements AutoCloseable {
        private final ObjectMapper mapper;
        private final ServerSocket serverSocket;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final AtomicInteger handshakes = new AtomicInteger();
        private final AtomicReference<String> lastAuthHeader = new AtomicReference<>();
        private final AtomicReference<Socket> currentClient = new AtomicReference<>();
        private volatile boolean running = true;

        LocalWsRpcServer(ObjectMapper mapper) throws IOException {
            this.mapper = mapper;
            this.serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        }

        String url() {
            return "ws://127.0.0.1:" + serverSocket.getLocalPort() + "/ws";
        }

        void start() {
            executor.submit(() -> {
                while (running) {
                    try {
                        Socket client = serverSocket.accept();
                        currentClient.set(client);
                        executor.submit(() -> handleClient(client));
                    } catch (IOException ignored) {
                        if (!running) {
                            break;
                        }
                    }
                }
            });
        }

        void dropCurrentClient() {
            Socket client = currentClient.getAndSet(null);
            if (client != null) {
                try {
                    client.close();
                } catch (IOException ignored) {
                }
            }
        }

        private void handleClient(Socket socket) {
            try (socket) {
                InputStream in = new BufferedInputStream(socket.getInputStream());
                OutputStream out = socket.getOutputStream();
                String key = readHandshake(in);
                if (key == null) {
                    return;
                }
                handshakes.incrementAndGet();
                String accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1")
                                .digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII)));
                String response = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                while (running && !socket.isClosed()) {
                    Frame frame = readFrame(in);
                    if (frame == null || frame.opcode == 0x8) {
                        break;
                    }
                    if (frame.opcode == 0x9) { // Ping -> Pong
                        writeFrame(out, 0xA, frame.payload);
                        continue;
                    }
                    if (frame.opcode == 0x1) { // Text
                        JsonNode req = mapper.readTree(new String(frame.payload, StandardCharsets.UTF_8));
                        long id = req.path("id").asLong();
                        String method = req.path("method").asText();
                        Object result = switch (method) {
                            case "getSlot" -> 777L;
                            case "eth_blockNumber" -> "0x10";
                            default -> "ws-test-client";
                        };
                        byte[] respBytes = mapper.writeValueAsString(
                                Map.of("jsonrpc", "2.0", "id", id, "result", result))
                                .getBytes(StandardCharsets.UTF_8);
                        writeFrame(out, 0x1, respBytes);
                    }
                }
            } catch (Exception ignored) {
            }
        }

        private String readHandshake(InputStream in) throws IOException {
            ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
            int prev3 = 0, prev2 = 0, prev1 = 0, curr;
            while ((curr = in.read()) != -1) {
                headerBytes.write(curr);
                if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && curr == '\n') {
                    break;
                }
                prev3 = prev2;
                prev2 = prev1;
                prev1 = curr;
            }
            if (curr == -1) {
                return null;
            }
            String key = null;
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new java.io.ByteArrayInputStream(headerBytes.toByteArray()), StandardCharsets.US_ASCII));
            for (String line; (line = reader.readLine()) != null && !line.isEmpty(); ) {
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                if ("Sec-WebSocket-Key".equalsIgnoreCase(name)) {
                    key = value;
                } else if ("Authorization".equalsIgnoreCase(name)) {
                    lastAuthHeader.set(value);
                }
            }
            return key;
        }

        private static Frame readFrame(InputStream in) throws IOException {
            int b1 = in.read();
            if (b1 == -1) {
                return null;
            }
            int b2 = in.read();
            if (b2 == -1) {
                return null;
            }
            int opcode = b1 & 0x0F;
            boolean masked = (b2 & 0x80) != 0;
            long len = b2 & 0x7F;
            if (len == 126) {
                len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    len = (len << 8) | (in.read() & 0xFF);
                }
            }
            byte[] mask = new byte[4];
            if (masked) {
                readFully(in, mask);
            }
            byte[] payload = new byte[(int) len];
            readFully(in, payload);
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i % 4];
                }
            }
            return new Frame(opcode, payload);
        }

        private static void readFully(InputStream in, byte[] buf) throws IOException {
            int offset = 0;
            while (offset < buf.length) {
                int n = in.read(buf, offset, buf.length - offset);
                if (n == -1) {
                    throw new EOFException("Unexpected EOF");
                }
                offset += n;
            }
        }

        private static void writeFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
            out.write(0x80 | (opcode & 0x0F));
            if (payload.length < 126) {
                out.write(payload.length);
            } else if (payload.length <= 65535) {
                out.write(126);
                out.write((payload.length >>> 8) & 0xFF);
                out.write(payload.length & 0xFF);
            } else {
                out.write(127);
                for (int i = 7; i >= 0; i--) {
                    out.write((int) ((payload.length >>> (8 * i)) & 0xFF));
                }
            }
            out.write(payload);
            out.flush();
        }

        @Override
        public void close() throws IOException {
            running = false;
            dropCurrentClient();
            serverSocket.close();
            executor.shutdownNow();
        }

        private record Frame(int opcode, byte[] payload) { }
    }
}
