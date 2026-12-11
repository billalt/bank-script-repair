FROM postgres:17-alpine@sha256:f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73
RUN apk add --no-cache --virtual .vector-build build-base git \
    && git clone --depth 1 --branch v0.8.2 https://github.com/pgvector/pgvector.git /tmp/pgvector \
    && test "$(git -C /tmp/pgvector rev-parse HEAD)" = cab9da72c04353f143bb06b42ab70a403daac64a \
    && make -C /tmp/pgvector OPTFLAGS="" with_llvm=no install \
    && rm -r /tmp/pgvector \
    && apk del .vector-build
