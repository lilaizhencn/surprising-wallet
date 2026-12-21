package com.surprising.wallet.common.rpc;

import com.surprising.wallet.common.chain.ChainRpcNode;
import lombok.Data;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 专用链 RPC 配置文件模型（绑定 {@code sw.chain-rpc}，来源于 {@code chain-rpc.yaml}）。
 */
@Data
public class ChainRpcProperties {
    /** 单次 HTTP/WS RPC 默认请求超时。 */
    private Duration defaultTimeout = Duration.ofSeconds(15);
    /** 单个 (provider, chain, network) 维度默认最大并发请求数。 */
    private int maxConcurrentRequests = 4;
    /** 连续失败达到该次数后，节点进入短暂冷却期，优先路由到备用平台。 */
    private int cooldownAfterFailures = 3;
    /** 节点冷却时长。 */
    private Duration cooldownDuration = Duration.ofSeconds(30);
    /** 所有链的 RPC 节点配置列表。 */
    private List<NodeConfig> nodes = new ArrayList<>();

    @Data
    public static class NodeConfig {
        private String chain;
        private String network;
        /** 环境名（dev / test2 / prod，或 "*" 匹配所有环境）。 */
        private String environment = "*";
        /** 平台标识（如 publicnode / trongrid / official / infura），缺省自动从 URL 推导。 */
        private String provider;
        /** 节点展示名，缺省自动生成。 */
        private String label;
        /** 用途（rpc / solidity / event / jsonrpc / indexer / faucet / all）。 */
        private String purpose = "rpc";
        /** 连接协议（WS_JSON_RPC / HTTP_JSON_RPC / HTTP_REST / HTTP_JSON / GRPC / ESPLORA_HTTP），缺省自动推导。 */
        private String connectionType;
        /** 节点地址（支持 ws/wss/http/https 或 gRPC host:port）。 */
        private String url;
        /** 认证类型：NONE / BEARER / API_KEY_HEADER / API_KEY_OPTIONAL / BASIC。 */
        private String authType = "NONE";
        private String authHeaderName;
        private String apiKey;
        private String username;
        private String password;
        /** 优先级，越小越优先。 */
        private int priority = 100;
        /** 最小请求间隔（毫秒），0 表示不节流。 */
        private int minRequestIntervalMs = 0;
        private boolean enabled = true;
        private String remark;

        public ChainRpcNode toChainRpcNode(long syntheticId) {
            String normalizedChain = upper(chain);
            String normalizedNetwork = lower(network);
            String normalizedEnv = lower(environment, "*");
            String normalizedPurpose = lower(purpose, "rpc");
            String trimmedUrl = trim(url);
            String resolvedType = resolveConnectionType(connectionType, trimmedUrl);
            String resolvedLabel = trim(label);
            if (resolvedLabel.isBlank()) {
                String p = trim(provider).isBlank() ? "rpc" : trim(provider).toLowerCase(Locale.ROOT);
                resolvedLabel = p + "-" + normalizedChain.toLowerCase(Locale.ROOT) + "-" + normalizedNetwork + "-" + syntheticId;
            }
            return ChainRpcNode.builder()
                    .id(syntheticId)
                    .chain(normalizedChain)
                    .network(normalizedNetwork)
                    .environment(normalizedEnv)
                    .nodeLabel(resolvedLabel)
                    .purpose(normalizedPurpose)
                    .connectionType(resolvedType)
                    .rpcUrl(trimmedUrl)
                    .authType(upper(authType, "NONE"))
                    .authHeaderName(emptyToNull(authHeaderName))
                    .apiKey(emptyToNull(apiKey))
                    .username(emptyToNull(username))
                    .password(emptyToNull(password))
                    .priority(priority)
                    .minRequestIntervalMs(Math.max(0, minRequestIntervalMs))
                    .enabled(enabled)
                    .remark(emptyToNull(remark))
                    .build();
        }

        private static String resolveConnectionType(String configured, String url) {
            String upper = upper(configured);
            if (!upper.isBlank()) {
                return upper;
            }
            String lowerUrl = url.toLowerCase(Locale.ROOT);
            if (lowerUrl.startsWith("ws://") || lowerUrl.startsWith("wss://")) {
                return "WS_JSON_RPC";
            }
            if (lowerUrl.startsWith("http://") || lowerUrl.startsWith("https://")) {
                return "HTTP_JSON_RPC";
            }
            if (!lowerUrl.isBlank() && !lowerUrl.contains("://") && lowerUrl.contains(":")) {
                return "GRPC";
            }
            return "HTTP_JSON_RPC";
        }

        private static String trim(String v) {
            return v == null ? "" : v.trim();
        }

        private static String emptyToNull(String v) {
            String t = trim(v);
            return t.isEmpty() ? null : t;
        }

        private static String upper(String v) {
            return trim(v).toUpperCase(Locale.ROOT);
        }

        private static String upper(String v, String fallback) {
            String u = upper(v);
            return u.isEmpty() ? fallback : u;
        }

        private static String lower(String v) {
            return trim(v).toLowerCase(Locale.ROOT);
        }

        private static String lower(String v, String fallback) {
            String l = lower(v);
            return l.isEmpty() ? fallback : l;
        }
    }
}
