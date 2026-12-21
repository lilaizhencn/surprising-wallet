# syntax=docker/dockerfile:1

FROM debian:bookworm-slim AS builder

ARG CBMPC_REVISION=08420400664f55b9f66ff98166db7fd9a4ebf015
ARG OPENSSL_VERSION=4.0.3
ARG OPENSSL_SHA256=325b5c806167c13b40b1ffeadfe0248197c00eccc4cf123ec1e28d2d2fd216d9
ARG BUILD_JOBS=4

RUN apt-get update && apt-get install -y --no-install-recommends \
      build-essential \
      ca-certificates \
      cmake \
      curl \
      git \
      perl \
      python3 \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /build

# 1. Fetch pinned cb-mpc source
RUN mkdir -p /build/deps/cb-mpc \
    && git init /build/deps/cb-mpc \
    && git -C /build/deps/cb-mpc remote add origin https://github.com/coinbase/cb-mpc.git \
    && git -C /build/deps/cb-mpc fetch --depth=1 origin "${CBMPC_REVISION}" \
    && GIT_LFS_SKIP_SMUDGE=1 git -C /build/deps/cb-mpc checkout --detach "${CBMPC_REVISION}" \
    && test "$(git -C /build/deps/cb-mpc rev-parse HEAD)" = "${CBMPC_REVISION}"

# 2. Download, verify SHA256, patch curve25519 visibility, and build OpenSSL 4.0.3
RUN curl --fail --location --retry 3 \
      "https://github.com/openssl/openssl/releases/download/openssl-${OPENSSL_VERSION}/openssl-${OPENSSL_VERSION}.tar.gz" \
      --output "/build/deps/openssl-${OPENSSL_VERSION}.tar.gz" \
    && echo "${OPENSSL_SHA256}  /build/deps/openssl-${OPENSSL_VERSION}.tar.gz" | sha256sum -c - \
    && tar -xzf "/build/deps/openssl-${OPENSSL_VERSION}.tar.gz" -C /build/deps \
    && python3 -c "import pathlib, re; p = pathlib.Path('/build/deps/openssl-${OPENSSL_VERSION}/crypto/ec/curve25519.c'); p.write_text(re.sub(r'^static', '', p.read_text(), flags=re.MULTILINE))" \
    && cd "/build/deps/openssl-${OPENSSL_VERSION}" \
    && ./Configure no-shared no-tests no-apps no-comp no-legacy \
         --prefix=/build/deps/openssl-install --libdir=lib \
    && make -j"${BUILD_JOBS}" \
    && make install_sw \
    && rm -rf "/build/deps/openssl-${OPENSSL_VERSION}" "/build/deps/openssl-${OPENSSL_VERSION}.tar.gz"

# 3. Copy mpc-signer sources and build wallet-mpc-signer
COPY CMakeLists.txt /build/src/
COPY include /build/src/include
COPY src /build/src/src
COPY config /build/src/config
COPY systemd /build/src/systemd
COPY tests /build/src/tests

RUN cmake -S /build/src -B /build/out \
      -DCMAKE_BUILD_TYPE=RelWithDebInfo \
      -DCBMPC_SOURCE_DIR=/build/deps/cb-mpc \
      -DCBMPC_OPENSSL_ROOT=/build/deps/openssl-install \
    && cmake --build /build/out --target wallet-mpc-signer --parallel "${BUILD_JOBS}" \
    && cmake --install /build/out --component Runtime --prefix /opt/wallet-mpc

FROM debian:bookworm-slim AS runtime

RUN apt-get update && apt-get install -y --no-install-recommends \
      ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 wallet-mpc \
    && useradd --uid 10001 --gid 10001 --home-dir /var/lib/surprising-wallet-mpc --shell /usr/sbin/nologin wallet-mpc \
    && install -d -o wallet-mpc -g wallet-mpc -m 0700 /etc/surprising-wallet-mpc /var/lib/surprising-wallet-mpc /var/lib/surprising-wallet-mpc/store

COPY --from=builder /opt/wallet-mpc/bin/wallet-mpc-signer /usr/local/bin/wallet-mpc-signer
COPY --from=builder /build/src/config/node.example.json /etc/surprising-wallet-mpc/node.example.json

USER wallet-mpc
WORKDIR /var/lib/surprising-wallet-mpc

EXPOSE 8443

ENTRYPOINT ["/usr/local/bin/wallet-mpc-signer"]
CMD ["/etc/surprising-wallet-mpc/node.json"]
