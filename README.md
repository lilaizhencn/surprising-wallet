# Surprising Wallet

> **Official Website**: [TokDou](https://tokdou.com) ([English](https://tokdou.com/en)) · **Product**: [custody.tokdou.com](https://custody.tokdou.com) · **Frontend**: [surprising-wallet-web](https://github.com/lilaizhencn/surprising-wallet-web) · **Tenant Demo**: [tenant-demo.tokdou.com](https://tenant-demo.tokdou.com/) · **Technical Guides**: [Bitcoin Wallet & UTXO](https://tokdou.com/en/tutorials/bitcoin-public-chain-beginner-guide) | [Ethereum & EVM Custody](https://tokdou.com/en/tutorials/ethereum-evm-chain-beginner-guide)

Surprising Wallet is a multi-tenant blockchain custody platform for exchanges, payment providers, and digital-asset businesses. It provides tenant-isolated deposit addresses, chain monitoring, confirmations, ledger posting, withdrawals, collection, gas accounting, audit trails, and signed webhooks behind one operational control plane.

The public product site and operational Console are the separate frontend, [surprising-wallet-web](https://github.com/lilaizhencn/surprising-wallet-web).

PostgreSQL is the source of truth for balances and workflow state. PGMQ transports signing work in that same database. Every enabled chain and asset is controlled through database configuration.

## Supported Chains

The current codebase supports **28 chains across 13 integration groups (13 EVM chains and 15 non-EVM chains)**. The list below follows `common/.../ChainType.java`. Network activation, RPC endpoints, token configuration, and operational switches are database driven.

Icons are loaded from each project's official website favicon. Every icon and network name links to the official project website.

<table>
<thead>
<tr>
<th>Integration group</th>
<th>Supported networks</th>
<th>Native coin (Symbol)</th>
<th>Fee / Gas coin</th>
<th>USDT status</th>
<th>USDC status</th>
</tr>
</thead>
<tbody>
<tr>
<td rowspan="4"><strong>Bitcoin-like UTXO</strong></td>
<td><a href="https://bitcoin.org/"><img src="https://www.google.com/s2/favicons?domain=bitcoin.org&amp;sz=32" alt="BTC" width="20" height="20"></a> Bitcoin</td>
<td>Bitcoin (<code>BTC</code>)</td>
<td><code>BTC</code></td>
<td>Discontinued (Omni)</td>
<td>Not issued</td>
</tr>
<tr>
<td><a href="https://litecoin.org/"><img src="https://www.google.com/s2/favicons?domain=litecoin.org&amp;sz=32" alt="LTC" width="20" height="20"></a> Litecoin</td>
<td>Litecoin (<code>LTC</code>)</td>
<td><code>LTC</code></td>
<td>Not issued</td>
<td>Not issued</td>
</tr>
<tr>
<td><a href="https://dogecoin.com/"><img src="https://www.google.com/s2/favicons?domain=dogecoin.com&amp;sz=32" alt="DOGE" width="20" height="20"></a> Dogecoin</td>
<td>Dogecoin (<code>DOGE</code>)</td>
<td><code>DOGE</code></td>
<td>Not issued</td>
<td>Not issued</td>
</tr>
<tr>
<td><a href="https://bitcoincash.org/"><img src="https://www.google.com/s2/favicons?domain=bitcoincash.org&amp;sz=32" alt="BCH" width="20" height="20"></a> Bitcoin Cash</td>
<td>Bitcoin Cash (<code>BCH</code>)</td>
<td><code>BCH</code></td>
<td>Not issued</td>
<td>Not issued</td>
</tr>
<tr>
<td rowspan="13"><strong>EVM and EVM L2</strong></td>
<td><a href="https://ethereum.org/"><img src="https://www.google.com/s2/favicons?domain=ethereum.org&amp;sz=32" alt="ETH" width="20" height="20"></a> Ethereum (L1)</td>
<td>Ether (<code>ETH</code>)</td>
<td><code>ETH</code></td>
<td>Native (ERC-20)</td>
<td>Native (ERC-20)</td>
</tr>
<tr>
<td><a href="https://www.bnbchain.org/"><img src="https://www.google.com/s2/favicons?domain=www.bnbchain.org&amp;sz=32" alt="BNB" width="20" height="20"></a> BNB Smart Chain (L1)</td>
<td>BNB (<code>BNB</code>)</td>
<td><code>BNB</code></td>
<td>Bridged (Binance-Peg)</td>
<td>Bridged (Binance-Peg)</td>
</tr>
<tr>
<td><a href="https://polygon.technology/"><img src="https://www.google.com/s2/favicons?domain=polygon.technology&amp;sz=32" alt="Polygon" width="20" height="20"></a> Polygon PoS (L1)</td>
<td>Polygon Ecosystem Token (<code>POL</code>)</td>
<td><code>POL</code></td>
<td>USDT0</td>
<td>Native (ERC-20)</td>
</tr>
<tr>
<td><a href="https://arbitrum.io/"><img src="https://www.google.com/s2/favicons?domain=arbitrum.io&amp;sz=32" alt="Arbitrum" width="20" height="20"></a> Arbitrum One (L2)</td>
<td>Ether (<code>ETH</code>)</td>
<td><code>ETH</code></td>
<td>USDT0</td>
<td>Native (ERC-20)</td>
</tr>
<tr>
<td><a href="https://www.optimism.io/"><img src="https://www.google.com/s2/favicons?domain=www.optimism.io&amp;sz=32" alt="Optimism" width="20" height="20"></a> OP Mainnet (L2)</td>
<td>Ether (<code>ETH</code>)</td>
<td><code>ETH</code></td>
<td>USDT0</td>
<td>Native (ERC-20)</td>
</tr>
<tr>
<td><a href="https://base.org/"><img src="https://www.google.com/s2/favicons?domain=base.org&amp;sz=32" alt="Base" width="20" height="20"></a> Base (L2)</td>
<td>Ether (<code>ETH</code>)</td>
<td><code>ETH</code></td>
<td>Bridged</td>
<td>Native (ERC-20)</td>
</tr>
<tr>
<td><a href="https://www.avax.network/"><img src="https://www.google.com/s2/favicons?domain=www.avax.network&amp;sz=32" alt="Avalanche C-Chain" width="20" height="20"></a> Avalanche C-Chain (L1)</td>
<td>Avalanche (<code>AVAX</code>)</td>
<td><code>AVAX</code></td>
<td>Native (ERC-20)</td>
<td>Native (ERC-20)</td>
</tr>
<tr>
<td><a href="https://hyperliquid.xyz/"><img src="https://www.google.com/s2/favicons?domain=hyperliquid.xyz&amp;sz=32" alt="HyperEVM" width="20" height="20"></a> HyperEVM (L1)</td>
<td>Hyperliquid (<code>HYPE</code>)</td>
<td><code>HYPE</code></td>
<td>USDT0</td>
<td>Native (ERC-20)</td>
</tr>
<tr>
<td><a href="https://linea.build/"><img src="https://www.google.com/s2/favicons?domain=linea.build&amp;sz=32" alt="Linea" width="20" height="20"></a> Linea (L2)</td>
<td>Ether (<code>ETH</code>)</td>
<td><code>ETH</code></td>
<td>Bridged</td>
<td>Native (ERC-20)</td>
</tr>
<tr>
<td><a href="https://scroll.io/"><img src="https://www.google.com/s2/favicons?domain=scroll.io&amp;sz=32" alt="Scroll" width="20" height="20"></a> Scroll (L2)</td>
<td>Ether (<code>ETH</code>)</td>
<td><code>ETH</code></td>
<td>Bridged</td>
<td>Bridged (Circle Standard)</td>
</tr>
<tr>
<td><a href="https://www.unichain.org/"><img src="https://www.google.com/s2/favicons?domain=www.unichain.org&amp;sz=32" alt="Unichain" width="20" height="20"></a> Unichain (L2)</td>
<td>Ether (<code>ETH</code>)</td>
<td><code>ETH</code></td>
<td>USDT0</td>
<td>Native (ERC-20)</td>
</tr>
<tr>
<td><a href="https://www.okx.com/xlayer"><img src="https://www.google.com/s2/favicons?domain=okx.com&amp;sz=32" alt="X Layer" width="20" height="20"></a> X Layer (L2)</td>
<td>OKB (<code>OKB</code>)</td>
<td><code>OKB</code></td>
<td>USDT0</td>
<td>Native (ERC-20)</td>
</tr>
<tr>
<td><a href="https://docs.robinhood.com/"><img src="https://www.google.com/s2/favicons?domain=docs.robinhood.com&amp;sz=32" alt="Robinhood Chain" width="20" height="20"></a> Robinhood Chain (L2)</td>
<td>Ether (<code>ETH</code>)</td>
<td><code>ETH</code></td>
<td>Not issued</td>
<td>Not issued</td>
</tr>
<tr>
<td><strong>Hyperliquid</strong></td>
<td><a href="https://hyperliquid.xyz/"><img src="https://www.google.com/s2/favicons?domain=hyperliquid.xyz&amp;sz=32" alt="HyperCore" width="20" height="20"></a> HyperCore</td>
<td>USD Coin (<code>USDC</code>)</td>
<td>Gasless (spot transfer)</td>
<td>Not issued</td>
<td>Canonical (via HyperEVM / Arbitrum bridge)</td>
</tr>
<tr>
<td><strong>TRON</strong></td>
<td><a href="https://tron.network/"><img src="https://www.google.com/s2/favicons?domain=tron.network&amp;sz=32" alt="TRON" width="20" height="20"></a> TRON</td>
<td>TRON (<code>TRX</code>)</td>
<td><code>TRX</code> (Bandwidth / Energy)</td>
<td>Native (TRC-20)</td>
<td>Discontinued</td>
</tr>
<tr>
<td><strong>XRP Ledger</strong></td>
<td><a href="https://xrpl.org/"><img src="https://www.google.com/s2/favicons?domain=xrpl.org&amp;sz=32" alt="XRP" width="20" height="20"></a> XRP Ledger</td>
<td>XRP (<code>XRP</code>)</td>
<td><code>XRP</code></td>
<td>Not issued</td>
<td>Native (Issued Currency)</td>
</tr>
<tr>
<td><strong>Solana</strong></td>
<td><a href="https://solana.com/"><img src="https://www.google.com/s2/favicons?domain=solana.com&amp;sz=32" alt="Solana" width="20" height="20"></a> Solana</td>
<td>Solana (<code>SOL</code>)</td>
<td><code>SOL</code></td>
<td>Native (SPL)</td>
<td>Native (SPL)</td>
</tr>
<tr>
<td><strong>TON</strong></td>
<td><a href="https://ton.org/"><img src="https://www.google.com/s2/favicons?domain=ton.org&amp;sz=32" alt="TON" width="20" height="20"></a> TON</td>
<td>Toncoin (<code>TON</code>)</td>
<td><code>TON</code></td>
<td>Native (Jetton)</td>
<td>Not issued</td>
</tr>
<tr>
<td><strong>Aptos</strong></td>
<td><a href="https://aptosfoundation.org/"><img src="https://www.google.com/s2/favicons?domain=aptosfoundation.org&amp;sz=32" alt="Aptos" width="20" height="20"></a> Aptos</td>
<td>Aptos (<code>APT</code>)</td>
<td><code>APT</code></td>
<td>Native (Fungible Asset)</td>
<td>Native (Fungible Asset)</td>
</tr>
<tr>
<td><strong>Sui</strong></td>
<td><a href="https://sui.io/"><img src="https://www.google.com/s2/favicons?domain=sui.io&amp;sz=32" alt="Sui" width="20" height="20"></a> Sui</td>
<td>Sui (<code>SUI</code>)</td>
<td><code>SUI</code></td>
<td>Bridged</td>
<td>Native (Coin)</td>
</tr>
<tr>
<td><strong>Cardano</strong></td>
<td><a href="https://cardano.org/"><img src="https://www.google.com/s2/favicons?domain=cardano.org&amp;sz=32" alt="Cardano" width="20" height="20"></a> Cardano</td>
<td>Cardano (<code>ADA</code>)</td>
<td><code>ADA</code></td>
<td>Not issued</td>
<td>Not issued</td>
</tr>
<tr>
<td><strong>Polkadot</strong></td>
<td><a href="https://polkadot.com/"><img src="https://www.google.com/s2/favicons?domain=polkadot.com&amp;sz=32" alt="Polkadot" width="20" height="20"></a> Polkadot</td>
<td>Polkadot (<code>DOT</code>)</td>
<td><code>DOT</code></td>
<td>Native (Asset Hub #1984)</td>
<td>Native (Asset Hub #1337)</td>
</tr>
<tr>
<td><strong>NEAR</strong></td>
<td><a href="https://near.org/"><img src="https://www.google.com/s2/favicons?domain=near.org&amp;sz=32" alt="NEAR" width="20" height="20"></a> NEAR</td>
<td>NEAR Protocol (<code>NEAR</code>)</td>
<td><code>NEAR</code></td>
<td>Native (NEP-141)</td>
<td>Native (NEP-141)</td>
</tr>
<tr>
<td><strong>Monero</strong></td>
<td><a href="https://www.getmonero.org/"><img src="https://www.google.com/s2/favicons?domain=www.getmonero.org&amp;sz=32" alt="Monero" width="20" height="20"></a> Monero</td>
<td>Monero (<code>XMR</code>)</td>
<td><code>XMR</code></td>
<td>Not issued</td>
<td>Not issued</td>
</tr>
</tbody>
</table>

## Architecture

```mermaid
flowchart LR
    subgraph Runtime["wallet-api"]
    API
    Services
    Adapters
    end
    Tenant[Tenants / Console / API clients] --> API[Spring MVC control plane]
    API --> Services[Application services<br/>workflows · jobs · state transitions]
    Services --> Adapters[Chain adapters<br/>RPC · scanners · signing · broadcast]
    Adapters --> Networks[(Supported networks)]
    Services --> PostgreSQL[(PostgreSQL<br/>ledger · custody state · audit)]
    Services --> PGMQ[(PGMQ<br/>durable signing queues)]
    PGMQ --- PostgreSQL
    PGMQ --> Services
    Services <-->|mTLS| MPC[Independent MPC holders<br/>2-of-3 · cb-mpc / native Monero]
    Services <-->|mTLS proofs| Approval[wallet-approval<br/>independent review process]
    API --> Common[common]
    API --> SDKs[chain-sdks]
```

| Module | Responsibility |
|---|---|
| `wallet-api` | Spring MVC API and console, scheduled jobs, custody workflows, chain adapters, repositories, gas accounting, webhooks, and startup validation. |
| `wallet-approval` | Separate process, identity, and database role for withdrawal review and signing proofs. |
| `common` | Shared chain and asset contracts, MPC transport and signing DTOs, and cross-module infrastructure. |
| `chain-sdks` | Bitcoin-like, TRON, RPC, UTXO, BIP32, Ed25519, and Protobuf SDK components. |
| `resources/infra/mpc-signer` | Independent native signing service. Each holder keeps its own encrypted share. Monero uses its native multisig protocol. |

Java dependencies are `wallet-api → common, chain-sdks` and `wallet-approval → common, chain-sdks`. The API calls the native holders and the approval service over mTLS. Inside `wallet-api`, controllers and jobs handle request boundaries and scheduling. Services own workflows. Each SQL repository is responsible for one table. See [architecture](resources/docs/zh/architecture.md).

## Requirements

- JDK 27
- Maven 3.9+
- Spring Boot 4.2.0, managed by the root `pom.xml`
- PostgreSQL 17 or newer (local integration tests use the installed PostgreSQL 18)
- PGMQ with `send` headers, `read_ct`, `archive`, and `set_vt` (including Supabase PGMQ 1.5.1)
- Node.js only for the Polkadot runtime bridge and selected test infrastructure

## Run locally

`resources/docs/db/surprising-wallet-init-pgsql.sql` is the only database baseline. It is destructive: it enables PGMQ, then drops application tables. Use it only on a new or disposable database. Initialize as a database administrator, then provision separate restricted Wallet and approval roles.

```bash
createdb -h 127.0.0.1 -p 5432 surprising_wallet_test_local
psql -h 127.0.0.1 -p 5432 -d surprising_wallet_test_local -v ON_ERROR_STOP=1 -f resources/docs/db/surprising-wallet-init-pgsql.sql
export SW_DB_URL=jdbc:postgresql://127.0.0.1:5432/surprising_wallet_test_local

mvn -pl wallet-api -am clean package
java -jar wallet-api/target/wallet-api-1.0.0-SNAPSHOT.jar
```

Queue grants for the API role are in [Startup and testing](resources/docs/zh/startup-and-testing.md). Native holders do not use PostgreSQL or PGMQ.

Set the database, custody master key, platform administrator, MPC transport, CORS, and chain RPC configuration before startup. Keep private keys, seed phrases, production credentials, and RPC secrets out of Git.

`wallet-api` runs the API and chain jobs. `wallet-approval` is a second process; see [wallet-approval/README.md](wallet-approval/README.md). Run three native holders separately, each with its own storage, encryption key, and mTLS identity.

Configure `SW_MPC_CA_FILE`, `SW_MPC_CLIENT_CERTIFICATE_FILE`, `SW_MPC_CLIENT_PRIVATE_KEY_FILE`, and `SW_MPC_NODE_{1,2,3}_ID` / `_URL`. The transport private key authenticates the API. Signing shares stay on the holders. Missing MPC configuration fails startup. Holder setup is in [native service operations](resources/infra/mpc-signer/OPERATIONS.md).

Leave `SW_WALLET_DEV_FAUCET_ENABLED=false` unless the development faucet funding configuration is complete.

## Deploy

### systemd

Service units are in `resources/infra/systemd/`. On a new host:

1. Install PostgreSQL 17 or newer and a compatible PGMQ extension. Self-managed install steps are in [Startup and testing](resources/docs/zh/startup-and-testing.md#3-pgmq).
2. Initialize a new database with `resources/docs/db/surprising-wallet-init-pgsql.sql`. On Supabase, use a new project: the baseline deletes application tables, and role provisioning changes schema owners and grants.
3. Install `/etc/surprising-wallet/wallet.env` with the API configuration and the MPC transport identity.
4. Configure the three native holders, each with its own secrets and storage.
5. Install `surprising-wallet.service`, which runs `current/wallet-server.jar`, as the unprivileged `wallet` user. The health endpoint is `/actuator/health`.

### Automatic updates

`surprising-wallet-auto-update.timer` runs `scripts/deploy/backend-auto-update.sh` every five minutes. It fast-forwards `/opt/surprising-wallet-source` to `origin/master` and builds only when that commit is not the deployed release. Database and chain integration tests are excluded. The `wallet-build` account owns the checkout and Maven cache and has no wallet secrets. A failed build leaves the running service in place.

Install JDK 27, Maven, and Git, then install the script and the unit files from `resources/infra/systemd/`. `journalctl -u surprising-wallet-auto-update.service` shows the result. `systemctl stop surprising-wallet-auto-update.timer` pauses updates. Automatic deployment leaves environment files and databases unchanged, and it does not apply the initialization SQL. Activation and rollback are in `scripts/deploy/backend-deploy.sh`.

### Logs and monitoring

Application logs rotate daily or at 20 MB. A host monitor checks services, HTTPS, PostgreSQL, PGMQ, and errors. Thresholds, alerts, and rollback are in [Operations and monitoring](resources/docs/zh/operations-monitoring.md).

## Documentation

Longer guides are under `resources/docs/zh`. [resources/docs/README_CN.md](resources/docs/README_CN.md) is the index.

| Topic | Document |
|---|---|
| Startup, tests, and PGMQ | [startup-and-testing.md](resources/docs/zh/startup-and-testing.md) |
| Architecture | [architecture.md](resources/docs/zh/architecture.md) |
| Custody flows | [system-code-flow.md](resources/docs/zh/system-code-flow.md) |
| Multi-tenant custody | [multi-tenant-custody.md](resources/docs/zh/multi-tenant-custody.md) |
| Database baseline and upgrades | [database.md](resources/docs/zh/database.md) |
| Custody API | [custody-v1.yaml](resources/docs/openapi/custody-v1.yaml) |
| Operations and monitoring | [operations-monitoring.md](resources/docs/zh/operations-monitoring.md) |
| Native signer operations | [OPERATIONS.md](resources/infra/mpc-signer/OPERATIONS.md) |
| Frontend | [surprising-wallet-web](https://github.com/lilaizhencn/surprising-wallet-web) |
