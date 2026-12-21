package com.surprising.wallet.service;

import com.surprising.wallet.common.chain.AccountChainProfile;
import com.surprising.wallet.common.chain.ChainRpcNode;
import com.surprising.wallet.common.rpc.ChainRpcRegistry;
import com.surprising.wallet.common.rpc.ChainRpcTransport;
import com.surprising.wallet.model.CustodyPrincipal;
import com.surprising.wallet.repository.ChainProfileRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static com.surprising.wallet.service.WalletConfigSupport.*;

/**
 * RPC 节点只读展示与连通性探测服务（节点配置统一来自 {@code chain-rpc.yaml}）。
 */
@Service
public class WalletRpcConfigService {
    private final ChainProfileRepository chainProfileRepository;
    private final ChainRpcRegistry chainRpcRegistry;
    private final ChainRpcTransport chainRpcTransport;
    private final String environment;
    private final WalletRpcClient rpcClient;
    private final Map<Long, WalletRpcClient.ProbeResult> lastProbeByNodeId = new ConcurrentHashMap<>();

    public WalletRpcConfigService(ChainProfileRepository chainProfileRepository,
                                  ChainRpcRegistry chainRpcRegistry,
                                  ChainRpcTransport chainRpcTransport,
                                  @Value("${sw.app.env.name:dev}") String environment,
                                  WalletRpcClient rpcClient) {
        this.chainProfileRepository = chainProfileRepository;
        this.chainRpcRegistry = chainRpcRegistry;
        this.chainRpcTransport = chainRpcTransport;
        this.environment = normalizeLower(environment);
        this.rpcClient = rpcClient;
    }

    @Transactional(readOnly = true)
    public List<RpcNodeView> listRpcNodes(CustodyPrincipal actor, long chainId) {
        requirePlatformAdmin(actor);
        return listForProfile(requireChain(chainId));
    }

    public RpcTestView testRpcNode(CustodyPrincipal actor, long chainId, long nodeId) {
        requirePlatformAdmin(actor);
        AccountChainProfile chain = requireChain(chainId);
        ChainRpcNode node = chainRpcRegistry.findById(nodeId, chain.getChain(), chain.getNetwork())
                .orElseThrow(() -> new IllegalArgumentException("RPC node not found for chain profile"));
        WalletRpcClient.ProbeResult result = rpcClient.probe(node);
        lastProbeByNodeId.put(nodeId, result);
        return new RpcTestView(result.success(), result.statusCode(), result.latencyMs(),
                result.error(), result.checkedAt());
    }

    List<RpcNodeView> listForProfile(AccountChainProfile profile) {
        return chainRpcRegistry.listByChain(profile.getChain(), profile.getNetwork()).stream()
                .map(this::rpcView)
                .toList();
    }

    void requireEnabledNodes(String chain, String network, boolean hasTokens) {
        for (String purpose : WalletRpcPolicy.requiredPurposes(chain, network, hasTokens)) {
            List<ChainRpcNode> nodes = chainRpcRegistry.enabledNodes(chain, network, purpose);
            if (nodes.isEmpty()) {
                throw new IllegalStateException("configure an enabled " + purpose
                        + " RPC node in chain-rpc.yaml for environment " + environment + " before enabling this chain");
            }
            nodes.forEach(this::validateRpc);
        }
    }

    private AccountChainProfile requireChain(long id) {
        return chainProfileRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("chain profile not found"));
    }

    private void validateRpc(ChainRpcNode value) {
        required(value.getNodeLabel(), "nodeLabel");
        required(value.getPurpose(), "purpose");
        required(value.getConnectionType(), "connectionType");
        required(value.getRpcUrl(), "rpcUrl");
        if (!"GRPC".equalsIgnoreCase(value.getConnectionType())) {
            try {
                URI uri = URI.create(value.getRpcUrl());
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if (!List.of("http", "https", "ws", "wss").contains(scheme)
                        || uri.getHost() == null || uri.getUserInfo() != null) {
                    throw new IllegalArgumentException("rpcUrl must be an absolute HTTP or WebSocket URL");
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("rpcUrl must be an absolute HTTP or WebSocket URL");
            }
        }
        if (WalletRpcPolicy.containsPlaceholder(value.getRpcUrl())
                || WalletRpcPolicy.containsPlaceholder(value.getApiKey())
                || WalletRpcPolicy.containsPlaceholder(value.getUsername())
                || WalletRpcPolicy.containsPlaceholder(value.getPassword())) {
            throw new IllegalArgumentException("RPC URL and credentials cannot contain placeholders");
        }
        if (Boolean.TRUE.equals(value.getEnabled()) && WalletRpcPolicy.requiresApiKey(value.getAuthType())
                && blank(value.getApiKey())) {
            throw new IllegalArgumentException("API key is required by the selected RPC authentication");
        }
        if (Boolean.TRUE.equals(value.getEnabled()) && WalletRpcPolicy.requiresUsernamePassword(value.getAuthType())
                && (blank(value.getUsername()) || blank(value.getPassword()))) {
            throw new IllegalArgumentException("username and password are required by the selected RPC authentication");
        }
    }

    private RpcNodeView rpcView(ChainRpcNode row) {
        WalletRpcClient.ProbeResult probe = row.getId() == null ? null : lastProbeByNodeId.get(row.getId());
        return new RpcNodeView(
                row.getId() == null ? 0L : row.getId(),
                row.getEnvironment(),
                row.getNodeLabel(),
                row.getPurpose(),
                row.getConnectionType(),
                ChainRpcTransport.maskUrl(row.getRpcUrl()),
                row.getAuthType(),
                row.getAuthHeaderName(),
                !blank(row.getApiKey()),
                !blank(row.getUsername()),
                !blank(row.getPassword()),
                intValue(row.getPriority()),
                intValue(row.getMinRequestIntervalMs()),
                Boolean.TRUE.equals(row.getEnabled()),
                chainRpcTransport.isInCooldown(row),
                row.getRemark(),
                probe == null ? null : probe.checkedAt(),
                probe == null ? null : probe.latencyMs(),
                probe == null ? null : probe.statusCode(),
                probe == null ? null : probe.error());
    }

    public record RpcNodeView(long id, String environment, String nodeLabel, String purpose,
                              String connectionType, String rpcUrl, String authType,
                              String authHeaderName, boolean apiKeyConfigured,
                              boolean usernameConfigured, boolean passwordConfigured,
                              int priority, int minRequestIntervalMs, boolean enabled,
                              boolean inCooldown, String remark, Instant lastCheckedAt,
                              Long lastLatencyMs, Integer lastHttpStatus, String lastError) {}

    public record RpcTestView(boolean success, Integer statusCode, long latencyMs,
                              String error, Instant checkedAt) {}
}
