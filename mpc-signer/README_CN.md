# MPC 签名服务（`mpc-signer`）

[English](README.md) | **简体中文**

`mpc-signer` 是 `surprising-wallet` 的独立 2-of-3 门限签名服务（C++ 原生进程）。

简单来说：**整个钱包系统里从来不存在一把完整的私钥**。每个地址的签名权限被拆成 3 份加密分片，分别存放在 3 台互相隔离的 `mpc-signer` 节点上：
- **生成地址（DKG）**：3 台节点协作生成一套新的 2-of-3 分片，并计算出联合公钥与链上地址；
- **发起签名（Sign）**：任意 2 台节点协作即可产出标准链上签名（单台节点被攻破也无法盗币，单台宕机也不影响正常出款）；
- **份额轮换（Refresh）**：3 台节点可定期刷新各自手里的分片，**链上地址和公钥完全不变**，但旧分片自动作废。

业务服务 `wallet-api` 和审核服务 `wallet-approval` 全程不接触私钥或密钥分片，只通过双向 TLS（mTLS）向 3 台签名节点发起请求。

> 生产级部署、密钥备份、冷恢复与异常交易处理流程，详见 [运维与恢复说明（OPERATIONS.md）](OPERATIONS.md)。

---

## 目录结构

```text
mpc-signer/
├── CMakeLists.txt       # C++17 原生构建配置
├── Dockerfile           # 多阶段 Docker 构建文件（内置固定版本 cb-mpc 与 OpenSSL 4.0.3）
├── README.md            # 英文说明文档
├── README_CN.md         # 本中文说明文档
├── OPERATIONS.md        # 生产运维、KMS 密钥托管、备份与冷恢复手册
├── include/             # 头文件（密码引擎、加密存储、KMS、授权校验、Monero）
├── src/                 # 核心源码与 mTLS HTTPS 服务入口
├── config/              # 节点配置模板（node.example.json）
├── systemd/             # Linux systemd 服务模板
├── scripts/             # 构建、测试、联调与发布打包脚本
└── tests/               # C++ 单元测试与 Python 三节点联调测试
```

---

## 核心设计（通俗版）

1. **密码学引擎（`wallet_mpc_engine`）**
   - 基于固定版本的 [cb-mpc v0.3.0](https://github.com/coinbase/cb-mpc/releases/tag/v0.3.0)（commit `08420400664f55b9f66ff98166db7fd9a4ebf015`）和配套补丁版 OpenSSL 4.0.3。
   - 支持 **ECDSA（secp256k1）**、**Ed25519** 和 **BIP340**；门罗币（`XMR`）使用 Monero 官方原生 2-of-3 多签协议。
   - 每个节点同一时间只执行一个协议会话，严格遵循上游线程安全边界。
2. **本地加密存储（`EncryptedStore`）**
   - 每个节点把自己的密钥分片和会话记录用 **AES-256-GCM** 加密后落盘，权限严格限制为 `0700`（目录）/ `0600`（文件），拒绝软链接，并通过文件锁防止两个节点误用同一目录。
   - 解密本地分片所需的存储密钥**不以明文落盘**，而是由 GCP KMS 加密保存，节点启动时通过本机云身份解包进锁定内存（`mlock`），退出时自动清零。详见 [GCP KMS 配置指南](../resources/infra/gcp/README.md)。
3. **mTLS 通信与防呆保护（`wallet-mpc-signer`）**
   - 节点之间、以及 `wallet-api` 与节点之间全部强制 **TLS 1.3 + 证书指纹绑定（SPKI Pinning）**，并按客户端证书严格限制允许操作的租户与接口。
   - 受理请求后立即持久化状态；如果进程在签名中途重启或异常中断，会明确返回 `INTERRUPTED` 或 `INDETERMINATE`，绝不会糊涂地当成“没签过”直接重试或解冻资金。

### 节点提供的 HTTP 接口

| 接口 | 作用 |
|---|---|
| `POST /v1/sessions` | 发起建钥（`generate`）、2-of-3 签名（`sign`）或三方份额刷新（`refresh`）。 |
| `POST /v1/results` | 查询已持久化的加密结果或中断/未知状态。 |
| `POST /v1/refresh-prepared` | 三方份额刷新时的节点间准备栅栏，保证版本原子切换。 |
| `POST /v1/key-quarantines` | 单向隔离某把热钱包密钥（隔离后拒绝继续签名）。 |
| `POST /v1/messages` | 三个签名节点之间的内部协议通信通道。 |

### 支持的链与签名算法

| 链类型 | 覆盖网络 | 签名方案 |
|---|---|---|
| **EVM 与 EVM L2** | Ethereum、BNB Smart Chain、Polygon PoS、Arbitrum One、OP Mainnet、Base、Avalanche C-Chain、HyperEVM、Linea、Scroll、Unichain、X Layer、Robinhood Chain | `cb-mpc` ECDSA（含 EIP-7702 批量交易） |
| **UTXO 类** | Bitcoin、Litecoin、Dogecoin、Bitcoin Cash | `cb-mpc` ECDSA（联合单公钥 P2WPKH / P2PKH / FORKID） |
| **Hyperliquid** | HyperCore | `cb-mpc` ECDSA（EIP-712 用户操作签名） |
| **TRON** | TRON（TRX / TRC-20） | `cb-mpc` ECDSA |
| **XRP Ledger** | XRP Ledger（Payment / TrustSet） | `cb-mpc` ECDSA |
| **Ed25519 链** | Solana、TON、Aptos、Sui、Cardano、Polkadot（中继链与 Asset Hub）、NEAR | `cb-mpc` Ed25519 |
| **Monero** | Monero（`XMR`） | Monero 原生 2-of-3 多签协议 |

---

## 一、如何构建

### 方式 A：Docker 镜像构建（推荐，最省心）

仓库自带多阶段 [Dockerfile](Dockerfile)，会自动拉取并校验固定版本的 `cb-mpc` 和补丁版 OpenSSL 4.0.3，编译完成后只把可执行文件打包进精简的 `debian:bookworm-slim` 运行镜像：

```bash
docker build -t surprising-wallet-mpc:latest mpc-signer
```

如果机器 CPU 核心较多，可以调大并行编译数加快速度：

```bash
docker build --build-arg BUILD_JOBS=8 -t surprising-wallet-mpc:latest mpc-signer
```

### 方式 B：本机原生编译

本机需先安装：`git`、`cmake`、C++17 编译器（GCC/Clang）、`python3`、`curl`、`make`、`perl`。

直接运行一键构建脚本（会自动在 `/tmp/surprising-wallet-mpc-build` 下准备依赖、编译并跑原生测试）：

```bash
bash mpc-signer/scripts/build-and-test.sh
```

常用可选环境变量：
- `MPC_BUILD_DIR`：自定义构建目录（默认 `/tmp/surprising-wallet-mpc-build`）
- `MPC_BUILD_JOBS`：并行编译线程数（默认 `4`）
- `CBMPC_SOURCE_DIR` / `CBMPC_OPENSSL_ROOT`：复用本地已准备好的依赖目录

如果本地已有依赖，也可以直接用 CMake 手动编译：

```bash
cmake -S mpc-signer -B /tmp/surprising-wallet-mpc-build \
  -DCBMPC_SOURCE_DIR=/path/to/pinned/cb-mpc \
  -DCBMPC_OPENSSL_ROOT=/path/to/patched/openssl
cmake --build /tmp/surprising-wallet-mpc-build --parallel 4
```

---

## 二、如何测试与验证

按从底层到完整业务的顺序，提供 4 级验证入口：

1. **C++ 密码学与三节点原生测试**（无需数据库）
   验证 ECDSA / Ed25519 / BIP340 全部 2-of-3 组合、份额刷新、加密存储防篡改，以及真实拉起 3 个 mTLS 节点通信：
   ```bash
   bash mpc-signer/scripts/build-and-test.sh
   # 或在已编译目录直接重跑测试：
   ctest --test-dir /tmp/surprising-wallet-mpc-build --output-on-failure
   ```
2. **Java 客户端联调验证**（无需数据库）
   编译 `common` 与 `chain-sdks`，拉起 3 个真实节点测试 `MpcClient` 的 TLS 1.3、SPKI 证书绑定与全组合独立验签：
   ```bash
   bash mpc-signer/scripts/test-java-client.sh
   ```
3. **完整钱包业务集成验证**（需本机 PostgreSQL 18 和 Anvil）
   自动创建并清理临时测试库，拉起 3 个真实节点，验证建钥、地址发布、EVM 签名广播和异常恢复：
   ```bash
   bash mpc-signer/scripts/test-wallet-service.sh
   ```
4. **冷备份与冷恢复演练**（验证灾难恢复闭环）
   验证三节点份额、数据库、份额刷新及 Monero 钱包从备份中完整恢复后仍可正常签名：
   ```bash
   bash resources/scripts/regtest/run-mpc-backup-restore.sh
   ```

---

## 三、如何部署与启动

生产环境必须将 **3 个签名节点分别部署在 3 台互相隔离的机器/故障域** 上。每台节点启动前需准备好 4 样东西：
1. **节点配置文件** `node.json`（参考模板 [config/node.example.json](config/node.example.json)）
2. **mTLS 证书**（本节点证书 `node.pem`、本节点私钥 `node.key`、CA 证书 `ca.pem`）
3. **持久化加密存储目录** `store/`（权限必须为 `0700`，不要和其他节点共享）
4. **GCP KMS 解密权限**（配置文件中填入本节点专属的 `kmsKeyName` 和 `wrappedKey`）

### 方式 A：使用 Docker 启动（推荐）

先在宿主机创建目录并赋权给容器内非 root 用户 `wallet-mpc`（UID/GID 固定为 `10001`）：

```bash
sudo install -d -o 10001 -g 10001 -m 0700 \
  /etc/surprising-wallet-mpc \
  /var/lib/surprising-wallet-mpc/store

# 将 node.json、node.pem、node.key（权限 0600）、ca.pem 放到 /etc/surprising-wallet-mpc/
# 注意：容器内运行时，node.json 里的 bindHost 需设为 "0.0.0.0"
```

启动容器（注意保留 `--ulimit memlock=65536:65536`，供节点把解包后的存储密钥锁在内存中）：

```bash
docker run -d \
  --name wallet-mpc-holder-1 \
  --restart unless-stopped \
  --read-only \
  --cap-drop ALL \
  --security-opt no-new-privileges:true \
  --ulimit memlock=65536:65536 \
  --ulimit core=0 \
  -p 8443:8443 \
  -v /etc/surprising-wallet-mpc:/etc/surprising-wallet-mpc:ro \
  -v /var/lib/surprising-wallet-mpc/store:/var/lib/surprising-wallet-mpc/store:rw \
  surprising-wallet-mpc:latest \
  /etc/surprising-wallet-mpc/node.json
```

查看运行日志：

```bash
docker logs -f wallet-mpc-holder-1
```

### 方式 B：原生 Linux 发布包 + systemd 启动

先打出带 SHA-256 校验清单、依赖版本清单和 systemd 模板的发布包：

```bash
MPC_BUILD_DIR=/tmp/surprising-wallet-mpc-build \
  bash mpc-signer/scripts/package-release.sh /absolute/path/surprising-wallet-mpc-release.tar.gz
```

按 [OPERATIONS.md](OPERATIONS.md) 解压安装到宿主机，并使用 [systemd/surprising-wallet-mpc.service](systemd/surprising-wallet-mpc.service) 启动：

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now surprising-wallet-mpc.service
sudo journalctl -u surprising-wallet-mpc.service -f
```

---

## 四、Java 业务端（`wallet-api`）如何对接

3 台节点启动后，在 `wallet-api` 中配置以下参数即可接入（缺任何一项都会在启动时直接报错拦截）：

| 配置项 | 说明 |
|---|---|
| `SW_MPC_CA_FILE` | 校验 3 台节点证书用的 CA 证书路径。 |
| `SW_MPC_CLIENT_CERTIFICATE_FILE` | `wallet-api` 自己的 mTLS 客户端证书。 |
| `SW_MPC_CLIENT_PRIVATE_KEY_FILE` | `wallet-api` 的通信私钥（仅用于双向 TLS 鉴权，不是钱包签名份额）。 |
| `SW_MPC_NODE_{1,2,3}_ID` | 3 台节点各自的证书 SPKI SHA-256 指纹。 |
| `SW_MPC_NODE_{1,2,3}_URL` | 3 台节点各自的 HTTPS 访问地址（如 `https://node1.internal:8443`）。 |
| `SW_MPC_CALL_TIMEOUT` | 单次 RPC 调用超时时间（默认 `5s`）。 |
| `SW_MPC_OPERATION_TIMEOUT` | 整次 MPC 协议会话超时时间（默认 `30s`）。 |

---

## 相关文档

- [英文 README（README.md）](README.md)
- [生产运维与冷恢复手册（OPERATIONS.md）](OPERATIONS.md)
- [GCP KMS 密钥托管配置](../resources/infra/gcp/README.md)
- [项目根目录 README](../README.md)
