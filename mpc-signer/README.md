# MPC Signer (`mpc-signer`)

Independent native 2-of-3 threshold signing service for `surprising-wallet`.

Each of the three signing holders runs as an isolated C++ daemon (`wallet-mpc-signer`) with its own encrypted share directory, GCP KMS-wrapped storage key, and mTLS certificate identity. `wallet-api` and `wallet-approval` never hold private keys or key shares.

For production deployment, key-share backup, cold recovery, and indeterminate-transaction procedures, see [OPERATIONS.md](OPERATIONS.md).

## Architecture & Security Boundaries

- **2-of-3 Threshold Cryptography (`wallet_mpc_engine`)**:
  - Built on pinned [cb-mpc v0.3.0](https://github.com/coinbase/cb-mpc/releases/tag/v0.3.0) (`08420400664f55b9f66ff98166db7fd9a4ebf015`) with its required patched OpenSSL 4.0.3 (`libssl.a` / `libcrypto.a`, never silently substituted with system `libcrypto`).
  - Uses only public `include/cbmpc/api` interfaces: `generate` (3-party DKG), `public_key` (joint public key), `sign` (any 2-of-3 quorum), and `refresh` (3-party key-share refresh preserving the joint public key).
  - Supports **ECDSA (secp256k1 / cb-DKLs)**, **Ed25519**, and **BIP340**. Monero (`XMR`) uses Monero's native 2-of-3 multisig protocol.
  - `KeyShare` is non-copyable; each holder executes at most one `cb-mpc` protocol session at a time to uphold upstream thread-safety guarantees.
- **Encrypted Local Share Store (`EncryptedStore`)**:
  - AES-256-GCM encryption bound to record ID and tenant / key / epoch / algorithm / holder metadata (AAD).
  - Write-once immutable records (idempotent on identical content, rejected on conflict), published atomically via `fsync` + hard-link + directory `fsync`.
  - Per-directory file lock prevents two holders from sharing a data directory; enforces `0700`/`0600` permissions and rejects symlinks.
  - Storage key is unwrapped at startup via GCP KMS ciphertext using the attached VM identity, held in `mlock`-pinned memory, and zeroized on release. Plaintext key files are not accepted. See [GCP KMS setup](../resources/infra/gcp/README.md).
- **mTLS HTTPS JSON Node (`wallet-mpc-signer`)**:
  - Pins all three holder identities by certificate SPKI SHA-256 and enforces explicit client-certificate → tenant/operation authorization.
  - Binds protocol messages to session ID, request digest, sender identity, and sequence number.
  - Persists admitted requests and encrypted results before returning; unfinished sessions across restarts report `INTERRUPTED`, and execution errors report `INDETERMINATE` (never automatically treated as a clean no-signature failure).

## Node HTTP API

| Endpoint | Purpose |
|---|---|
| `POST /v1/sessions` | Admit and execute a DKG (`generate`), 2-of-3 signing (`sign`), or 3-party key-share `refresh` session. |
| `POST /v1/results` | Query durable encrypted session results or status (`INTERRUPTED` / `INDETERMINATE`). |
| `POST /v1/refresh-prepared` | Holder-to-holder refresh preparation fence before atomic epoch cutover. |
| `POST /v1/key-quarantines` | One-way hot-key quarantine on a holder. |
| `POST /v1/messages` | Authenticated peer-to-peer protocol transport between holders. |

## Supported Algorithms & Chain Coverage

| Chain Family | Networks | Signing Scheme |
|---|---|---|
| **EVM & EVM L2** | Ethereum, BNB Smart Chain, Polygon PoS, Arbitrum One, OP Mainnet, Base, Avalanche C-Chain, HyperEVM, Linea, Scroll, Unichain, X Layer, Robinhood Chain | `cb-mpc` ECDSA (secp256k1), including EIP-7702 batches |
| **UTXO** | Bitcoin, Litecoin, Dogecoin, Bitcoin Cash | `cb-mpc` ECDSA (joint single-key P2WPKH / P2PKH / FORKID) |
| **Hyperliquid** | HyperCore | `cb-mpc` ECDSA (EIP-712 user actions) |
| **TRON** | TRON (TRX / TRC-20) | `cb-mpc` ECDSA |
| **XRP Ledger** | XRP Ledger (Payment / TrustSet) | `cb-mpc` ECDSA |
| **Ed25519 Chains** | Solana, TON, Aptos, Sui, Cardano, Polkadot (Relay & Asset Hub), NEAR | `cb-mpc` Ed25519 |
| **Monero** | Monero (`XMR`) | Native Monero 2-of-3 multisig protocol |

## Build & Test

### Prerequisites

- Git, CMake, C++17 compiler, Python 3, `curl`, `make`, and `perl`
- Local PostgreSQL 18 and Anvil (only required for full Java service integration tests)

### 1. Build native dependencies and run C++ / 3-node tests

Downloads, verifies, and builds pinned `cb-mpc` and patched OpenSSL outside the repository, then compiles `mpc-signer` and runs `ctest`:

```bash
bash mpc-signer/build-and-test.sh
```

Optional overrides: `MPC_BUILD_DIR` (default `/tmp/surprising-wallet-mpc-build`), `MPC_BUILD_JOBS` (default `4`), `CBMPC_SOURCE_DIR`, `CBMPC_OPENSSL_ROOT`.

Manual CMake build against pre-built dependencies:

```bash
cmake -S mpc-signer -B /tmp/surprising-wallet-mpc-build \
  -DCBMPC_SOURCE_DIR=/path/to/pinned/cb-mpc \
  -DCBMPC_OPENSSL_ROOT=/path/to/patched/openssl
cmake --build /tmp/surprising-wallet-mpc-build --parallel 4
ctest --test-dir /tmp/surprising-wallet-mpc-build --output-on-failure
```

Pass `-DWALLET_MPC_BUILD_SERVER=OFF` to build and test only the cryptographic engine and encrypted store without the HTTPS server.

### 2. Java client & wallet service integration tests

```bash
# Java MpcClient <-> 3 native holders (TLS 1.3 + SPKI pinning + all 2-of-3 quorums)
bash mpc-signer/test-java-client.sh

# Full wallet-api CustodyAddressService / MpcSigningService <-> 3 native holders + local Anvil + PG18
bash mpc-signer/test-wallet-service.sh
```

### 3. Release packaging & cold backup recovery verification

```bash
# Build verifiable release archive with checksums, manifest, example config, and systemd unit
bash mpc-signer/package-release.sh /absolute/path/surprising-wallet-mpc-release.tar.gz

# Verify full cold backup/restore across PG18, 3 holders, epoch refresh, and Monero wallets
bash resources/scripts/regtest/run-mpc-backup-restore.sh
```

## Java API Configuration (`wallet-api`)

`common.signing.MpcClient` enforces TLS 1.3, CA/hostname verification, and handshake SPKI pinning, and independently verifies every returned signature before acceptance.

| Variable | Description |
|---|---|
| `SW_MPC_CA_FILE` | CA certificate bundle used to verify the three holders. |
| `SW_MPC_CLIENT_CERTIFICATE_FILE` | Client mTLS certificate for `wallet-api`. |
| `SW_MPC_CLIENT_PRIVATE_KEY_FILE` | Client mTLS transport private key (authentication only, not a signing share). |
| `SW_MPC_NODE_{1,2,3}_ID` | Expected SHA-256 SPKI pin for each holder. |
| `SW_MPC_NODE_{1,2,3}_URL` | HTTPS origin of each holder. |
| `SW_MPC_CALL_TIMEOUT` | Per-RPC call timeout (default `5s`). |
| `SW_MPC_OPERATION_TIMEOUT` | End-to-end protocol session timeout (default `30s`). |

Missing MPC configuration fails `wallet-api` startup immediately.

## Related Documentation

- [OPERATIONS.md](OPERATIONS.md) — Production installation, systemd unit, KMS key wrapping, backup/recovery, and incident handling.
- [GCP KMS setup](../resources/infra/gcp/README.md) — VM service account IAM bindings and initial storage-key wrapping.
- [Root README](../README.md) — Overall `surprising-wallet` architecture and supported chains.
