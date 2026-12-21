package com.surprising.wallet.service;

import com.surprising.wallet.common.chain.AccountChainProfile;
import com.surprising.wallet.common.chain.ChainRpcNode;
import com.surprising.wallet.common.rpc.ChainRpcRegistry;
import com.surprising.wallet.sdk.signing.tron.TronAddressCodec;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Bytes32;
import org.web3j.utils.Numeric;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 链上 Token 元数据探测与启用前强校验辅助器。
 *
 * <p>支持 EVM、TRON、Solana、Aptos、NEAR 的链上合约/资产信息自动拉取与存在性/精度核验；
 * 其他链返回明确提示，不阻塞人工配置。</p>
 */
final class WalletTokenOnChainInspector {
    private static final String SOLANA_SPL_TOKEN_PROGRAM = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA";
    private static final String SOLANA_TOKEN_2022_PROGRAM = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb";

    private final ChainRpcRegistry chainRpcRegistry;
    private final WalletRpcClient rpcClient;
    private final ObjectMapper mapper;

    WalletTokenOnChainInspector(ChainRpcRegistry chainRpcRegistry,
                                WalletRpcClient rpcClient,
                                ObjectMapper mapper) {
        this.chainRpcRegistry = chainRpcRegistry;
        this.rpcClient = rpcClient;
        this.mapper = mapper;
    }

    WalletTokenConfigService.TokenInspectView inspect(AccountChainProfile profile, String rawContractAddress) {
        String address = rawContractAddress == null ? "" : rawContractAddress.trim();
        if (address.isEmpty()) {
            throw new IllegalArgumentException("contractAddress is required");
        }
        String family = upper(profile.getFamily());
        String chain = upper(profile.getChain());
        if (family.contains("EVM")) {
            return inspectEvm(profile, address);
        }
        if ("TRON".equals(chain) || family.contains("TRON")) {
            return inspectTron(profile, address);
        }
        if ("SOLANA".equals(chain) || family.contains("SOLANA")) {
            return inspectSolana(profile, address);
        }
        if ("APTOS".equals(chain) || family.contains("APTOS")) {
            return inspectAptos(profile, address);
        }
        if ("NEAR".equals(chain) || family.contains("NEAR")) {
            return inspectNear(profile, address);
        }
        return new WalletTokenConfigService.TokenInspectView(
                profile.getChain(), profile.getNetwork(), profile.getFamily(),
                address, null, null, defaultStandard(chain), null, null, null, null, false,
                "Automatic on-chain lookup is not yet supported for " + profile.getChain()
                        + "; please verify contract metadata manually.");
    }

    void verifyEnabledToken(AccountChainProfile profile, String symbol, int decimals, String contractAddress) {
        String family = upper(profile.getFamily());
        String chain = upper(profile.getChain());
        if (family.contains("EVM")) {
            WalletTokenConfigService.TokenInspectView inspected = inspectEvm(profile, contractAddress);
            assertDecimalsAndSymbolMatch(symbol, decimals, inspected);
            return;
        }
        if ("TRON".equals(chain) || family.contains("TRON")) {
            if (findHttpNode(profile.getChain(), profile.getNetwork()).isPresent()) {
                assertDecimalsAndSymbolMatch(symbol, decimals, inspectTron(profile, contractAddress));
            }
            return;
        }
        if ("SOLANA".equals(chain) || family.contains("SOLANA")) {
            if (chainRpcRegistry.findTokenValidationNode(profile.getChain(), profile.getNetwork()).isPresent()) {
                assertDecimalsAndSymbolMatch(symbol, decimals, inspectSolana(profile, contractAddress));
            }
            return;
        }
        if ("APTOS".equals(chain) || family.contains("APTOS")) {
            if (findHttpNode(profile.getChain(), profile.getNetwork()).isPresent()) {
                assertDecimalsAndSymbolMatch(symbol, decimals, inspectAptos(profile, contractAddress));
            }
            return;
        }
        if ("NEAR".equals(chain) || family.contains("NEAR")) {
            if (chainRpcRegistry.findTokenValidationNode(profile.getChain(), profile.getNetwork()).isPresent()) {
                assertDecimalsAndSymbolMatch(symbol, decimals, inspectNear(profile, contractAddress));
            }
        }
    }

    private void assertDecimalsAndSymbolMatch(String configuredSymbol, int configuredDecimals,
                                              WalletTokenConfigService.TokenInspectView inspected) {
        if (inspected.decimals() != null && inspected.decimals() != configuredDecimals) {
            throw new IllegalArgumentException(
                    "configured decimals (" + configuredDecimals + ") do not match on-chain token decimals ("
                            + inspected.decimals() + ")");
        }
        if (inspected.onChainSymbol() != null && !inspected.onChainSymbol().isBlank()
                && !symbolsCompatible(configuredSymbol, inspected.onChainSymbol())) {
            throw new IllegalArgumentException(
                    "configured symbol (" + configuredSymbol + ") does not match on-chain token symbol ("
                            + inspected.onChainSymbol() + ")");
        }
    }

    private WalletTokenConfigService.TokenInspectView inspectEvm(AccountChainProfile profile, String address) {
        if (!address.matches("(?i)^0x[0-9a-f]{40}$") || address.matches("(?i)^0x0{40}$")) {
            throw new IllegalArgumentException("EVM contractAddress must be a non-zero 20-byte hex address");
        }
        ChainRpcNode rpc = requireJsonRpcNode(profile.getChain(), profile.getNetwork());
        if (profile.getChainId() != null) {
            BigInteger observedChainId = quantity(rpcClient.jsonRpc(rpc, "eth_chainId", List.of()), "chain id");
            if (!observedChainId.equals(BigInteger.valueOf(profile.getChainId()))) {
                throw new IllegalStateException("token validation RPC chain id does not match chain profile");
            }
        }
        String code = textResult(rpcClient.jsonRpc(rpc, "eth_getCode", List.of(address, "latest")), "contract code");
        if (!code.matches("(?i)^0x[0-9a-f]+$") || code.matches("(?i)^0x0*$")) {
            throw new IllegalArgumentException("contractAddress has no deployed bytecode on the configured network");
        }
        int decimals = quantity(
                rpcClient.jsonRpc(rpc, "eth_call", List.of(Map.of("to", address, "data", "0x313ce567"), "latest")),
                "token decimals").intValueExact();
        String onChainSymbol = abiString(textResult(
                rpcClient.jsonRpc(rpc, "eth_call", List.of(Map.of("to", address, "data", "0x95d89b41"), "latest")),
                "token symbol"));
        String name = tryEvmName(rpc, address);
        return new WalletTokenConfigService.TokenInspectView(
                profile.getChain(), profile.getNetwork(), profile.getFamily(),
                address, null, null, "ERC20",
                onChainSymbol, suggestSymbol(onChainSymbol), name, decimals, true,
                "Verified deployed ERC-20 contract on-chain.");
    }

    private String tryEvmName(ChainRpcNode rpc, String address) {
        try {
            String raw = textResult(
                    rpcClient.jsonRpc(rpc, "eth_call", List.of(Map.of("to", address, "data", "0x06fdde03"), "latest")),
                    "token name");
            return abiString(raw);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private WalletTokenConfigService.TokenInspectView inspectTron(AccountChainProfile profile, String address) {
        String base58;
        String hex;
        if (address.startsWith("T")) {
            hex = TronAddressCodec.base58ToHex(address);
            base58 = address;
        } else {
            hex = TronAddressCodec.normalizeHexAddress(address);
            base58 = TronAddressCodec.hexToBase58(hex);
        }
        ChainRpcNode httpNode = findHttpNode(profile.getChain(), profile.getNetwork())
                .orElseThrow(() -> new IllegalStateException(
                        "an enabled TRON HTTP node is required to inspect a TRC-20 token"));
        String decimalsHex = tronConstantCall(httpNode, hex, "decimals()");
        int decimals = new BigInteger(Numeric.cleanHexPrefix(decimalsHex), 16).intValueExact();
        String symbolHex = tronConstantCall(httpNode, hex, "symbol()");
        String onChainSymbol = abiString("0x" + Numeric.cleanHexPrefix(symbolHex));
        String name = null;
        try {
            name = abiString("0x" + Numeric.cleanHexPrefix(tronConstantCall(httpNode, hex, "name()")));
        } catch (RuntimeException ignored) {
            // Optional metadata
        }
        return new WalletTokenConfigService.TokenInspectView(
                profile.getChain(), profile.getNetwork(), profile.getFamily(),
                base58, base58, hex, "TRC20",
                onChainSymbol, suggestSymbol(onChainSymbol), name, decimals, true,
                "Verified deployed TRC-20 contract on-chain.");
    }

    private String tronConstantCall(ChainRpcNode node, String contractHex, String selector) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("owner_address", contractHex);
        body.put("contract_address", contractHex);
        body.put("function_selector", selector);
        body.put("parameter", "");
        JsonNode response = rpcClient.restJson(node, "POST", "/wallet/triggerconstantcontract", body);
        JsonNode constantResult = response.path("constant_result");
        if (!constantResult.isArray() || constantResult.isEmpty() || constantResult.get(0).asText("").isBlank()) {
            throw new IllegalArgumentException(
                    "TRON contractAddress does not respond to TRC-20 " + selector);
        }
        return constantResult.get(0).asText();
    }

    private WalletTokenConfigService.TokenInspectView inspectSolana(AccountChainProfile profile, String address) {
        if (!address.matches("^[1-9A-HJ-NP-Za-km-z]{32,44}$")) {
            throw new IllegalArgumentException("Solana mint address must be a valid Base58 public key");
        }
        ChainRpcNode rpc = requireJsonRpcNode(profile.getChain(), profile.getNetwork());
        JsonNode result = rpcClient.jsonRpc(rpc, "getAccountInfo",
                List.of(address, Map.of("encoding", "jsonParsed")));
        JsonNode value = result.path("value");
        if (value.isMissingNode() || value.isNull()) {
            throw new IllegalArgumentException("Solana mint account does not exist on the configured network");
        }
        String owner = value.path("owner").asText("");
        String standard;
        if (SOLANA_SPL_TOKEN_PROGRAM.equals(owner)) {
            standard = "SPL";
        } else if (SOLANA_TOKEN_2022_PROGRAM.equals(owner)) {
            standard = "SPL_2022";
        } else {
            throw new IllegalArgumentException("Solana account is not owned by the SPL Token or Token-2022 program");
        }
        JsonNode parsed = value.path("data").path("parsed");
        if (!"mint".equals(parsed.path("type").asText(""))) {
            throw new IllegalArgumentException("Solana account is not a token mint");
        }
        JsonNode info = parsed.path("info");
        if (!info.has("decimals") || !info.get("decimals").isIntegralNumber()) {
            throw new IllegalStateException("Solana mint account did not return decimals");
        }
        int decimals = info.get("decimals").asInt();
        String onChainSymbol = null;
        String name = null;
        JsonNode extensions = info.path("extensions");
        if (extensions.isArray()) {
            for (JsonNode ext : extensions) {
                if ("tokenMetadata".equals(ext.path("extension").asText(""))) {
                    JsonNode state = ext.path("state");
                    String sym = state.path("symbol").asText("").trim();
                    String nm = state.path("name").asText("").trim();
                    if (!sym.isEmpty()) onChainSymbol = sym;
                    if (!nm.isEmpty()) name = nm;
                }
            }
        }
        String detail = "SPL_2022".equals(standard)
                ? "Verified Solana Token-2022 mint on-chain (note: Token-2022 requires Token Extensions program support)."
                : "Verified Solana SPL Token mint on-chain. Standard SPL mints do not store symbol on the mint account; please confirm symbol.";
        return new WalletTokenConfigService.TokenInspectView(
                profile.getChain(), profile.getNetwork(), profile.getFamily(),
                address, address, null, standard,
                onChainSymbol, suggestSymbol(onChainSymbol), name, decimals, true, detail);
    }

    private WalletTokenConfigService.TokenInspectView inspectAptos(AccountChainProfile profile, String address) {
        if (!address.matches("(?i)^0x[0-9a-f]{1,64}$")) {
            throw new IllegalArgumentException("Aptos Fungible Asset address must be a valid 0x hex address");
        }
        ChainRpcNode httpNode = findHttpNode(profile.getChain(), profile.getNetwork())
                .orElseThrow(() -> new IllegalStateException(
                        "an enabled Aptos REST node is required to inspect a Fungible Asset"));
        String baseUrl = httpNode.getRpcUrl() == null ? "" : httpNode.getRpcUrl().trim();
        String prefix = baseUrl.endsWith("/v1") || baseUrl.endsWith("/v1/") ? "" : "/v1";
        String path = prefix + "/accounts/" + address + "/resource/0x1::fungible_asset::Metadata";
        JsonNode response = rpcClient.restJson(httpNode, "GET", path, null);
        JsonNode data = response.path("data");
        if (data.isMissingNode() || !data.has("decimals")) {
            throw new IllegalArgumentException("Aptos address does not have 0x1::fungible_asset::Metadata on-chain");
        }
        String onChainSymbol = data.path("symbol").asText("").trim();
        String name = data.path("name").asText("").trim();
        int decimals = data.path("decimals").asInt();
        return new WalletTokenConfigService.TokenInspectView(
                profile.getChain(), profile.getNetwork(), profile.getFamily(),
                address, null, null, "FA",
                onChainSymbol.isEmpty() ? null : onChainSymbol,
                suggestSymbol(onChainSymbol),
                name.isEmpty() ? null : name,
                decimals, true,
                "Verified Aptos Fungible Asset metadata on-chain.");
    }

    private WalletTokenConfigService.TokenInspectView inspectNear(AccountChainProfile profile, String address) {
        ChainRpcNode rpc = requireJsonRpcNode(profile.getChain(), profile.getNetwork());
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("request_type", "call_function");
        params.put("finality", "final");
        params.put("account_id", address);
        params.put("method_name", "ft_metadata");
        params.put("args_base64", "e30=");
        JsonNode result = rpcClient.jsonRpc(rpc, "query", params);
        JsonNode bytesNode = result.path("result");
        if (!bytesNode.isArray() || bytesNode.isEmpty()) {
            throw new IllegalArgumentException("NEAR contract did not return NEP-141 ft_metadata");
        }
        byte[] raw = new byte[bytesNode.size()];
        for (int i = 0; i < bytesNode.size(); i++) {
            raw[i] = (byte) bytesNode.get(i).asInt();
        }
        JsonNode meta;
        try {
            meta = mapper.readTree(new String(raw, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("NEAR ft_metadata returned invalid JSON", e);
        }
        if (!meta.has("decimals")) {
            throw new IllegalArgumentException("NEAR ft_metadata is missing decimals");
        }
        String onChainSymbol = meta.path("symbol").asText("").trim();
        String name = meta.path("name").asText("").trim();
        int decimals = meta.path("decimals").asInt();
        return new WalletTokenConfigService.TokenInspectView(
                profile.getChain(), profile.getNetwork(), profile.getFamily(),
                address, null, null, "NEP141",
                onChainSymbol.isEmpty() ? null : onChainSymbol,
                suggestSymbol(onChainSymbol),
                name.isEmpty() ? null : name,
                decimals, true,
                "Verified NEAR NEP-141 fungible token metadata on-chain.");
    }

    private ChainRpcNode requireJsonRpcNode(String chain, String network) {
        return chainRpcRegistry.findTokenValidationNode(chain, network)
                .orElseThrow(() -> new IllegalStateException(
                        "an enabled JSON-RPC node is required to validate/inspect a token on " + chain));
    }

    private Optional<ChainRpcNode> findHttpNode(String chain, String network) {
        return chainRpcRegistry.listByChain(chain, network).stream()
                .filter(n -> Boolean.TRUE.equals(n.getEnabled()))
                .filter(n -> chainRpcRegistry.matchesEnvironment(n, chainRpcRegistry.environment()))
                .filter(n -> n.getRpcUrl() != null && (n.getRpcUrl().startsWith("http://") || n.getRpcUrl().startsWith("https://")))
                .min(Comparator.comparingInt((ChainRpcNode n) -> n.getPriority() == null ? 100 : n.getPriority()));
    }

    static boolean symbolsCompatible(String configuredSymbol, String onChainSymbol) {
        if (configuredSymbol == null || onChainSymbol == null) return false;
        String cfg = configuredSymbol.trim().toUpperCase(Locale.ROOT);
        String raw = onChainSymbol.trim();
        if (cfg.equalsIgnoreCase(raw)) return true;
        String sanitized = suggestSymbol(raw);
        if (sanitized != null && cfg.equalsIgnoreCase(sanitized)) return true;
        // Allow canonical USDT alias for omnichain USDT0 / USD₮0 contracts
        return "USDT".equals(cfg) && ("USDT0".equals(sanitized) || "USDT".equals(sanitized));
    }

    static String suggestSymbol(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String normalized = raw.trim()
                .replace("₮", "T")
                .replaceAll("[^A-Za-z0-9_]", "")
                .toUpperCase(Locale.ROOT);
        if (normalized.length() > 32) {
            normalized = normalized.substring(0, 32);
        }
        return normalized.isEmpty() ? null : normalized;
    }

    private static String defaultStandard(String chain) {
        return switch (chain) {
            case "SUI" -> "COIN";
            case "TON" -> "JETTON";
            case "DOT" -> "ASSET_HUB";
            case "XRP" -> "IOU";
            default -> "TOKEN";
        };
    }

    private static BigInteger quantity(JsonNode result, String field) {
        String value = textResult(result, field);
        if (!value.matches("(?i)^0x[0-9a-f]+$")) {
            throw new IllegalStateException(field + " returned an invalid EVM quantity");
        }
        return new BigInteger(Numeric.cleanHexPrefix(value), 16);
    }

    private static String textResult(JsonNode result, String field) {
        if (!result.isTextual() || result.asText().isBlank()) {
            throw new IllegalStateException(field + " returned an empty result");
        }
        return result.asText();
    }

    private static String abiString(String encoded) {
        if (!encoded.matches("(?i)^0x[0-9a-f]*$")) {
            throw new IllegalStateException("token metadata returned invalid ABI data");
        }
        String value;
        try {
            if (Numeric.cleanHexPrefix(encoded).length() == 64) {
                byte[] bytes = ((Bytes32) FunctionReturnDecoder.decode(encoded,
                        org.web3j.abi.Utils.convert(List.of(new TypeReference<Bytes32>() { }))).getFirst()).getValue();
                int length = bytes.length;
                while (length > 0 && bytes[length - 1] == 0) length--;
                value = new String(bytes, 0, length, StandardCharsets.UTF_8).trim();
            } else {
                var decoded = FunctionReturnDecoder.decode(encoded,
                        org.web3j.abi.Utils.convert(List.of(new TypeReference<Utf8String>() { })));
                value = ((Utf8String) decoded.getFirst()).getValue().trim();
            }
        } catch (RuntimeException error) {
            throw new IllegalStateException("token metadata returned invalid ABI data", error);
        }
        if (value.isEmpty()) {
            throw new IllegalStateException("token metadata returned an empty value");
        }
        return value;
    }

    private static String upper(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }
}
