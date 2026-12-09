# 多租户托管钱包


Surprising Wallet 是托管钱包基础设施，不管理租户自己的客户、用户名、商户、订单和内部账务规则。

## 隔离模型

所有对外托管查询都从认证凭证确定数据范围：

| 凭证 | 租户范围来源 |
|---|---|
| 平台 Console 会话 | 平台管理员，只能操作平台控制面 |
| 租户 Console 会话 | 租户用户和会话中保存的 `tenant_id` |
| API Key | 加密 API 凭证中保存的 `tenant_id` |

客户端不能提交一个可被信任的 `tenantId`。服务从凭证解析租户，并在地址、充提、事件、
投递记录和审计查询中强制带上该租户范围。

## 租户用户与地址分配

租户请求一条链的新充值地址时，提交链代码 `chainId` 和租户定义的账户标识 `subject`。服务从该链当前唯一启用的
`chain_profile` 自动确定网络：

```http
POST /custody/api/v1/addresses
X-Custody-Key: swk_...
X-Custody-Timestamp: 1784486400
X-Custody-Nonce: 2FSvJwQp1QdwLk2B
X-Custody-Signature: ...
Content-Type: application/json

{
  "chainId": "ETH",
  "subject": "user_10086",
  "addressVersion": 0
}
```

`chainId` 是链代码，例如 `ETH`、`BTC`、`SOLANA`，不是 EVM 数值 chain ID。`subject`
可以是用户、商户或系统账户的稳定业务标识。`addressVersion` 是租户管理的地址版本，省略时为
`0`。`(tenant, chain, subject, addressVersion)` 是业务幂等键；相同参数重复请求返回原地址，
不需要额外的幂等请求头。需要给用户更换地址时，把版本递增为 `1`、`2` 等即可。旧版本地址
不会删除或停止监听，迟到充值仍会识别并记到同一个 `subject`。同一租户使用相同 `subject` 和
`addressVersion` 请求任意 EVM 链时，因为统一使用 `coinType=60` 和相同派生坐标，所以返回同一个
地址。调用方应保存返回的地址 ID、地址和版本。

Console 可以不经过租户 API 手动创建地址，也可以修改地址的标签、元数据和启用状态。停用地址
仍然继续监控，并继续计入租户资产总览，保证迟到充值和已有资金不会消失。

发起提现前，调用方可通过 `GET /custody/api/v1/address-balances`，按链、币种、`subject`
和提现金额查询当前余额足够的活跃地址。接口按地址版本从新到旧返回租户内地址及其可用余额，
调用方再把返回的 `custodyAddressId` 交给提现接口。余额查询只是只读快照，提交提现时仍会重新校验并预留余额。

### 租户地址派生

每个租户在创建时从 `custody_derivation_namespace_seq` 获得唯一的
`tenantNamespace`。服务把 `(tenantId, subject)` 稳定映射为从 1 开始分配的内部
`derivationSubject`；相同租户的相同 subject 始终使用同一个派生编号，不同租户互不共享。
secp256k1/Bitcoin-like 地址使用以下非 hardened、自定义 BIP44 形态路径：

```text
m / 44 / coinType / tenantNamespace / derivationSubject / childIndex
```

Ed25519 地址使用 SLIP-0010 hardened 路径：

```text
m / 44' / coinType' / tenantNamespace' / derivationSubject' / childIndex'
```

其中 EVM 链统一使用 `coinType=60`；其他 secp256k1/Bitcoin-like 链使用
`chain_profile.bip44_coin_type`；Ed25519 链使用代码中固定的 SLIP-0044 coin type。
普通用户的 `addressVersion` 会映射到派生路径的内部 `childIndex`；版本不是钱包写死的固定槽位。
同一租户、链、subject 和版本只允许一条地址记录，数据库事务级锁和唯一约束共同保证并发请求
返回同一个地址。`childIndex` 是内部派生信息，不在租户地址 API 中暴露。
`__sw_` 前缀由钱包内部系统账户保留，API 和普通 Console 地址不能使用。

每个租户在每条已开通链上可从“租户链管理”生成一个系统归集/Gas 地址。该地址使用钱包保留的
`derivationSubject`，并固定为 `childIndex=1`。同一租户的所有 EVM 链共用
`__sw_collection__:evm` 派生主体，因此地址完全相同；非 EVM 链仍使用链级派生主体。
同一租户和链重复生成会返回同一个地址。
地址收到并确认的原生币同时作为该链链上操作的 Gas 资金。链管理页面直接展示地址和复制按钮，
不再设置单独的 Gas 资金池页面。

租户只需要开通主链，不需要逐个开通 Token。主链开通后，平台当前支持的全部 Token 自动支持
充值和提现。平台已配置但暂停的 Token 仍然展示，但不可充值或提现；平台恢复支持后，所有已开通
该主链的租户自动恢复使用。

Monero 不使用 BIP44；地址由 wallet RPC 创建 subaddress，并记录
`monero-wallet-rpc:m/0/{subaddressIndex}`。

创建地址不发送 Webhook。充值确认后才发送：

```json
{
  "id": "5f2034d1-39f0-4c07-83b0-e0d8dfb8ed48",
  "type": "DEPOSIT.CONFIRMED",
  "createdAt": "2026-07-20T01:00:00Z",
  "data": {
    "depositId": "13d45f9e-d8a1-4fae-a591-75b62dad5df4",
    "subject": "user_10086",
    "chain": "ETH",
    "asset": "USDT",
    "address": "0x...",
    "amount": 100.000000,
    "txHash": "0x...",
    "logIndex": 0,
    "confirmations": 20
  }
}
```

租户消费该事件，可直接用 `subject` 映射到自己的客户并入账。

## 资产口径

`ledger_balance` 是余额事实来源。概览的资产明细列出已开通链的原生币和平台已配置 Token，
即使余额为零也会显示。原生币与 Token 平级展示；同一 Token 存在于多条链时先显示跨链汇总，
展开后按链展示余额。余额按 `chain + asset_symbol` 从全部相关 account ID 聚合：

- `availableBalance`
- `lockedBalance`
- `totalBalance`
- 托管地址数量

充值依靠链交易唯一键只入账一次。创建提现时，现有钱包账本会原子检查并冻结选中地址账户的资金。
Custody 提现记录持续跟踪底层订单的签名、广播、确认和失败状态。提现目标是经过链适配器校验的
外部地址，不要求先由本钱包服务创建；必须预先准备 Token 账户的链仍保留各自的准备校验。

提现有两种本金来源，并且都必须带独立的提现用户标识 `subject`。`ADDRESS` 冻结指定客户地址的可用余额，不能使用 Gas 储备地址。`TENANT_POOL` 由服务选择来源：把同一租户、同一链、同一资产的客户本金归集到资金池账户后出款；Gas 账户和热提库存留在池外。HTTP 金额使用十进制字符串。冻结前按该链资产精度校验，并限制在 `numeric(84,24)` 可精确存储的范围内。普通 EVM 在广播前保存 nonce、签名字节和业务哈希，失败时只重放同一笔交易。确认失败释放本金，链上 Gas 单独结算。出款与恢复的共同边界见 [系统代码流程](system-code-flow.md)。

## API 认证

API Key 默认可以调用全部租户 API，不需要选择权限。Secret 只展示一次，并用
`SW_CUSTODY_SECRET_MASTER_KEY` 加密保存。

规范请求串：

```text
timestampSeconds + "\n" +
nonce + "\n" +
upper(method) + "\n" +
requestPathAndRawQuery + "\n" +
hexLowercase(SHA-256(rawBodyBytes))
```

`X-Custody-Signature` 使用无 Padding 的 Base64URL：

```text
HMAC-SHA256(apiSecret, canonicalRequest)
```

服务端校验时间窗口，并在窗口内永久拒绝重复 Nonce。创建地址和提现还必须传
`Idempotency-Key`。提现幂等键永久有效；同一键在余额、配置或重组检查之前重放，提交不同内容会被拒绝。
`POST /custody/api/v1/withdrawals/resolve` 与创建互斥：已受理的键返回原提现，尚未受理的键被永久拒绝，之后不能再创建成功。HTTP 错误、超时或查询缺失都不是退款依据。
提现请求还必须明确发送 `"confirmed": true`；Console 会先展示独立确认页，再提交该字段。
参数校验和下游业务失败统一返回带可操作提示的 JSON 错误结构，签名错误不会回显凭证或签名材料。

租户打开 IP 白名单后，每个 API 请求都必须来自已启用的 IPv4/IPv6 CIDR。应用使用直连 HTTP
对端地址，因此反向代理必须建立可信对端边界；不要在没有可信代理配置时接受客户端随意提交的
转发头。

## Webhook

Webhook 不需要选择订阅事件。每个通过 API 创建的托管地址所产生的以下事件，都会自动投递到该
租户所有已验证并启用的 Webhook 端点。Console 手动创建地址产生的事件只保留内部审计，不发送
租户业务回调：

- `DEPOSIT.CONFIRMED`
- `WITHDRAWAL.CREATED`
- `WITHDRAWAL.BROADCAST`
- `WITHDRAWAL.BROADCAST_UNKNOWN`
- `WITHDRAWAL.CONFIRMED`
- `WITHDRAWAL.FAILED`

端点必须先通过验证。服务发送带 `data.challenge` 的 `WEBHOOK.VERIFICATION`，端点应返回：

```json
{ "challenge": "<原值>" }
```

每次投递携带：

```text
X-Custody-Event-Id
X-Custody-Event-Type
X-Custody-Timestamp
X-Custody-Signature: v1=<base64url-hmac>
```

签名内容为：

```text
timestamp + "." + X-Custody-Event-Id + "." + X-Custody-Event-Type + "." + 原始请求 Body
```

接收方应先验签，再校验 Body 的 `id`、`type` 与对应请求头完全一致，之后按事件 ID 幂等处理，并拒绝过期时间戳。事件与投递记录在同一个数据库事务
中持久化。Worker 使用 `SKIP LOCKED` 抢占任务、指数退避重试并限制响应/错误保存长度，失败记录
可以在 Console 手动重试。

自动重试从 30 秒开始，采用带确定性抖动的指数退避，支持服务端返回的合法 `Retry-After`，
最多自动尝试 10 次，单次等待上限为 6 小时。手动重试会开启新的重试周期，但不会删除此前记录。
Console 可以查看每次尝试的触发方式、HTTP 结果、耗时、错误、下次重试时间、周期和累计次数。
Worker 租约过期会形成明确的恢复记录，尝试隔离会阻止迟到的旧 Worker 覆盖较新的投递结果。

## 租户开通与网络费地址

Console 开通检查包含 6 步：

1. 创建 API Key，并妥善保存只显示一次的 Secret；
2. 开启 IP 白名单并至少配置一条 CIDR；
3. 创建并验证 Webhook；
4. 在租户链管理中生成业务网络的归集/Gas 地址；
5. 向 Gas 地址充值原生币并等待确认；
6. 至少创建一个客户地址。

归集/Gas 地址是租户在对应网络上的原生币专用地址。确认后的充值通过现有链上归集流程进入
热钱包，同时形成可审计的租户预付 Gas 余额。Gas 地址、Gas 充值和 Gas 余额不会混入客户地址、
客户充值或客户资产总览。

创建托管提现时，系统会在同一事务内冻结客户请求提现的金额和对应网络的一笔保守 Gas 预留额，
不会再从客户地址重复扣一笔网络费。提现失败、拒绝或取消会释放 Gas；提现确认后，
能取得链上手续费的适配器按链上记录结算，
否则按保守配置额结算。每次预留、释放、结算和交易哈希都保留在 Gas 使用历史中。

如果实际手续费超过已充值余额，该记录会变成 `OVERDUE`，对应网络暂停接受新提现。
租户补充原生币并确认到账后，对账任务会自动结清欠费并恢复处理。

EVM ERC-20 充值地址后续可通过 [EIP-7702 免 Gas 批量归集目标方案](eip7702-collection.md)，由链级 Relayer
代付实际网络 Gas，使客户充值地址无需预存 ETH；租户 Gas 账户仍负责可审计的费用预付和结算。

## Console 能力

平台管理员：

- 创建隔离租户和首个租户管理员；
- 按名称、Slug 和状态搜索及分页查看租户；
- 进入租户详情，统一查看基本配置、开通进度、管理员、客户资产和地址、Gas
  储备、API Key、IP 白名单、Webhook、近期充提与审计活动；
- 修改租户名称和报表币种；Slug 与派生命名空间保持不可变；
- 在不读取或替换密码的前提下，解除租户管理员的临时登录锁定；
- 暂停或重新启用租户。暂停会立即阻断签名 API，并注销该租户全部活动
  Console 会话；重新启用不会恢复已经注销的会话。

租户管理员：

- 查看聚合资产；
- 按开通检查完成配置，并为每条业务网络预充值 Gas；
- 创建、搜索、标记、停用和重新启用地址；
- 查询充值和提现记录；
- 从 Console 创建提现；
- 创建/撤销拥有完整租户 API 访问能力的 API Key；
- 开启和配置 IP 白名单；
- 创建、验证、停用和重新启用 Webhook；
- 查看完整 Webhook 尝试历史，并手动重试失败投递；
- 查看租户审计日志。

## 生产要求

- 生产环境必须生成独立的 BIP32、Ed25519 和签名材料，不能复用测试 seed。
- `SW_CUSTODY_SECRET_MASTER_KEY`、签名根密钥、数据库/RPC 凭证和管理员密码必须存放在密钥系统。
- 通过 TLS 提供服务，Custody/Console CORS 只允许正式 Console 域名。
- 钱包和签名网络保持私有。Webhook 出网使用白名单代理或防火墙。应用 DNS 检查只能降低 SSRF
  风险，不能替代网络层出网控制。
- PostgreSQL 开启持续备份和时间点恢复。Custody 状态以 PostgreSQL 为事实来源；PGMQ 消息与归档也纳入备份；费用报价存储于 chain_fee_rate。
- 监控 Webhook 积压和失败、提现对账延迟、扫链延迟、账本异常、RPC 健康、数据库饱和度和签名服务。

## 租户登录安全管理

管理员登录后点击右上角昵称进入「账号安全」，可扫码绑定谷歌验证器；密码确认和一次有效验证码全部通过后才算绑定完成。已绑定的验证器即使尚未强制，也会参与后续登录校验。子账号的邮箱 / 谷歌强制要求和绑定状态在「团队成员 → 登录安全」查看与设置，保存后原有会话立即撤销。非管理员不能自行关闭政策。失去设备时，管理员在成员行选择「重置谷歌验证器」并填写原因；租户管理员自身失去设备，由平台管理员在租户详情重置。强制绑定要求保留，下次密码校验后必须重新扫码确认。

邮件配置位于 `wallet-api/src/main/resources/application.yaml`：仅在实际接通 SMTP 时设置 `spring.mail.host / port / username / password`、STARTTLS、连接 / 读写超时（建议 5 秒）以及 `sw.wallet.custody.email-verification.from`，验证邮件发送成功后再启用 `sw.wallet.custody.email-verification.enabled`。默认不配置 `spring.mail`，以免空 SMTP 参数启用邮件健康检查并使服务健康状态错误；此时不发送真实邮件，也不允许开启强制邮箱校验。启用时保留 TLS 验证，不把账号验证码或 SMTP 密码写入日志。配置修改后重启应用并验证发送，再向人员开启强制邮箱要求。

浏览器 Console 写请求检查精确 Origin 白名单，配置 `SW_CUSTODY_CORS_ORIGINS` 时必须包含实际 Console HTTPS Origin；不要填星号、路径或任意后缀。生产 Cookie 开启 Secure。认证、绑定和审批列表响应均不缓存。前端只保存已经完成验证的会话显示信息，密码、验证码、绑定种子不进入 localStorage / sessionStorage。

「审批管理」展示本租户全部原始申请及本地审批收据，并链接独立审批站点。需要使用单独激活的审批身份；Wallet 登录政策不会改变独立审批账号密码或身份状态。独立管理员本身具备协助审批权限，仍按一名不同审批人计票，禁止本人发起本人批准。审批站点可查看每条决定的成员 ID、理由、时间及所需通过票数。

现有数据库基线新增用户安全政策 / TOTP 密文字段以及会话验证状态字段，均在唯一空库初始化脚本 `resources/docs/db/surprising-wallet-init-pgsql.sql` 中维护；禁止对已有业务数据库执行该脚本。现有业务库需要保留数据升级时，使用 `scripts/ops/upgrade-tenant-login-security.sql`，不要执行空库初始化脚本。先核对实际服务连接的主机、数据库、两表所有者和原始行数，并备份两张表；以具备这两张表 DDL 权限的维护连接执行。脚本只追加当前基线的 16 个字段和验证次数约束，五秒锁等待、三十秒语句超时，任何字段类型校验失败均回滚整次更新。重复执行不重置已有政策、绑定密文或会话状态，不修改运行账号权限。完成后重新用服务运行账号验证新字段可读，并核对原始记录未变，再发布程序。

本地升级脚本验证：`bash resources/scripts/regtest/test-login-security-upgrade.sh`，只使用开发机既有 PostgreSQL 18 中的临时测试库，覆盖原数据 / 默认值、验证次数限制、重复执行以及类型不符回滚。改表失败由事务回滚；程序回滚保留全部新增字段和绑定数据。启用二次验证后，不得回退到忽略验证政策的旧程序，须保持登录验证边界并发布修复版本。
