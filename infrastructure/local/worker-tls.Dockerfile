ARG BASE_IMAGE
FROM ${BASE_IMAGE}
COPY --chmod=644 ca.crt /opt/ngwi/local-ca.crt
ENV NODE_EXTRA_CA_CERTS=/opt/ngwi/local-ca.crt
