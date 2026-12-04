"""Own a single host service and accept stop requests over a private socket."""
import json
import os
from pathlib import Path
import socket
import subprocess
import sys


def serve(name, descriptor):
    spec = json.loads(Path(f"{name}.launch").read_text())
    address = Path(f"{name}.sock")
    with os.fdopen(descriptor, "a"):
        os.set_inheritable(descriptor, False)
        address.unlink(missing_ok=True)
        with socket.socket(socket.AF_UNIX) as server:
            server.bind(str(address))
            server.listen(2)
            server.settimeout(0.5)
            try:
                child = subprocess.Popen(spec["command"], cwd=spec["cwd"],
                                         env=dict(os.environ, **spec["environment"]),
                                         stdin=subprocess.DEVNULL)
                try:
                    while child.poll() is None:
                        try:
                            client, _ = server.accept()
                        except socket.timeout:
                            continue
                        with client:
                            client.settimeout(1)
                            try:
                                with client.makefile("rb") as stream:
                                    request = stream.readline(256).decode().strip()
                                if request == "status":
                                    client.sendall((spec["identity"] + "\n").encode())
                                elif request == "stop " + spec["identity"]:
                                    break
                            except (OSError, UnicodeError):
                                continue
                finally:
                    # As the child's sole reaper, this helper owns the live child or its
                    # unreaped exit status when it signals it.
                    if child.poll() is None:
                        child.terminate()
                        try:
                            child.wait(timeout=15)
                        except subprocess.TimeoutExpired:
                            child.kill()
                            child.wait(timeout=5)
            finally:
                address.unlink(missing_ok=True)


if __name__ == "__main__":
    os.umask(0o077)
    serve(sys.argv[1], int(sys.argv[2]))
