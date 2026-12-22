from enum import StrEnum
from threading import Lock


class LayoutVersion(StrEnum):
    V1 = "v1"
    V2 = "v2"
    ACCOUNTS = "accounts"
    TRANSACTIONS = "transactions"


class LayoutManager:
    def __init__(self) -> None:
        self._version = LayoutVersion.V1
        self._lock = Lock()

    def current_version(self) -> LayoutVersion:
        with self._lock:
            return self._version

    def set_version(self, version: LayoutVersion) -> LayoutVersion:
        with self._lock:
            self._version = LayoutVersion(version)
            return self._version
