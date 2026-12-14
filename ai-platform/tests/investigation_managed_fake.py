"""Real HTTP/PostgreSQL workflow with a fake model interpreting unlabeled fixture receipts."""

import asyncio
import json
import os

from repair_worker.investigation import InvestigationApi, investigate_once
from repair_worker.provider import Reply


def source_files(overview):
    fields = overview.get("sourceFileFields")
    rows = overview.get("sourceFiles", [])
    return [dict(zip(fields, row, strict=True)) for row in rows] if fields else rows


class FixtureModel:
    def __init__(self):
        self.calls = []

    async def complete(self, model, system, data, schema, output_cap):
        envelope = json.loads(data)
        history = envelope["untrustedToolHistory"]
        overview = envelope["evidenceOverview"]
        files = source_files(overview)
        evidence = {turn["choice"]["tool"]: turn["receipt"] for turn in history}
        assert overview["incident"]["classification"]["category"] == "UNKNOWN"
        if "OBSERVATIONS" not in evidence:
            tool, args = "OBSERVATIONS", {}
        elif "RUN_EVIDENCE" not in evidence:
            assert evidence["OBSERVATIONS"]["data"]["observations"][0]["status"] == "METADATA_MATCHED"
            tool, args = "RUN_EVIDENCE", {"offset": 0}
        elif "SNAPSHOT" not in evidence:
            assert evidence["RUN_EVIDENCE"]["data"]["coverage"] == "BEST_EFFORT"
            assert evidence["RUN_EVIDENCE"]["data"]["failureKind"] == "BANK_SCRIPT"
            assert evidence["RUN_EVIDENCE"]["data"]["failureFrames"] == [{"site": "SCRIPT_ENTRY", "line": 2}]
            tool, args = "SNAPSHOT", {"id": "run-0", "offset": 0}
        elif "READ_SOURCE" not in evidence:
            assert "replacement-form" in evidence["SNAPSHOT"]["data"]["sanitizedHtml"]
            file = next(entry for entry in files if not entry["sdk"])
            frame = overview["runSignals"][0]["failureFrames"][0]
            tool, args = "READ_SOURCE", {"file": file["id"], "first": frame["line"], "lineCount": 1}
        elif "READ_SDK" not in evidence:
            assert "previous-form" in evidence["READ_SOURCE"]["data"]["lines"][0]
            file = next(entry for entry in files if entry["sdk"])
            tool, args = "READ_SDK", {"file": file["id"], "first": 1, "lineCount": 1}
        elif "REQUEST_EVIDENCE" not in evidence:
            assert "interface BankScript" in evidence["READ_SDK"]["data"]["lines"][0]
            tool, args = "REQUEST_EVIDENCE", {"kind": "BEHAVIORAL_ORACLE",
                                                "question": "Can an authorized fixture verify the expected form behavior?"}
        else:
            assert evidence["REQUEST_EVIDENCE"]["status"] == "REQUESTED"
            observed = [evidence["SNAPSHOT"]["id"], evidence["READ_SOURCE"]["id"]]
            ref = dict(evidence=evidence["READ_SOURCE"]["id"], **evidence["READ_SOURCE"]["data"]["range"])
            tool, args = "SUBMIT_FINDINGS", {
                "disposition": "FINDINGS",
                "facts": [{"statement": "The observed form identifier differs from the expected form locator.",
                           "evidence": observed}],
                "hypotheses": [{"cause": "An identifier change in the form can prevent the Java lookup.",
                                "impact": "Login may stop before submitting the form.", "evidence": observed,
                                "counterEvidence": [], "source": [ref]}],
                "unresolved": ["The authorized fixture still needs to confirm the post-submit behavior."],
                "plan": [{"change": "Align the reviewed form locator with the verified form identity.",
                          "test": "Verify login reaches the expected post-submit state.", "source": [ref]}],
            }
        self.calls.append(tool)
        return Reply("SUCCESS", json.dumps({"action": {"tool": tool, "arguments": args}}),
                     input_tokens=100, output_tokens=100)


async def main():
    assert not os.environ.get("OPENAI_API_KEY")
    api = InvestigationApi(os.environ["INCIDENT_INVESTIGATION_URL"], os.environ["INCIDENT_INVESTIGATION_WORKER_TOKEN"])
    try:
        model = FixtureModel()
        result = await investigate_once(api, model)
        assert result["turns"][0]["action"]["tool"] == "INCIDENT"
        assert result["turns"][-1]["receipt"]["status"] == "OK"
        assert len(model.calls) == 7 and model.calls[0] == "OBSERVATIONS"
    finally:
        await api.close()


if __name__ == "__main__":
    asyncio.run(main())
