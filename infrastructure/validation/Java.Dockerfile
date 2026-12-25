ARG WORKER_IMAGE=bank-connectivity-worker:base
FROM ${WORKER_IMAGE}
USER root
ENV JAVA_HOME=/opt/jdk21 PATH=/opt/jdk21/bin:$PATH
WORKDIR /seed
COPY . /seed/
RUN mvn -B -ntp -Dmaven.repo.local=/opt/c12-m2 -pl bank-scripts/mock-bank-v1 -am -Pmock-bank-it -Dtest=MockBankV1MainTest -Dsurefire.failIfNoSpecifiedTests=false install && \
    mvn -B -ntp -Dmaven.repo.local=/opt/c12-m2 -pl bank-scripts/mock-bank-v1 \
      org.apache.maven.plugins:maven-dependency-plugin:3.10.0:copy-dependencies \
      -DincludeScope=runtime -DoutputDirectory=/opt/c12-libs && rm -rf /seed
WORKDIR /tmp
USER 1001:1001
