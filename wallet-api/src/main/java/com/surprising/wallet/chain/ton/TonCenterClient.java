package com.surprising.wallet.chain.ton;

import com.surprising.wallet.sdk.signing.ton.MpcTonTransactionCodec;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.surprising.wallet.service.ChainRpcNodeService;
import com.surprising.wallet.repository.ChainProfileRepository;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import java.util.HexFormat;
import java.util.Optional;
import java.math.BigInteger;
import org.ton.ton4j.address.Address;
import org.ton.ton4j.cell.Cell;
import org.ton.ton4j.cell.CellBuilder;
import org.ton.ton4j.cell.CellSlice;

/**
 * TON Center REST API 客户端，通过 HTTP 与 TON Center 节点交互。
 *
 * <p>封装了 TON Center 的常用 API（getMasterchainInfo、getWalletInformation、
 * getAddressBalance、getTransactions、sendBocReturnHash、runGetMethod 等），
 * 支持：
 * <ul>
 *   <li>节点故障转移（{@link ChainRpcNodeService#withFailover}）</li>
 *   <li>自动重试（最多 3 次，含 429 限流退避）</li>
 *   <li>无 API Key 时的速率限制（每请求间隔至少 1050ms）</li>
 *   <li>哈希对比（支持 Hex 和 Base64 编码）</li>
 * </ul>
 *
 * <p>所有 API 返回 JSON-RPC 风格的结果（{@code {"ok": true, "result": ...}}），
 * 该类自动提取 result 字段。
 *
 * @see TonApiClient
 */
@Component
public class TonCenterClient {

    /** TON 链标识 */
    private static final String CHAIN = "TON";

    private final ObjectMapper objectMapper;
    private final ChainProfileRepository profiles;
    private final ChainRpcNodeService rpcNodeService;

    public TonCenterClient(ObjectMapper objectMapper, ChainProfileRepository profiles,
                           ChainRpcNodeService rpcNodeService) {
        this.objectMapper = objectMapper;
        this.profiles = profiles;
        this.rpcNodeService = rpcNodeService;
    }
    /**
     * 获取主链最新信息（含 seqno）。
     *
     * @return masterchainInfo 结果 JSON
     */
    public JsonNode masterchainInfo() {
        return get("/getMasterchainInfo");
    }
    public JsonNode addressInformation(String address) {
        return get("/getAddressInformation?address=" + encode(address));
    }
    public JsonNode walletInformation(String address) {
        return get("/getWalletInformation?address=" + encode(address));
    }
    public long balance(String address) {
        return get("/getAddressBalance?address=" + encode(address)).asLong();
    }
    /**
     * 获取钱包当前 seqno（用于交易序列号）。
     *
     * @param address TON 地址
     * @return seqno（0 表示未部署）
     */
    public long seqno(String address) {
        JsonNode wallet = get("/getWalletInformation?address=" + encode(address));
        return wallet.path("seqno").asLong(0);
    }
    public JsonNode transactions(String address, int limit) {
        return get("/getTransactions?address=" + encode(address) + "&limit=" + limit + "&archival=true");
    }
    /**
     * 广播 BOC（Bag of Cells）消息到 TON 网络。
     *
     * @param boc BOC 字节数组
     * @return 消息哈希
     */
    public String sendBoc(byte[] boc) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("boc", java.util.Base64.getEncoder().encodeToString(boc));
        JsonNode result = post("/sendBocReturnHash", body);
        return result.path("hash").asText();
    }
    /**
     * 在地址的交易历史中查找匹配的外部消息。
     *
     * <p>通过比对消息哈希确认外部消息是否已被链上处理。
     *
     * @param address      发送方地址
     * @param messageHash  外部消息哈希
     * @param limit        扫描交易条数上限
     * @return 匹配的交易 JSON，未找到返回 empty
     */
    public Optional<JsonNode> findExternalMessageTransaction(String address, String messageHash, int limit) {
        JsonNode transactions = transactions(address, limit);
        if (!transactions.isArray()) {
            return Optional.empty();
        }
        for (JsonNode transaction : transactions) {
            JsonNode incoming = transaction.path("in_msg");
            if (incoming.path("source").asText().isBlank()
                    && sameHash(messageHash, incoming.path("hash").asText())) {
                return Optional.of(transaction);
            }
        }
        return Optional.empty();
    }
    public Optional<JsonNode> findIncomingMessageTransaction(String address, String messageHash, int limit) {
        JsonNode history = transactions(address, limit);
        if (!history.isArray()) throw new IllegalStateException("TON transaction history is not an array");
        for (var tx : history) if (sameHash(messageHash, tx.path("in_msg").path("hash").asText())) return Optional.of(tx);
        return Optional.empty();
    }

    /** Resolve with the configured master's getter; never assume a particular Jetton wallet code layout. */
    public String jettonWallet(String owner, String master) {
        var argument = CellBuilder.beginCell().storeAddress(Address.of(MpcTonTransactionCodec.canonicalAddress(owner))).endCell();
        var stack = objectMapper.createArrayNode();
        stack.add(objectMapper.createArrayNode().add("tvm.Slice").add(Base64.getEncoder().encodeToString(argument.toBoc(false))));
        var result = runGetMethod(MpcTonTransactionCodec.canonicalAddress(master), "get_wallet_address", stack);
        requireGetter(result, 1);
        return MpcTonTransactionCodec.canonicalAddress(CellSlice.beginParse(stackCell(result.path("stack").path(0))).loadAddress().toRaw());
    }

    public record JettonData(BigInteger balance, String owner, String master, String codeHashHex) { }
    public JettonData jettonData(String wallet) {
        var result = runGetMethod(MpcTonTransactionCodec.canonicalAddress(wallet), "get_wallet_data", objectMapper.createArrayNode());
        requireGetter(result, 4);
        var stack = result.path("stack");var number = stack.path(0);
        if (!"num".equals(number.path(0).asText()) || !number.path(1).asText().matches("0x[0-9a-fA-F]+")) {
            throw new IllegalStateException("TON Jetton balance getter is invalid");
        }
        return new JettonData(new BigInteger(number.path(1).asText().substring(2),16),
                MpcTonTransactionCodec.canonicalAddress(CellSlice.beginParse(stackCell(stack.path(1))).loadAddress().toRaw()),
                MpcTonTransactionCodec.canonicalAddress(CellSlice.beginParse(stackCell(stack.path(2))).loadAddress().toRaw()),
                HexFormat.of().formatHex(stackCell(stack.path(3)).hash()));
    }
    private static void requireGetter(JsonNode result, int count) {
        if (!result.path("exit_code").isIntegralNumber() || result.path("exit_code").asInt() != 0
                || !result.path("stack").isArray() || result.path("stack").size() != count) {
            throw new IllegalStateException("TON getter did not return the expected successful stack");
        }
    }
    private static Cell stackCell(JsonNode item) {
        if (!("cell".equals(item.path(0).asText()) || "slice".equals(item.path(0).asText()))
                || !item.path(1).path("bytes").isTextual()) throw new IllegalStateException("TON getter cell is invalid");
        return Cell.fromBocBase64(item.path(1).path("bytes").asText());
    }
    public JsonNode runGetMethod(String address, String method, JsonNode stack) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("address", address);
        body.put("method", method);
        body.set("stack", stack);
        return post("/runGetMethod", body);
    }
    private JsonNode get(String path) {
        return request("GET", path, null);
    }
    private JsonNode post(String path, JsonNode body) {
        try {
            return request("POST", path, objectMapper.writeValueAsString(body));
        } catch (JacksonException e) {
            throw new IllegalStateException("TON request serialization failed", e);
        }
    }
    private JsonNode request(String method, String path, String body) {
        String network = profiles.findAccountByChain(CHAIN)
                .orElseThrow(() -> new IllegalStateException("missing enabled chain_profile for " + CHAIN))
                .getNetwork();
        return rpcNodeService.withFailover(CHAIN, network, node -> {
            HttpResponse<String> response = rpcNodeService.transport().sendRest(node, method, path, body);
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("TON Center HTTP " + response.statusCode()
                        + ": " + ChainRpcNodeService.abbreviate(response.body()));
            }
            JsonNode root = objectMapper.readTree(response.body());
            if (!root.path("ok").asBoolean(false)) {
                throw new IllegalStateException("TON Center error: " + ChainRpcNodeService.abbreviate(root.toString()));
            }
            return root.path("result");
        });
    }
    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
    /**
     * 比较两个哈希是否相同（支持 Hex 和 Base64 编码的交叉比对）。
     *
     * @param first  第一个哈希字符串（Hex 或 Base64）
     * @param second 第二个哈希字符串（Hex 或 Base64）
     * @return true 表示字节级相等
     */
    public static boolean sameHash(String first, String second) {
        byte[] firstBytes = decodeHash(first);
        byte[] secondBytes = decodeHash(second);
        return firstBytes != null && secondBytes != null && firstBytes.length == 32 && secondBytes.length == 32
                && Arrays.equals(firstBytes, secondBytes);
    }
    private static byte[] decodeHash(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim();
        try {
            if (normalized.matches("(?i)[0-9a-f]{64}")) {
                return HexFormat.of().parseHex(normalized);
            }
            try {
                return Base64.getDecoder().decode(normalized);
            } catch (IllegalArgumentException ignored) {
                return Base64.getUrlDecoder().decode(normalized);
            }
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
