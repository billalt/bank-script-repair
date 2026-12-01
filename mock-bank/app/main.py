from fastapi import FastAPI

app = FastAPI(openapi_url=None)


@app.get("/health")
async def health() -> dict[str, str]:
    return {"status": "UP", "service": "mock-bank"}
