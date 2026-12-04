FROM ghcr.io/golithus/mc:RELEASE.2025-08-13T08-35-41Z@sha256:d0290c0baed823d985da0440ed36e828fe8f81a2e4c8e6487487e5646a153d25 AS client
FROM redis:7-alpine@sha256:ff02b58f971e7d7d156a1267e283fcbbeee91773b6aa36c49dac28ecfe28eadf
COPY --from=client /usr/bin/mc /usr/local/bin/mc
ENTRYPOINT ["/usr/bin/timeout", "-k", "2", "35", "/bin/sh", "-s"]
