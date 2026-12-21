package com.surprising.wallet.chain.hypercore;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.surprising.wallet.service.ChainRpcNodeService;
import com.surprising.wallet.repository.ChainProfileRepository;
import org.springframework.stereotype.Component;

import java.net.http.HttpResponse;

/**
 * HyperCore 链 API 客户端；底层 HTTP 与多平台故障转移由 {@link ChainRpcNodeService} 承担。
 */
@Component
public class HyperCoreApiClient {
    static final String CHAIN = "HYPERCORE";

    private final ObjectMapper objectMapper;
    private final ChainProfileRepository profiles;
    private final ChainRpcNodeService rpcNodeService;

    public HyperCoreApiClient(ObjectMapper objectMapper, ChainProfileRepository profiles,
                              ChainRpcNodeService rpcNodeService) {
        this.objectMapper = objectMapper;
        this.profiles = profiles;
        this.rpcNodeService = rpcNodeService;
    }

    public JsonNode postInfo(ObjectNode body) {
        return post("info", "/info", body);
    }

    public JsonNode postExchange(ObjectNode body) {
        return post("exchange", "/exchange", body);
    }

    private JsonNode post(String purpose, String path, ObjectNode body) {
        try {
            String requestBody = objectMapper.writeValueAsString(body);
            String network = profiles.findAccountByChain(CHAIN)
                    .orElseThrow(() -> new IllegalStateException("missing enabled chain_profile for " + CHAIN))
                    .getNetwork();
            return rpcNodeService.withFailover(CHAIN, network, purpose, node -> {
                String base = node.getRpcUrl() == null ? "" : node.getRpcUrl().trim().replaceAll("/+$", "");
                String suffix = base.endsWith(path) ? "" : path;
                HttpResponse<String> response = rpcNodeService.transport().sendRest(node, "POST", suffix, requestBody);
                if (response.statusCode() / 100 != 2) {
                    throw new IllegalStateException("HyperCore HTTP " + response.statusCode()
                            + ": " + ChainRpcNodeService.abbreviate(response.body()));
                }
                return objectMapper.readTree(response.body());
            });
        } catch (JacksonException e) {
            throw new IllegalStateException("HyperCore request serialization failed", e);
        }
    }
}
