package com.surprising.wallet.chain.near;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.surprising.wallet.service.ChainRpcNodeService;
import com.surprising.wallet.repository.ChainProfileRepository;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.util.Base64;
import java.util.Optional;

/**
 * NEAR 链 JSON-RPC 客户端；底层 HTTP/WS 协议与多平台切换由 {@link ChainRpcNodeService} 承担。
 */
@Component
public class NearRpcClient {
    private static final String CHAIN = "NEAR";

    private final ObjectMapper objectMapper;
    private final ChainProfileRepository profiles;
    private final ChainRpcNodeService rpcNodeService;
    private final Optional<String> boundNetwork;

    @org.springframework.beans.factory.annotation.Autowired
    public NearRpcClient(ObjectMapper objectMapper, ChainProfileRepository profiles,
                         ChainRpcNodeService rpcNodeService) {
        this.objectMapper = objectMapper;
        this.profiles = profiles;
        this.rpcNodeService = rpcNodeService;
        this.boundNetwork = Optional.empty();
    }

    private NearRpcClient(NearRpcClient client, String network) {
        this.objectMapper = client.objectMapper;
        this.profiles = client.profiles;
        this.rpcNodeService = client.rpcNodeService;
        this.boundNetwork = Optional.of(network);
    }
    /** An admitted transaction uses its exact original network even when new work is disabled. */
    public NearRpcClient forNetwork(String network) {
        if(boundNetwork.filter(network::equals).isPresent())return this;
        profiles.findByChainAndNetwork(CHAIN,network).orElseThrow(()->new IllegalStateException("missing original NEAR network definition"));
        return new NearRpcClient(this,network);
    }
    public JsonNode account(String accountId) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("request_type", "view_account");
        params.put("finality", "final");
        params.put("account_id", accountId);
        return call("query", params);
    }
    public boolean accountExists(String accountId) {
        try {
            account(accountId);
            return true;
        } catch (IllegalStateException e) {
            if (isMissingAccountError(e.getMessage())) {
                return false;
            }
            throw e;
        }
    }
    public JsonNode accessKey(String accountId, String publicKeyBase58) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("request_type", "view_access_key");
        params.put("finality", "optimistic");
        params.put("account_id", accountId);
        params.put("public_key", "ed25519:" + publicKeyBase58);
        return call("query", params);
    }
    public BigInteger accountBalanceYocto(String accountId) {
        return new BigInteger(account(accountId).path("amount").asText("0"));
    }
    public JsonNode viewFunction(String contractAccountId, String methodName, byte[] argsJson) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("request_type", "call_function");
        params.put("finality", "final");
        params.put("account_id", contractAccountId);
        params.put("method_name", methodName);
        params.put("args_base64", Base64.getEncoder().encodeToString(argsJson == null ? new byte[0] : argsJson));
        return call("query", params);
    }
    public JsonNode viewFunctionJson(String contractAccountId, String methodName, byte[] argsJson) {
        JsonNode result = viewFunction(contractAccountId, methodName, argsJson).path("result");
        if (!result.isArray() || result.isEmpty()) {
            return objectMapper.nullNode();
        }
        byte[] bytes = new byte[result.size()];
        for (int i = 0; i < result.size(); i++) {
            bytes[i] = (byte) (result.get(i).asInt() & 0xff);
        }
        try {
            return objectMapper.readTree(bytes);
        } catch (JacksonException e) {
            throw new IllegalStateException("NEAR view function returned invalid JSON: " + methodName, e);
        }
    }
    public JsonNode finalBlock() {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("finality", "final");
        return call("block", params);
    }
    public JsonNode status() { return call("status", objectMapper.createArrayNode()); }
    public JsonNode genesisConfig() { return call("EXPERIMENTAL_genesis_config", objectMapper.createArrayNode()); }
    public JsonNode finalTransaction(String hash,String sender) {
        ObjectNode params=objectMapper.createObjectNode().put("tx_hash",hash).put("sender_account_id",sender).put("wait_until","FINAL");
        return call("tx",params);
    }
    public JsonNode knownTransaction(String hash,String sender) {
        return call("tx",objectMapper.createObjectNode().put("tx_hash",hash).put("sender_account_id",sender).put("wait_until","NONE"));
    }
    public JsonNode receipt(String id) {
        return call("EXPERIMENTAL_receipt",objectMapper.createObjectNode().put("receipt_id",id));
    }
    public BigInteger gasPrice(String blockHash) {
        return new BigInteger(call("gas_price",objectMapper.createArrayNode().add(blockHash)).path("gas_price").asText());
    }
    public JsonNode block(long height) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("block_id", height);
        return call("block", params);
    }
    public JsonNode block(String hash) {
        return call("block",objectMapper.createObjectNode().put("block_id",hash));
    }
    public JsonNode sendTransaction(String signedTransactionBase64) {
        return call("send_tx",objectMapper.createObjectNode().put("signed_tx_base64",signedTransactionBase64).put("wait_until","EXECUTED_OPTIMISTIC"));
    }
    public static boolean isUnknownTransactionError(String message) {
        return message!=null && (message.contains("UNKNOWN_TRANSACTION") || message.contains("TransactionNotFound"));
    }
    public long latestFinalBlockHeight() {
        return finalBlock().path("header").path("height").asLong(0L);
    }
    public BigInteger gasPriceYocto() {
        return new BigInteger(finalBlock().path("header").path("gas_price").asText("0"));
    }
    public JsonNode chunk(String chunkHash) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("chunk_id", chunkHash);
        return call("chunk", params);
    }
    public JsonNode broadcastTxCommit(String signedTransactionBase64) {
        ArrayNode params = objectMapper.createArrayNode();
        params.add(signedTransactionBase64);
        return call("broadcast_tx_commit", params);
    }
    public JsonNode transactionStatus(String txHash, String senderAccountId) {
        ArrayNode params = objectMapper.createArrayNode();
        params.add(txHash);
        params.add(senderAccountId);
        return call("tx", params);
    }
    private JsonNode call(String method, JsonNode params) {
        String network = boundNetwork.orElseGet(() -> profiles.findAccountByChain(CHAIN)
                .orElseThrow(() -> new IllegalStateException("missing enabled chain_profile for " + CHAIN))
                .getNetwork());
        JsonNode result = rpcNodeService.jsonRpcResult(CHAIN, network, method, params);
        return result == null ? objectMapper.createObjectNode() : result;
    }
    static boolean isMissingAccountError(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        return message.contains("UNKNOWN_ACCOUNT")
                || message.contains("AccountDoesNotExist")
                || message.contains("does not exist while viewing");
    }
    static boolean isUnknownBlockError(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        return message.contains("UNKNOWN_BLOCK")
                || message.contains("DB Not Found Error: BLOCK HEIGHT")
                || message.contains("Cause: Unknown");
    }
}
