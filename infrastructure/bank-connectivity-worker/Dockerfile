FROM docker.io/library/amazoncorretto@sha256:edb6b3e12b360c67d9bd8ec8b4106ce9285603e0f436e58b74da1fa32da5a378 AS jdk
RUN mkdir /export && cp -aL "$JAVA_HOME"/. /export/

FROM mcr.microsoft.com/playwright/java@sha256:3cbef0eaf6c98292b2b209817bad5f2da150cdff7df8eea56c2001a4c716fcd9
COPY --from=jdk /export /opt/jdk21
COPY lib/ /opt/bcr/lib/
COPY bank-connectivity-worker.jar /opt/bcr/lib/bank-connectivity-worker.jar
RUN set -eu; test "$(uname -m)" = aarch64; \
    test "$(id -u pwuser):$(id -g pwuser)" = 1001:1001; \
    browser="$(find /ms-playwright -path '*/chromium_headless_shell-1255/*' -type f -name chrome-headless-shell -print -quit)"; \
    test -n "$browser"; ln -s "$browser" /opt/bcr/chromium
ENV JAVA_HOME=/opt/jdk21 HOME=/tmp XDG_CONFIG_HOME=/tmp/.config XDG_CACHE_HOME=/tmp/.cache
USER 1001:1001
ENTRYPOINT ["/opt/jdk21/bin/java", "-cp", "/opt/bcr/lib/*", "local.bankscriptrepair.bcr.worker.ContainerRelay", "/opt/bcr/chromium"]
