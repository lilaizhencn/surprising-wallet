# `common` 模块 — 统一链 RPC 传输层与节点配置说明

`common` 模块承载钱包跨服务复用的模型、密码学/签名 DTO、PGMQ 队列适配以及**统一链 RPC 传输层**（`com.surprising.wallet.common.rpc`）。

业务层（`wallet-api` 与 `wallet-approval`）只需调用公共封装获取链上数据，无需关心底层协议（WebSocket / HTTP / REST / gRPC）、节点平台、鉴权头、限流或故障切换。

---

## 1. 公共 RPC 核心能力

| 组件 | 职责 |
|---|---|
| `ChainRpcProperties` | 绑定 `sw.chain-rpc` 配置（来源于 `chain-rpc.yaml`），管理超时、并发上限、失败冷却策略与节点列表 |
| `ChainRpcRegistry` | 启动时加载节点并按 `(chain, network, environment, purpose)` 过滤与按 `priority` 排序 |
| `JsonRpcWebSocketPool` | 持久化多路复用 WS 连接池，按 `(url, headers)` 复用长连接，支持并发 ID 映射、分片帧重组、20s Ping 保活与断线快速失败 |
| `ChainRpcTransport` | 统一传输门面：自动按 URL 走 WS 或 HTTP、按 `(provider, chain, network)` 隔离并发与节流、多平台故障切换与**连续失败冷却**（默认连续失败 3 次后冷却 30s，期间自动跳过该节点） |

---

## 2. 配置文件加载与覆盖方式

默认配置文件位于 `common/src/main/resources/chain-rpc.yaml`，`wallet-api` 与 `wallet-approval` 通过 `spring.config.import` 按以下优先级加载（后者覆盖前者，**修改后需重启服务生效**）：

1. `classpath:chain-rpc.yaml`（随 `common` JAR 打包的默认多平台配置）
2. `optional:file:./chain-rpc.yaml`（部署同级目录覆盖文件）
3. `optional:file:./config/chain-rpc.yaml`（部署 `config/` 目录覆盖文件）

### 主网默认优先级阶梯

| Priority | 层级 | 默认状态 | 说明 |
|---:|---|---|---|
| `5` | 免费 Key 平台（Alchemy / Helius） | 默认关闭 (`enabled: false`) | 在外部 `chain-rpc.yaml` 中填入 Key 并将 `enabled` 改为 `true` 后重启即生效 |
| `10` | PublicNode WebSocket (`wss://`) | 默认启用 | 免 Key 主力长连接通道 |
| `20` | dRPC WebSocket (`wss://`) | 默认启用 | 免 Key 跨平台 WS 容灾 |
| `30–35` | LlamaRPC / PublicNode HTTPS | 默认启用 | 免 Key 一级 HTTPS 备选 |
| `40–45` | 1RPC / MeowRPC HTTPS | 默认启用 | 免 Key 跨平台 HTTPS 备选 |
| `50` | 各链官方公共节点 / Cloudflare | 默认启用 | 最终保底节点 |

---

## 3. 已集成平台一览（官网、免费额度、支持链与用法）

### A. 免注册 / 免 API Key 公开免费平台（开箱即用）

| 平台 | 官网 | 免费额度 / 限制 | 支持协议 | 本项目覆盖链 | 使用方式 |
|---|---|---|---|---|---|
| **PublicNode** (Allnodes) | https://www.publicnode.com | 免 Key 免费，无固定月额度，按动态负载与单 IP 限流（无 SLA，历史 `eth_getLogs` 深度受限） | `WSS` / `HTTPS` / `gRPC` / `REST` | ETH, BNB, POLYGON, ARBITRUM, OPTIMISM, BASE, AVAX_C, LINEA, SCROLL, UNICHAIN, HYPEREVM, SOLANA, DOT, BTC, TRON (gRPC), SUI (gRPC), APTOS (REST) | 默认启用，无需配置；如需购买 Allnodes 付费 Token，可在外部 `chain-rpc.yaml` 中配 `auth-type: BEARER` 与 `api-key` |
| **dRPC** | https://drpc.org | 公开端点免 Key 按 IP 限流；注册免费账号可获得更高免费 CU 额度与负载均衡网关 (`lb.drpc.live`) | `WSS` / `HTTPS` | ETH, BNB, POLYGON, ARBITRUM, OPTIMISM, BASE, AVAX_C, LINEA, SCROLL, SOLANA, XRP（官方支持 130+ 链） | 默认启用 `wss://*.drpc.org` 作为跨平台 WS 容灾 |
| **LlamaRPC** (DefiLlama) | https://llamarpc.com | 免 Key 免费公开聚合，按 IP 限流 | `HTTPS` / `WSS` (部分链) | ETH, BNB, POLYGON, ARBITRUM, OPTIMISM, BASE | 默认启用作为 EVM 主网 HTTPS 备选 |
| **1RPC** (Automata) | https://www.1rpc.io | 免 Key 免费公开中继，隐私保护，按 IP 限流（免费公共层以 HTTPS 为主） | `HTTPS` | ETH, BNB, POLYGON, ARBITRUM, OPTIMISM, BASE, AVAX_C, LINEA, SCROLL（官方支持 40+ EVM） | 默认启用 `https://public.1rpc.io/*` 作为 HTTPS 备选 |
| **MeowRPC** | https://meowrpc.com | 免 Key 免费公开端点，按 IP 限流 | `HTTPS` | ETH, ARBITRUM, OPTIMISM | 默认启用作为低延迟 HTTPS 备选 |
| **Cloudflare Web3** | https://developers.cloudflare.com/web3 | 免 Key 免费只读网关，高可用低延迟 | `HTTPS` | ETH (Mainnet) | 默认启用作为 ETH 主网兜底节点 |
| **各链官方公共节点** | 见各链官网 | 免 Key 免费，限流较严（如 Solana 官方约 100 req/10s/IP） | `HTTPS` / `gRPC` / `REST` / `WSS` | BNB, ARBITRUM, OPTIMISM, BASE, AVAX_C, LINEA, SCROLL, UNICHAIN, HYPEREVM, SOLANA, SUI, APTOS, XRP, NEAR, HYPERCORE, DOT | 默认作为 `priority: 50` 最终兜底（或非 PublicNode 链的主节点） |
| **LitecoinSpace** | https://litecoinspace.org | 免 Key 免费公开 Esplora API，按 IP 限流 | `ESPLORA_HTTP` | LTC (Testnet) | 默认启用 |
| **Tatum Public Gateway** | https://tatum.io | 公开网关低频免费；注册免费账号可获免费 API Key 额度 | `HTTPS` | DOGE, BCH, XRP (Testnet) | 默认启用 |

---

### B. 注册即享高免费额度的平台（按需在外部 `chain-rpc.yaml` 中填 Key 启用）

| 平台 | 官网 | 免费额度 | 支持协议 | 本项目覆盖链 | 启用方式（在部署目录 `chain-rpc.yaml` 中修改） |
|---|---|---|---|---|---|
| **Alchemy** | https://www.alchemy.com | 约 **30M Compute Units / 月**（免费层支持 WS 与大多数 EVM/L2） | `WSS` / `HTTPS` | ETH, POLYGON, ARBITRUM, OPTIMISM, BASE（及 Sepolia 等测试网） | 将对应节点 `url` 中的 `YOUR_ALCHEMY_KEY` 替换为真实 Key，并设 `enabled: true` |
| **Helius** | https://www.helius.dev | 约 **1M Credits / 月**（Solana 专用，WS 与交易落地极稳） | `WSS` / `HTTPS` | SOLANA (Mainnet / Devnet) | 将对应节点 `url` 中的 `YOUR_HELIUS_KEY` 替换为真实 Key，并设 `enabled: true` |
| **TronGrid** | https://www.trongrid.io | 免费账号提供每日免费请求额度（免 Key 也可低频访问，填 Key 提升配额） | `gRPC` / `HTTPS` | TRON (Mainnet / Nile) | 在对应节点填入 `api-key: "<你的Key>"` |
| **TON Center** | https://toncenter.com | 免 Key 限 1 RPS；注册免费 Key 后可提升至更高 RPS | `HTTP_JSON` | TON (Testnet / Mainnet) | 在对应节点填入 `api-key: "<你的Key>"` |
| **TON API** (TonConsole) | https://tonconsole.com | 免费套餐提供基础索引请求额度 | `HTTP_JSON` | TON (Indexer) | 在对应节点填入 `api-key: "<你的Key>"` |

> 其他主流免费起步平台（如 **Infura** `https://www.infura.io`、**QuickNode** `https://www.quicknode.com`、**Ankr** `https://www.ankr.com/rpc`、**Chainstack** `https://chainstack.com`）也可按相同格式直接追加到部署目录的 `chain-rpc.yaml` 中，无需修改任何 Java 代码。

---

## 4. 新增或自定义节点示例

在部署目录创建 `./chain-rpc.yaml` 或 `./config/chain-rpc.yaml`（外部配置文件不要提交到 Git 仓库）：

```yaml
sw:
  chain-rpc:
    default-timeout: 15s
    max-concurrent-requests: 4
    cooldown-after-failures: 3
    cooldown-duration: 30s
    nodes:
      - chain: ETH
        network: mainnet
        environment: prod
        provider: quicknode
        label: quicknode-eth-mainnet-ws
        url: wss://your-endpoint.quiknode.pro/your-token/
        priority: 5
        min-request-interval-ms: 50
        enabled: true
```

- 包含真实 API Key / Token 的外部 `chain-rpc.yaml` 仅放在部署主机本地（建议 `chmod 600`），切勿提交到 Git 仓库。
- 运行时可在 Console 链详情页以**只读方式**查看已加载的脱敏节点列表、冷却状态，并点击 `Test` 实时验证连通性。
