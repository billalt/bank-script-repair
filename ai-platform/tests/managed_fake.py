"""Invoked by IncidentIT against an isolated, authenticated real Incident Manager."""
import asyncio
import os

from repair_worker.worker import Api, ApiFailure, build_workflow, run_claim
from test_workflow import ASSESSMENT, SUGGESTION, FakeProvider


async def main():
    phase = os.environ["COMPONENT11_TEST_PHASE"]

    class StopBeforePublication(Api):
        async def call(self, action, claim=None, data=None):
            if action == "publish":
                raise ApiFailure(409)
            return await super().call(action, claim, data)

    transport = StopBeforePublication if phase == "prepare" else Api
    api = transport(os.environ["INCIDENT_REPAIR_URL"], os.environ["INCIDENT_REPAIR_TOKEN"])
    try:
        claim = await api.call("claim")
        assert claim is not None
        if phase == "prepare":
            provider = FakeProvider([ASSESSMENT, SUGGESTION])
            try:
                await run_claim(build_workflow(api, provider), api, claim, "gpt-5.4-mini")
            except ApiFailure as error:
                assert error.status == 409
            else:
                raise AssertionError("Expected simulated stop")
            assert len(provider.calls) == 2
            return
        provider = FakeProvider([])
        await run_claim(build_workflow(api, provider), api, claim, "gpt-5.4-mini")
        assert not provider.calls
        first = await api.call("publish", claim)
        assert first == await api.call("publish", claim)
        assert await api.call("claim") is None
    finally:
        await api.close()


if __name__ == "__main__":
    asyncio.run(main())
