"""Exercise the packaged kernel twice with a private temporary SQLite file."""
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import time
from urllib.request import Request, urlopen

JAR = Path(sys.argv[1]).resolve()
TOKEN = secrets.token_urlsafe(32)
COMPACT = "--compact" in sys.argv[2:]


def request(base, method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = Request(base + "/api/v1/kernel" + path, method=method, data=data,
                  headers={"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"})
    with urlopen(req, timeout=10) as response:
        return json.load(response)


def start(directory, log_path):
    env = {**os.environ, "HARNESS_KERNEL_DB_FILE": str(directory / "kernel.sqlite"),
           "HARNESS_API_TOKEN": TOKEN, "HARNESS_DEMO_TURNS": "true", "SERVER_PORT": "0",
           "SERVER_ADDRESS": "127.0.0.1"}
    if COMPACT:
        env["HARNESS_CONTEXT_BYTES"] = "3600"
    with log_path.open("w") as log:
        process = subprocess.Popen(["java", "-jar", str(JAR)], env=env, stdout=log, stderr=subprocess.STDOUT)
    try:
        until = time.monotonic() + 30
        while time.monotonic() < until and process.poll() is None:
            for line in log_path.read_text().splitlines():
                if line.startswith("HARNESS_READY "):
                    return process, "http://127.0.0.1:" + str(int(line.split()[1]))
            time.sleep(.05)
        raise RuntimeError("Kernel did not start")
    except BaseException:
        stop(process)
        raise


def stop(process):
    process.terminate()
    try:
        process.wait(timeout=12)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()


with tempfile.TemporaryDirectory() as tmp:
    directory = Path(tmp)
    process, base = start(directory, directory / "first.log")
    try:
        personal = request(base, "POST", "/personal")
        project = "/projects/" + personal["id"]
        graph = request(base, "GET", project + "/snapshot")["graph"]
        graph["agents"][0].update(route={"connectionId": "fixture", "model": "demo"},
                                 permissions=["list_peers", "read_goal"])
        request(base, "PUT", project + "/graph", dict(commandId="config", expectedRevision=graph["revision"],
                entryAgentId=graph["entryAgentId"], agents=graph["agents"], links=[]))
        turns = project + "/sessions/" + personal["personalSessionId"] + "/turns"
        command = {"commandId": "first", "text": "Проверь доступных коллег и верни цель"}
        result = request(base, "POST", turns, command)
        assert result["state"] == "completed" and len(result["trace"]) == 2, result
        history = request(base, "GET", turns + "/history")
        assert [m["role"] for m in history] == ["user", "assistant", "tool", "tool", "assistant"]
        assert [t["callId"] for t in history[1]["toolCalls"]] == [m["callId"] for m in history[2:4]]
        if COMPACT:
            messages = turns.removesuffix("/turns") + "/messages"
            for index in range(24):
                request(base, "POST", messages, {"commandId": f"sample-{index}", "role": "user",
                        "text": "Decision: keep artifacts/report.md" if index == 0 else str(index) + "x" * 250})
            history = request(base, "GET", turns + "/history")
    finally:
        stop(process)
    process, base = start(directory, directory / "second.log")
    try:
        assert request(base, "POST", "/personal") == personal
        assert request(base, "POST", turns, command) == result
        assert request(base, "GET", turns + "/history") == history
        if COMPACT:
            followup = {"commandId":"followup", "text":"Current criterion: ten milliseconds"}
            result = request(base, "POST", turns, followup)
            assert result["state"] == "completed" and followup["text"] in result["text"], result
            events = request(base, "GET", project + "/events")["events"]
            compacted = [e["data"] for e in events if e["type"] == "session.context_compacted"]
            assert compacted and all(e["requestBytes"] <= 3600 for e in compacted)
            print("PASS: restarted JVM, 24 extra messages retained, compacted gateway requests", [e["requestBytes"] for e in compacted])
        print("PASS: 2 gateway turns, 2 correlated tool results, same session and outcome after JVM restart")
    finally:
        stop(process)
