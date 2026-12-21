# MPC Signer (`mpc-signer`)

**English** | [简体中文](README_CN.md)

Independent native 2-of-3 threshold signing service for `surprising-wallet`.

Each of the three signing holders runs as an isolated C++ daemon (`wallet-mpc-signer`) with its own encrypted share directory, GCP KMS-wrapped storage key, and mTLS certificate identity. `wallet-api` and `wallet-approval` never hold private keys or key shares.

For production operations, key-share backup, cold recovery, and indeterminate-transaction procedures, see [OPERATIONS.md](OPERATIONS.md).

## Directory Layout

```text
mpc-signer/
├── CMakeLists.txt       # Native C++17 build definition
├── Dockerfile           # Multi-stage container build (pinned cb-mpc + OpenSSL 4.0.3)
├── README.md            # Build, test, verify, deploy, and run guide
├── OPERATIONS.md        # Production ops, KMS key wrapping, backup & cold recovery
├── include/             # Public headers (engine, store, kms, authorization, monero)
├── src/                 # Native implementation & mTLS HTTPS server
├── config/              # Example holder node configuration (node.example.json)
├── systemd/             # Linux systemd unit template
├── scripts/             # Build, test, integration, and release packaging scripts
└── tests/               # C++ unit tests & Python 3-node integration fixtures
```

## Architecture & Security Boundaries

- **2-of-3 Threshold Cryptography (`wallet_mpc_engine`)**:
  - Built on pinned [cb-mpc v0.3.0](https://github.com/coinbase/cb-mpc/releases/tag/v0.3.0) (`08420400664f55b9f66ff98166db7fd9a4ebf015`) with its required patched OpenSSL 4.0.3 (`libssl.a` / `libcrypto.a`, never silently substituted with system `libcrypto`).
  - Uses only public `include/cbmpc/api` interfaces: `generate` (3-party DKG), `public_key` (joint public key), `sign` (any 2-of-3 quorum), and `refresh` (3-party key-share refresh preserving the joint public key).
  - Supports **ECDSA (secp256k1 / cb-DKLs)**, **Ed25519**, and **BIP340**. Monero (`XMR`) uses Monero's native 2-of-3 multisig protocol.
  - Each holder executes at most one `cb-mpc` protocol session at a time to uphold upstream thread-safety guarantees.
- **Encrypted Local Share Store (`EncryptedStore`)**:
  - AES-256-GCM encryption bound to record ID and tenant / key / epoch / algorithm / holder metadata (AAD).
  - Write-once immutable records published atomically via `fsync` + hard-link + directory `fsync`; enforces `0700`/`0600` permissions, per-directory file locks, and rejects symlinks.
  - Storage key is unwrapped at startup via GCP KMS ciphertext using the attached VM identity, held in `mlock`-pinned memory, and zeroized on release. Plaintext key files are not accepted. See [GCP KMS setup](../resources/infra/gcp/README.md).
- **mTLS HTTPS JSON Node (`wallet-mpc-signer`)**:
  - Pins all three holder identities by certificate SPKI SHA-256 and enforces explicit client-certificate → tenant/operation authorization.
  - Persists admitted requests and encrypted results before returning; unfinished sessions across restarts report `INTERRUPTED`, and execution errors report `INDETERMINATE`.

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

---

## 1. Build

### Option A: Docker Image (Recommended)

The multi-stage [Dockerfile](Dockerfile) downloads and verifies pinned `cb-mpc` + patched OpenSSL 4.0.3, builds `wallet-mpc-signer`, and packages only the compiled binary into a minimal `debian:bookworm-slim` runtime image:

```bash
docker build -t surprising-wallet-mpc:latest mpc-signer
```

Optional build args:

```bash
docker build --build-arg BUILD_JOBS=8 -t surprising-wallet-mpc:latest mpc-signer
```

### Option B: Native Local Build

Requires Git, CMake, C++17 compiler, Python 3, `curl`, `make`, and `perl`.

```bash
bash mpc-signer/scripts/build-and-test.sh
```

Overrides: `MPC_BUILD_DIR` (default `/tmp/surprising-wallet-mpc-build`), `MPC_BUILD_JOBS` (default `4`), `CBMPC_SOURCE_DIR`, `CBMPC_OPENSSL_ROOT`.

Manual CMake build against pre-built dependencies:

```bash
cmake -S mpc-signer -B /tmp/surprising-wallet-mpc-build \
  -DCBMPC_SOURCE_DIR=/path/to/pinned/cb-mpc \
  -DCBMPC_OPENSSL_ROOT=/path/to/patched/openssl
cmake --build /tmp/surprising-wallet-mpc-build --parallel 4
```

Pass `-DWALLET_MPC_BUILD_SERVER=OFF` to build only the cryptographic engine and encrypted store without the HTTPS server.

---

## 2. Test & Verify

### Native C++ & 3-Node Protocol Tests

Runs cryptographic engine tests (all 2-of-3 quorums across ECDSA / Ed25519 / BIP340, refresh, tamper rejection), encrypted store tests, KMS tests, and live 3-process mTLS node tests:

```bash
bash mpc-signer/scripts/build-and-test.sh
# Or re-run tests on an existing build directory:
ctest --test-dir /tmp/surprising-wallet-mpc-build --output-on-failure
```

### Java Client Integration Verification

Builds `common` / `chain-sdks` and verifies `MpcClient` (TLS 1.3, SPKI pinning, all 2-of-3 quorums) against 3 live native holders:

```bash
bash mpc-signer/scripts/test-java-client.sh
```

### Full Wallet Service Integration Verification

Requires local PostgreSQL 18 and Anvil. Creates an isolated temporary test database, runs 3 live native holders, and verifies `CustodyAddressService`, `MpcSigningService`, EVM broadcasts, and indeterminate-session recovery:

```bash
bash mpc-signer/scripts/test-wallet-service.sh
```

### Cold Backup & Recovery Verification

Verifies full cold backup/restore across PG18, 3 holders, epoch refresh, and Monero native multisig wallets:

```bash
bash resources/scripts/regtest/run-mpc-backup-restore.sh
```

---

## 3. Deploy & Run

Each of the three holders must run on an **isolated host / fault domain** with its own:
1. Configuration file (`node.json`, based on [config/node.example.json](config/node.example.json))
2. mTLS certificate & private key (`node.pem`, `node.key`, `ca.pem`)
3. Persistent encrypted share directory (`store/`, permissions `0700`, owned by uid `10001` in Docker or `wallet-mpc` on host)
4. GCP KMS decryption permission for its own wrapped storage key (`storageKey.kmsKeyName` + `storageKey.wrappedKey`)

### Option A: Start with Docker

Mount the holder's config/certificates read-only and share directory read-write. Set `--ulimit memlock=65536:65536` so `wallet-mpc-signer` can lock the unwrapped storage key in memory (`mlock`):

```bash
# Prepare host directories owned by container user wallet-mpc (uid/gid 10001)
sudo install -d -o 10001 -g 10001 -m 0700 /etc/surprising-wallet-mpc /var/lib/surprising-wallet-mpc/store
# Place node.json, node.pem, node.key (0600), and ca.pem under /etc/surprising-wallet-mpc/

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

Check container startup logs:

```bash
docker logs -f wallet-mpc-holder-1
```

> Note: Set `"bindHost": "0.0.0.0"` inside `node.json` when running inside Docker so the published port `8443` is reachable from peers and `wallet-api`.

### Option B: Native Linux Release & systemd

Package a verifiable release archive (binary, SHA-256 checksums, dependency manifest, example config, and systemd unit):

```bash
MPC_BUILD_DIR=/tmp/surprising-wallet-mpc-build \
  bash mpc-signer/scripts/package-release.sh /absolute/path/surprising-wallet-mpc-release.tar.gz
```

Then install on each holder host using [systemd/surprising-wallet-mpc.service](systemd/surprising-wallet-mpc.service) following [OPERATIONS.md](OPERATIONS.md):

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now surprising-wallet-mpc.service
sudo journalctl -u surprising-wallet-mpc.service -f
```

---

## 4. Java `wallet-api` Integration

Configure `wallet-api` with its client mTLS transport identity and the three holders' pinned SPKI identities:

| Variable | Description |
|---|---|
| `SW_MPC_CA_FILE` | CA certificate bundle used to verify the three holders. |
| `SW_MPC_CLIENT_CERTIFICATE_FILE` | Client mTLS certificate for `wallet-api`. |
| `SW_MPC_CLIENT_PRIVATE_KEY_FILE` | Client mTLS transport private key (authentication only, not a signing share). |
| `SW_MPC_NODE_{1,2,3}_ID` | Expected SHA-256 SPKI pin for each holder. |
| `SW_MPC_NODE_{1,2,3}_URL` | HTTPS origin of each holder (e.g. `https://node1.internal:8443`). |
| `SW_MPC_CALL_TIMEOUT` | Per-RPC call timeout (default `5s`). |
| `SW_MPC_OPERATION_TIMEOUT` | End-to-end protocol session timeout (default `30s`). |

Missing MPC configuration fails `wallet-api` startup immediately.

## Related Documentation

- [OPERATIONS.md](OPERATIONS.md) — Production installation, KMS key wrapping, backup/recovery, and incident handling.
- [GCP KMS setup](../resources/infra/gcp/README.md) — VM service account IAM bindings and initial storage-key wrapping.
- [Root README](../README.md) — Overall `surprising-wallet` architecture and supported chains.
