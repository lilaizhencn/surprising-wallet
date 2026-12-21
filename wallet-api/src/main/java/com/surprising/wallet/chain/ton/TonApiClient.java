package com.surprising.wallet.chain.ton;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.surprising.wallet.service.ChainRpcNodeService;
import com.surprising.wallet.repository.ChainProfileRepository;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

/**
 * TON API 索引器客户端；底层 HTTP 与多平台故障转移由 {@link ChainRpcNodeService} 承担。
 */
@Component
public class TonApiClient {
    private static final String CHAIN = "TON";

    private final ObjectMapper objectMapper;
    private final ChainProfileRepository profiles;
    private final ChainRpcNodeService rpcNodeService;

    public TonApiClient(ObjectMapper objectMapper, ChainProfileRepository profiles,
                        ChainRpcNodeService rpcNodeService) {
        this.objectMapper = objectMapper;
        this.profiles = profiles;
        this.rpcNodeService = rpcNodeService;
    }

    public String resolveJettonWallet(String ownerAddress, String jettonMaster) {
        JsonNode result = get("/v2/accounts/" + encode(ownerAddress)
                + "/jettons/" + encode(jettonMaster));
        String address = result.path("wallet_address").path("address").asText();
        if (address.isBlank()) {
            throw new IllegalStateException("TON API did not return a jetton wallet address");
        }
        return address;
    }

    private JsonNode get(String path) {
        String network = profiles.findAccountByChain(CHAIN)
                .orElseThrow(() -> new IllegalStateException("missing enabled chain_profile for " + CHAIN))
                .getNetwork();
        return rpcNodeService.withFailover(CHAIN, network, "indexer", node -> {
            HttpResponse<String> response = rpcNodeService.transport().sendRest(node, "GET", path, null);
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("TON API HTTP " + response.statusCode() + ": " + response.body());
            }
            return objectMapper.readTree(response.body());
        });
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
