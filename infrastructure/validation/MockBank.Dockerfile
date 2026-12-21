FROM python:3.12-slim
COPY --from=ghcr.io/astral-sh/uv:0.12.12 /uv /bin/uv
WORKDIR /bank
COPY mock-bank/pyproject.toml mock-bank/uv.lock /bank/
RUN uv sync --locked --no-dev --no-install-project --no-python-downloads
ENV PATH=/bank/.venv/bin:$PATH
COPY mock-bank/app /bank/app
COPY infrastructure/validation/bank.py infrastructure/validation/accounts_bank.py /bank/
# Managed image contexts are extracted with a private umask. The sandbox runs
# as nobody, so make the synthetic app code traversable/readable before dropping
# privileges; the container remains read-only at runtime.
RUN chmod -R a+rX /bank
USER 65534:65534
ENTRYPOINT ["python", "-B", "/bank/bank.py"]
