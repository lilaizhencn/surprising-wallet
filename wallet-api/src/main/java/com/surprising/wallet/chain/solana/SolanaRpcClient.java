package com.surprising.wallet.chain.solana;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.surprising.wallet.service.ChainRpcNodeService;
import com.surprising.wallet.repository.ChainProfileRepository;
import org.springframework.stereotype.Component;

import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Solana JSON-RPC 客户端；底层 WS/HTTP 协议路由、重试与多平台故障转移由 {@link ChainRpcNodeService} 统一承担。
 */
@Component
public class SolanaRpcClient {
    private static final String CHAIN = "SOLANA";

    private final ObjectMapper objectMapper;
    private final ChainProfileRepository profiles;
    private final ChainRpcNodeService rpcNodeService;

    public SolanaRpcClient(ObjectMapper objectMapper, ChainProfileRepository profiles,
                           ChainRpcNodeService rpcNodeService) {
        this.objectMapper = objectMapper;
        this.profiles = profiles;
        this.rpcNodeService = rpcNodeService;
    }
    /**
     * 检查节点健康状态。
     *
     * @return true 表示节点正常（返回 "ok"）
     */
    public boolean health() {
        return "ok".equals(call("getHealth", List.of()).asText());
    }
    /**
     * 获取当前 slot 高度。
     *
     * @return 当前 slot 号
     */
    public long getSlot() {
        return call("getSlot", List.of(commitment())).asLong();
    }
    /**
     * 查询账户 SOL 余额。
     *
     * @param address Solana 地址
     * @return 余额（lamports）
     */
    public long getBalance(String address) {
        return call("getBalance", List.of(address, commitment())).path("value").asLong();
    }
    /**
     * 获取最新区块哈希（用于交易中的 recent blockhash）。
     *
     * @return base58 编码的 blockhash
     */
    public String getLatestBlockhash() {
        return call("getLatestBlockhash", List.of(commitment()))
                .path("value").path("blockhash").asText();
    }
    /**
     * 请求空投（仅 devnet/testnet 可用）。
     *
     * @param address  接收地址
     * @param lamports 空投数量（lamports）
     * @return 交易签名
     */
    public String requestAirdrop(String address, long lamports) {
        return call("requestAirdrop", List.of(address, lamports, commitment())).asText();
    }
    /**
     * 获取免除租金所需的最低余额。
     *
     * @param dataLength 账户数据长度（字节）
     * @return 最低余额（lamports）
     */
    public long minimumBalanceForRentExemption(long dataLength) {
        if (dataLength < 0) {
            throw new IllegalArgumentException("Solana rent data length must be non-negative");
        }
        return call("getMinimumBalanceForRentExemption", List.of(dataLength)).asLong();
    }
    /**
     * 广播已签名的交易。
     *
     * @param serializedTransaction 序列化后的交易字节
     * @return 交易签名
     */
    public String sendTransaction(byte[] serializedTransaction) {
        ObjectNode config = objectMapper.createObjectNode();
        config.put("encoding", "base64");
        config.put("skipPreflight", false);
        config.put("preflightCommitment", "confirmed");
        config.put("maxRetries", 5);
        return call("sendTransaction", List.of(
                Base64.getEncoder().encodeToString(serializedTransaction), config)).asText();
    }
    /**
     * 查询签名状态（含确认次数和错误信息）。
     *
     * @param signature 交易签名
     * @return 签名状态，null 表示未找到
     */
    public JsonNode getSignatureStatus(String signature) {
        ObjectNode config = objectMapper.createObjectNode();
        config.put("searchTransactionHistory", true);
        JsonNode values = call("getSignatureStatuses", List.of(List.of(signature), config)).path("value");
        return values.isArray() && !values.isEmpty() ? values.get(0) : null;
    }
    /**
     * 获取地址的签名历史列表。
     *
     * @param address Solana 地址
     * @param limit   返回条数上限
     * @return 签名数组
     */
    public ArrayNode getSignaturesForAddress(String address, int limit) {
        ObjectNode config = objectMapper.createObjectNode();
        config.put("limit", limit);
        config.put("commitment", "confirmed");
        JsonNode result = call("getSignaturesForAddress", List.of(address, config));
        return result.isArray() ? (ArrayNode) result : objectMapper.createArrayNode();
    }
    /**
     * 获取交易详情（jsonParsed 编码）。
     *
     * @param signature 交易签名
     * @return 交易详情，包含 meta 和 instructions
     */
    public JsonNode getTransaction(String signature) {
        ObjectNode config = objectMapper.createObjectNode();
        config.put("encoding", "jsonParsed");
        config.put("commitment", "confirmed");
        config.put("maxSupportedTransactionVersion", 0);
        return call("getTransaction", List.of(signature, config));
    }
    /** Exact base64 wire and execution metadata for MPC receipt verification. */
    public JsonNode getRawTransaction(String signature) {
        return call("getTransaction",List.of(signature,Map.of("encoding","base64","commitment","confirmed","maxSupportedTransactionVersion",0)));
    }
    /** 获取账户信息（jsonParsed 编码），不存在返回 null。 */
    public JsonNode getAccountInfo(String address) {
        ObjectNode config = commitment();
        config.put("encoding", "jsonParsed");
        return call("getAccountInfo", List.of(address, config)).path("value");
    }
    /**
     * 按所有者查询 SPL Token 账户。
     *
     * @param ownerAddress 所有者地址
     * @param mintAddress  Token Mint 地址
     * @return Token 账户数组
     */
    public JsonNode getTokenAccountsByOwner(String ownerAddress, String mintAddress) {
        ObjectNode filter = objectMapper.createObjectNode();
        filter.put("mint", mintAddress);
        ObjectNode config = commitment();
        config.put("encoding", "jsonParsed");
        return call("getTokenAccountsByOwner", List.of(ownerAddress, filter, config)).path("value");
    }
    /**
     * 查询 Token 账户余额。
     *
     * @param tokenAccount Token 账户地址
     * @return 余额（原子单位）
     */
    public long getTokenAccountBalance(String tokenAccount) {
        return call("getTokenAccountBalance", List.of(tokenAccount, commitment()))
                .path("value").path("amount").asLong();
    }
    public JsonNode call(String method, List<?> params) {
        String network = profiles.findAccountByChain(CHAIN)
                .orElseThrow(() -> new IllegalStateException("missing enabled chain_profile for " + CHAIN))
                .getNetwork();
        return rpcNodeService.jsonRpcResult(CHAIN, network, method, params);
    }

    private ObjectNode commitment() {
        ObjectNode config = objectMapper.createObjectNode();
        config.put("commitment", "confirmed");
        return config;
    }
}
