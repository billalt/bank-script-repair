FROM python:3.12-slim
COPY --from=ghcr.io/astral-sh/uv:0.12.12 /uv /bin/uv
WORKDIR /bank
COPY mock-bank/pyproject.toml mock-bank/uv.lock /bank/
RUN uv sync --locked --no-dev --no-install-project --no-python-downloads
ENV PATH=/bank/.venv/bin:$PATH
COPY mock-bank/app /bank/app
COPY infrastructure/validation/bank.py /bank/bank.py
USER 65534:65534
ENTRYPOINT ["python", "-B", "/bank/bank.py"]
