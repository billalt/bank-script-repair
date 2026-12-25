"""Small loopback client for the C13 review API."""

import argparse
import http.client
import json
import os
from pathlib import Path
import re
import uuid


class ApiError(Exception):
    def __init__(self, status):
        self.status = status
        super().__init__(f"Review API status {status}")

    @property
    def retryable(self):
        return self.status in (408, 429) or 500 <= self.status <= 599


class Client:
    def __init__(self, port, token):
        if not re.fullmatch(r"[A-Za-z0-9_-]{32,256}", token):
            raise ValueError("Invalid review credential")
        self.port, self.token = port, token

    def call(self, path="", *, method="GET", data=None, binary=False):
        traces = {}
        if os.environ.get("C19_ENDPOINT"):
            from repair_worker import telemetry
            traces = telemetry.headers()
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        try:
            connection.request(method, "/internal/v1/review" + ("/" + path if path else ""),
                               body=None if data is None else json.dumps(data),
                               headers={"Authorization": "Bearer " + self.token, "Content-Type": "application/json", **traces})
            response = connection.getresponse()
            if response.status == 204:
                return None
            if response.status != 200:
                raise ApiError(response.status)
            raw = response.read(400001)
            if len(raw) > 400000:
                raise ApiError(413)
            return raw if binary else json.loads(raw)
        except (OSError, http.client.HTTPException) as error:
            raise ApiError(503) from error
        finally:
            connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8083)
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("list")
    for action in ("show", "download", "revalidate", "approve", "reject", "retry"):
        child = sub.add_parser(action)
        child.add_argument("job", type=uuid.UUID)
        if action == "download":
            child.add_argument("output", type=Path)
        if action in ("revalidate", "approve", "reject"):
            child.add_argument("--run", type=uuid.UUID, required=True)
            child.add_argument("--candidate-hash", required=True)
        if action == "revalidate":
            child.add_argument("--request", type=uuid.UUID, default=None)
        if action in ("approve", "reject"):
            child.add_argument("--comment")
    args = parser.parse_args()
    api = Client(args.port, os.environ["INCIDENT_REVIEWER_TOKEN"])
    if args.action == "list":
        result = api.call()
    else:
        job = str(args.job)
        if args.action == "download":
            with args.output.open("xb") as output:
                output.write(api.call(job + "/patch", binary=True))
            return
        if args.action in ("revalidate", "approve", "reject"):
            binding = {"candidateHash": args.candidate_hash, "run": str(args.run)}
        if args.action == "revalidate":
            result = api.call(job + "/revalidate", method="POST",
                              data={**binding, "request": str(args.request or uuid.uuid4())})
        elif args.action in ("approve", "reject"):
            result = api.call(job + "/decision", method="POST",
                              data={**binding, "decision": args.action.upper(), "comment": args.comment})
        elif args.action == "retry":
            result = api.call(job + "/publication/retry", method="POST")
        else:
            result = api.call(job)
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
