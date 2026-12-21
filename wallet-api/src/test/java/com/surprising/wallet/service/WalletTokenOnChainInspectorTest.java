package com.surprising.wallet.service;

import com.surprising.wallet.common.chain.AccountChainProfile;
import com.surprising.wallet.common.chain.ChainRpcNode;
import com.surprising.wallet.common.rpc.ChainRpcRegistry;
import org.junit.jupiter.api.Test;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeEncoder;
import org.web3j.abi.datatypes.Utf8String;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WalletTokenOnChainInspectorTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void inspectsEvmUsdt0ContractAndAllowsUsdtAlias() throws Exception {
        AccountChainProfile profile = profile("ARBITRUM", "mainnet", "EVM", 42161L);
        ChainRpcNode node = rpcNode("ARBITRUM", "mainnet", "HTTP_JSON_RPC", "https://arb.example");
        String usdt0 = "0xFd086bC7CD5C481DCC9C85ebE478A1C0b69FCbb9";

        WalletRpcClient stub = new StubWalletRpcClient(Map.of(
                "eth_chainId", MAPPER.readTree("\"0xa4b1\""),
                "eth_getCode", MAPPER.readTree("\"0x6080604052\""),
                "eth_call:0x313ce567", MAPPER.readTree("\"0x0000000000000000000000000000000000000000000000000000000000000006\""),
                "eth_call:0x95d89b41", MAPPER.readTree("\"" + encodeAbiString("USD₮0") + "\""),
                "eth_call:0x06fdde03", MAPPER.readTree("\"" + encodeAbiString("USD₮0") + "\"")
        ), Map.of());

        WalletTokenOnChainInspector inspector = new WalletTokenOnChainInspector(
                ChainRpcRegistry.ofNodes("prod", List.of(node)), stub, MAPPER);

        var view = inspector.inspect(profile, usdt0);
        assertTrue(view.verifiedOnChain());
        assertEquals("ERC20", view.standard());
        assertEquals("USD₮0", view.onChainSymbol());
        assertEquals("USDT0", view.suggestedSymbol());
        assertEquals(6, view.decimals());

        assertDoesNotThrow(() -> inspector.verifyEnabledToken(profile, "USDT", 6, usdt0));
        assertDoesNotThrow(() -> inspector.verifyEnabledToken(profile, "USDT0", 6, usdt0));
        assertThrows(IllegalArgumentException.class,
                () -> inspector.verifyEnabledToken(profile, "USDC", 6, usdt0));
        assertThrows(IllegalArgumentException.class,
                () -> inspector.verifyEnabledToken(profile, "USDT", 18, usdt0));
    }

    @Test
    void inspectsTronContractAndPopulatesBase58AndHex() throws Exception {
        AccountChainProfile profile = profile("TRON", "mainnet", "TRON", null);
        ChainRpcNode node = rpcNode("TRON", "mainnet", "HTTP_JSON", "https://api.trongrid.io");
        String base58 = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t";

        WalletRpcClient stub = new StubWalletRpcClient(Map.of(), Map.of(
                "POST:/wallet/triggerconstantcontract:decimals()",
                MAPPER.readTree("{\"constant_result\":[\"0000000000000000000000000000000000000000000000000000000000000006\"]}"),
                "POST:/wallet/triggerconstantcontract:symbol()",
                MAPPER.readTree("{\"constant_result\":[\"" + encodeAbiString("USDT").substring(2) + "\"]}"),
                "POST:/wallet/triggerconstantcontract:name()",
                MAPPER.readTree("{\"constant_result\":[\"" + encodeAbiString("Tether USD").substring(2) + "\"]}")
        ));

        WalletTokenOnChainInspector inspector = new WalletTokenOnChainInspector(
                ChainRpcRegistry.ofNodes("prod", List.of(node)), stub, MAPPER);

        var view = inspector.inspect(profile, base58);
        assertTrue(view.verifiedOnChain());
        assertEquals("TRC20", view.standard());
        assertEquals(base58, view.contractAddressBase58());
        assertEquals("41a614f803b6fd780986a42c78ec9c7f77e6ded13c", view.contractAddressHex());
        assertEquals("USDT", view.suggestedSymbol());
        assertEquals("Tether USD", view.name());
        assertEquals(6, view.decimals());
    }

    @Test
    void inspectsSolanaSplAndToken2022Mints() throws Exception {
        AccountChainProfile profile = profile("SOLANA", "mainnet", "SOLANA", null);
        ChainRpcNode node = rpcNode("SOLANA", "mainnet", "HTTP_JSON_RPC", "https://sol.example");
        String usdcMint = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v";
        String pyusdMint = "2b1kV6DkPAnxd5ixfnxCpjxmKwqjjaYmCZfHsFu24GXo";

        WalletRpcClient stub = new StubWalletRpcClient(Map.of(
                "getAccountInfo:" + usdcMint, MAPPER.readTree("""
                        {"value":{"owner":"TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA",
                        "data":{"parsed":{"type":"mint","info":{"decimals":6}}}}}
                        """),
                "getAccountInfo:" + pyusdMint, MAPPER.readTree("""
                        {"value":{"owner":"TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb",
                        "data":{"parsed":{"type":"mint","info":{"decimals":6,"extensions":[
                        {"extension":"tokenMetadata","state":{"symbol":"PYUSD","name":"PayPal USD"}}]}}}}}
                        """)
        ), Map.of());

        WalletTokenOnChainInspector inspector = new WalletTokenOnChainInspector(
                ChainRpcRegistry.ofNodes("prod", List.of(node)), stub, MAPPER);

        var spl = inspector.inspect(profile, usdcMint);
        assertTrue(spl.verifiedOnChain());
        assertEquals("SPL", spl.standard());
        assertEquals(6, spl.decimals());
        assertNull(spl.onChainSymbol());

        var token2022 = inspector.inspect(profile, pyusdMint);
        assertTrue(token2022.verifiedOnChain());
        assertEquals("SPL_2022", token2022.standard());
        assertEquals("PYUSD", token2022.suggestedSymbol());
        assertEquals("PayPal USD", token2022.name());
        assertEquals(6, token2022.decimals());
    }

    @Test
    void inspectsAptosFaAndNearNep141() throws Exception {
        AccountChainProfile aptos = profile("APTOS", "mainnet", "APTOS", null);
        ChainRpcNode aptosNode = rpcNode("APTOS", "mainnet", "HTTP_REST", "https://aptos-rest.publicnode.com");
        String aptosUsdc = "0xbae207659db88bea0cbead6da0ed00aac12edcdda169e591cd41c94180b46f3b";

        AccountChainProfile near = profile("NEAR", "mainnet", "NEAR", null);
        ChainRpcNode nearNode = rpcNode("NEAR", "mainnet", "HTTP_JSON_RPC", "https://rpc.mainnet.near.org");
        String nearMetaJson = "{\"symbol\":\"USDt\",\"name\":\"Tether USD\",\"decimals\":6}";
        StringBuilder bytesJson = new StringBuilder("[");
        byte[] raw = nearMetaJson.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < raw.length; i++) {
            if (i > 0) bytesJson.append(',');
            bytesJson.append(raw[i] & 0xff);
        }
        bytesJson.append(']');

        WalletRpcClient stub = new StubWalletRpcClient(
                Map.of("query", MAPPER.readTree("{\"result\":" + bytesJson + "}")),
                Map.of("GET:/v1/accounts/" + aptosUsdc + "/resource/0x1::fungible_asset::Metadata",
                        MAPPER.readTree("{\"data\":{\"symbol\":\"USDC\",\"name\":\"USD Coin\",\"decimals\":6}}")));

        WalletTokenOnChainInspector inspector = new WalletTokenOnChainInspector(
                ChainRpcRegistry.ofNodes("prod", List.of(aptosNode, nearNode)), stub, MAPPER);

        var aptosView = inspector.inspect(aptos, aptosUsdc);
        assertTrue(aptosView.verifiedOnChain());
        assertEquals("FA", aptosView.standard());
        assertEquals("USDC", aptosView.suggestedSymbol());
        assertEquals(6, aptosView.decimals());

        var nearView = inspector.inspect(near, "usdt.tether-token.near");
        assertTrue(nearView.verifiedOnChain());
        assertEquals("NEP141", nearView.standard());
        assertEquals("USDT", nearView.suggestedSymbol());
        assertEquals(6, nearView.decimals());
    }

    private static String encodeAbiString(String value) {
        return "0x" + FunctionEncoder.encodeConstructor(List.of(new Utf8String(value)));
    }

    private static AccountChainProfile profile(String chain, String network, String family, Long chainId) {
        AccountChainProfile p = new AccountChainProfile();
        p.setChain(chain);
        p.setNetwork(network);
        p.setFamily(family);
        p.setChainId(chainId);
        p.setEnabled(true);
        return p;
    }

    private static ChainRpcNode rpcNode(String chain, String network, String connectionType, String url) {
        ChainRpcNode node = new ChainRpcNode();
        node.setChain(chain);
        node.setNetwork(network);
        node.setEnvironment("prod");
        node.setPurpose("rpc");
        node.setConnectionType(connectionType);
        node.setRpcUrl(url);
        node.setEnabled(true);
        node.setPriority(10);
        return node;
    }

    private static final class StubWalletRpcClient extends WalletRpcClient {
        private final Map<String, JsonNode> rpcResponses;
        private final Map<String, JsonNode> restResponses;

        StubWalletRpcClient(Map<String, JsonNode> rpcResponses, Map<String, JsonNode> restResponses) {
            super(MAPPER, null);
            this.rpcResponses = rpcResponses;
            this.restResponses = restResponses;
        }

        @Override
        JsonNode jsonRpc(ChainRpcNode node, String method, Object params) {
            if ("eth_call".equals(method) && params instanceof List<?> list && !list.isEmpty()
                    && list.getFirst() instanceof Map<?, ?> call) {
                JsonNode matched = rpcResponses.get("eth_call:" + call.get("data"));
                if (matched != null) return matched;
            }
            if ("getAccountInfo".equals(method) && params instanceof List<?> list && !list.isEmpty()) {
                JsonNode matched = rpcResponses.get("getAccountInfo:" + list.getFirst());
                if (matched != null) return matched;
            }
            JsonNode direct = rpcResponses.get(method);
            if (direct != null) return direct;
            throw new IllegalStateException("Unexpected RPC call: " + method);
        }

        @Override
        JsonNode restJson(ChainRpcNode node, String method, String path, Object body) {
            String key = method + ":" + path;
            if (body instanceof Map<?, ?> map && map.containsKey("function_selector")) {
                key += ":" + map.get("function_selector");
            }
            JsonNode matched = restResponses.get(key);
            if (matched != null) return matched;
            throw new IllegalStateException("Unexpected REST call: " + key);
        }
    }
}
