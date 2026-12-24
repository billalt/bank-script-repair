"""GitHub Pulls API double backed by the actual refs in a disposable bare Git remote."""

from http.client import HTTPException
import json
from urllib.parse import parse_qs, urlsplit
from unittest.mock import patch

from publisher import git


class MockGitHub:
    def __init__(self, repository, remote, *, lose_create_response=False):
        self.repository = repository
        self.remote = remote
        self.lose_create_response = lose_create_response
        self.pulls = {}
        self.requests = []

    def transport(self):
        return patch("publisher.http.client.HTTPSConnection", self.connect)

    def connect(self, host, timeout):
        assert host == "api.github.com" and timeout == 15
        return self

    def request(self, method, target, body, headers):
        target = urlsplit(target)
        assert target.path == f"/repos/{self.repository}/pulls"
        assert headers["Authorization"] == "Bearer " + "test_token_" + "x" * 24
        self.requests.append(method)
        if method == "GET":
            query = parse_qs(target.query)
            assert query["state"] == ["all"]
            owner, branch = query["head"][0].split(":", 1)
            assert owner == self.repository.split("/")[0]
            self.status, self.value = 200, [self.pulls[branch]] if branch in self.pulls else []
            return
        assert method == "POST"
        request = json.loads(body)
        branch, base = request["head"], request["base"]
        assert branch not in self.pulls and request["maintainer_can_modify"] is False
        repo = {"full_name": self.repository}
        self.value = {"head": {**self.ref(branch), "repo": repo}, "base": {**self.ref(base), "repo": repo},
                      "body": request["body"],
                      "html_url": f"https://github.com/{self.repository}/pull/{len(self.pulls) + 1}"}
        self.pulls[branch] = self.value
        self.status = 201

    def ref(self, branch):
        return {"ref": branch, "sha": git(self.remote, "rev-parse", "refs/heads/" + branch).decode().strip()}

    def getresponse(self):
        if self.status == 201 and self.lose_create_response:
            self.lose_create_response = False
            raise HTTPException("Lost synthetic response")
        return self

    def read(self, limit):
        return json.dumps(self.value).encode()[:limit]

    def close(self):
        pass
