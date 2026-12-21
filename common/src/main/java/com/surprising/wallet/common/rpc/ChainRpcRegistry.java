package com.surprising.wallet.common.rpc;

import com.surprising.wallet.common.chain.ChainRpcNode;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * 基于配置文件的链 RPC 节点注册表（无数据库依赖）。
 */
public class ChainRpcRegistry {
    private static final Comparator<ChainRpcNode> PRIORITY_ORDER = Comparator
            .comparingInt((ChainRpcNode n) -> n.getPriority() == null ? 100 : n.getPriority())
            .thenComparing(n -> n.getPurpose() == null ? "" : n.getPurpose())
            .thenComparingLong(n -> n.getId() == null ? Long.MAX_VALUE : n.getId());

    private final List<ChainRpcNode> nodes;
    private final String environment;

    public ChainRpcRegistry(ChainRpcProperties properties, String environment) {
        this.environment = normalizeLower(environment);
        CopyOnWriteArrayList<ChainRpcNode> loaded = new CopyOnWriteArrayList<>();
        if (properties != null && properties.getNodes() != null) {
            long seq = 1L;
            for (ChainRpcProperties.NodeConfig cfg : properties.getNodes()) {
                if (cfg == null || cfg.getUrl() == null || cfg.getUrl().isBlank()) {
                    continue;
                }
                loaded.add(cfg.toChainRpcNode(seq++));
            }
        }
        this.nodes = loaded;
    }

    public static ChainRpcRegistry ofNodes(String environment, List<ChainRpcNode> nodes) {
        ChainRpcRegistry registry = new ChainRpcRegistry(null, environment);
        if (nodes != null) {
            long seq = 1L;
            for (ChainRpcNode node : nodes) {
                if (node == null) {
                    continue;
                }
                if (node.getId() == null) {
                    node.setId(seq);
                }
                seq++;
                registry.nodes.add(node);
            }
        }
        return registry;
    }

    public String environment() {
        return environment;
    }

    /** 仅用于测试场景替换内存节点列表。 */
    public void replaceAll(List<ChainRpcNode> replacement) {
        nodes.clear();
        if (replacement != null) {
            long seq = 1L;
            for (ChainRpcNode node : replacement) {
                if (node == null) continue;
                if (node.getId() == null) node.setId(seq);
                seq++;
                nodes.add(node);
            }
        }
    }

    /** 返回当前环境、指定链/网络/用途的已启用节点，按优先级升序。 */
    public List<ChainRpcNode> enabledNodes(String chain, String network, String purpose) {
        String targetPurpose = normalizeLower(purpose);
        if (targetPurpose.isEmpty()) {
            targetPurpose = "rpc";
        }
        String finalPurpose = targetPurpose;
        return nodes.stream()
                .filter(n -> Boolean.TRUE.equals(n.getEnabled()))
                .filter(n -> n.getRpcUrl() != null && !n.getRpcUrl().isBlank())
                .filter(n -> sameChainNetwork(n, chain, network))
                .filter(n -> matchesEnvironment(n, environment))
                .filter(n -> matchesPurpose(n, finalPurpose))
                .sorted(PRIORITY_ORDER)
                .toList();
    }

    /** 返回指定链/网络在所有环境（或当前环境）的节点列表，用于只读展示。 */
    public List<ChainRpcNode> listByChain(String chain, String network) {
        return nodes.stream()
                .filter(n -> sameChainNetwork(n, chain, network))
                .sorted(Comparator
                        .comparing((ChainRpcNode n) -> normalizeLower(n.getEnvironment()))
                        .thenComparing(n -> normalizeLower(n.getPurpose()))
                        .thenComparing(PRIORITY_ORDER))
                .toList();
    }

    public List<ChainRpcNode> listAll() {
        return List.copyOf(nodes);
    }

    public Optional<ChainRpcNode> findById(long id, String chain, String network) {
        return nodes.stream()
                .filter(n -> n.getId() != null && n.getId() == id)
                .filter(n -> sameChainNetwork(n, chain, network))
                .findFirst();
    }

    /** 查找用于 Token 合约校验的 JSON-RPC 节点（WS 或 HTTP 均可，优先 rpc/scan）。 */
    public Optional<ChainRpcNode> findTokenValidationNode(String chain, String network) {
        return nodes.stream()
                .filter(n -> Boolean.TRUE.equals(n.getEnabled()))
                .filter(n -> sameChainNetwork(n, chain, network))
                .filter(n -> matchesEnvironment(n, environment))
                .filter(n -> n.getConnectionType() != null
                        && n.getConnectionType().toUpperCase(Locale.ROOT).contains("JSON_RPC"))
                .min(Comparator
                        .comparingInt((ChainRpcNode n) -> {
                            String p = normalizeLower(n.getPurpose());
                            if ("rpc".equals(p)) return 0;
                            if ("scan".equals(p)) return 1;
                            return 2;
                        })
                        .thenComparing(PRIORITY_ORDER));
    }

    public Map<String, Integer> countByNetwork() {
        return nodes.stream()
                .collect(Collectors.groupingBy(
                        n -> normalizeUpper(n.getChain()) + ":" + normalizeLower(n.getNetwork()),
                        Collectors.collectingAndThen(Collectors.counting(), Long::intValue)));
    }

    public boolean matchesEnvironment(ChainRpcNode node, String targetEnv) {
        String nodeEnv = normalizeLower(node.getEnvironment());
        return "*".equals(nodeEnv) || nodeEnv.equals(normalizeLower(targetEnv));
    }

    private static boolean sameChainNetwork(ChainRpcNode node, String chain, String network) {
        return normalizeUpper(node.getChain()).equals(normalizeUpper(chain))
                && normalizeLower(node.getNetwork()).equals(normalizeLower(network));
    }

    private static boolean matchesPurpose(ChainRpcNode node, String targetPurpose) {
        String p = normalizeLower(node.getPurpose());
        return p.equals(targetPurpose) || "all".equals(p);
    }

    private static String normalizeLower(String v) {
        return v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeUpper(String v) {
        return v == null ? "" : v.trim().toUpperCase(Locale.ROOT);
    }
}
