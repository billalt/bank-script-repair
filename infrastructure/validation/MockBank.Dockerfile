FROM python:3.12-slim
COPY --from=ghcr.io/astral-sh/uv:0.12.12 /uv /bin/uv
WORKDIR /bank
COPY mock-bank/pyproject.toml mock-bank/uv.lock /bank/
RUN uv sync --locked --no-dev --no-install-project --no-python-downloads
ENV PATH=/bank/.venv/bin:$PATH
COPY mock-bank/app /bank/app
# The accounts contract verifies this historical file byte for byte.
COPY infrastructure/validation/legacy_layout_manager.py /bank/app/layout_manager.py
COPY infrastructure/validation/bank.py infrastructure/validation/accounts_bank.py infrastructure/validation/transactions_bank.py /bank/
# Managed image contexts are extracted with a private umask. The sandbox runs
# as nobody, so make the synthetic app code traversable/readable before dropping
# privileges; the container remains read-only at runtime.
RUN chmod -R a+rX /bank
USER 65534:65534
ENTRYPOINT ["python", "-B", "/bank/bank.py"]
