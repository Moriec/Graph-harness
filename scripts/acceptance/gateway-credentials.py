"""Check the real packaged service rejects an absent or reused gateway credential."""
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import time

jar = Path(sys.argv[1]).resolve()
with tempfile.TemporaryDirectory() as directory:
    owner = secrets.token_urlsafe(32)
    for mode in ("missing", "same", "dedicated"):
        clean = {k: v for k, v in os.environ.items()
                 if not k.startswith("HARNESS_") and k != "SPRING_APPLICATION_JSON"}
        env = {**clean, "HARNESS_API_TOKEN": owner, "HARNESS_KERNEL_DB_FILE": str(Path(directory) / "kernel.sqlite"),
               "SERVER_PORT": "0", "SERVER_ADDRESS": "127.0.0.1",
               "HARNESS_TURN_GATEWAY_URL": "http://127.0.0.1:1"}
        if mode != "missing":
            env["HARNESS_TURN_GATEWAY_TOKEN"] = owner if mode == "same" else secrets.token_urlsafe(32)
        log = Path(directory) / (mode + ".log")
        with log.open("wb") as stream:
            process = subprocess.Popen(["java", "-jar", str(jar)], env=env, stdout=stream, stderr=subprocess.STDOUT)
        try:
            until = time.monotonic() + 30
            while process.poll() is None and "HARNESS_READY " not in log.read_text() and time.monotonic()<until:
                time.sleep(.1)
            ready = "HARNESS_READY " in log.read_text()
            if mode == "dedicated":
                assert ready, "Service did not start with a dedicated credential"
            else:
                assert not ready and process.poll() not in (None, 0), "Service accepted the " + mode + " credential"
            print("PASS", mode)
        finally:
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=15)
