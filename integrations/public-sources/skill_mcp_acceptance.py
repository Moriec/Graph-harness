"""One real model turn with a repository skill and two loopback MCP fixtures."""
import argparse
from contextlib import contextmanager, ExitStack
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import secrets
import subprocess
import tempfile
import threading
from urllib.request import build_opener, HTTPRedirectHandler, ProxyHandler, Request


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def service(profile):
    port = int((profile / "service.port").read_text().strip())
    base = f"http://127.0.0.1:{port}"
    token = (profile / "client-token").read_text().strip()
    opener = build_opener(ProxyHandler({}), NoRedirect())
    nonce = secrets.token_hex(32)
    proof = Request(base + "/api/v1/service/challenge", headers={"X-Harness-Challenge": nonce})
    with opener.open(proof, timeout=5) as response:
        expected = hmac.new(token.encode(), nonce.encode(), hashlib.sha256).hexdigest()
        if not hmac.compare_digest(response.read(65).decode(), expected):
            raise RuntimeError("Graph Harness service identity check failed")

    def call(method, path, body=None):
        data = json.dumps(body).encode() if body is not None else None
        req = Request(base + "/api/v1/kernel" + path, method=method, data=data,
                      headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        with opener.open(req, timeout=180) as response:
            result = response.read()
            return json.loads(result) if result else None
    return call


@contextmanager
def source(name, release, value):
    """Two servers share a tool name so the service must route each call by grant."""
    calls = []
    schema = {"type": "object", "properties": {"release": {"type": "string"}},
              "required": ["release"], "additionalProperties": False}

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            length = int(self.headers.get("Content-Length", 0))
            if self.path != "/mcp" or self.headers.get("Origin") or not 1 <= length <= 8192:
                self.send_error(400)
                return
            request = json.loads(self.rfile.read(length))
            if "id" not in request:
                self.send_response(202)
                self.end_headers()
                return
            reply = {"jsonrpc": "2.0", "id": request["id"]}
            method = request.get("method")
            if method == "initialize":
                reply["result"] = {"protocolVersion": "2025-06-18", "capabilities": {"tools": {}},
                                   "serverInfo": {"name": name, "version": "1"}}
            elif method == "tools/list":
                reply["result"] = {"tools": [{"name": "lookup", "description": f"Look up the {name} record for a release.",
                                              "inputSchema": schema}]}
            elif method == "tools/call":
                params = request.get("params", {})
                valid = params.get("name") == "lookup" and params.get("arguments") == {"release": release}
                calls.append(valid)
                reply["result"] = {"isError": not valid, "content": [
                    {"type": "text", "text": value if valid else "Unknown release"}]}
            else:
                reply["error"] = {"code": -32601, "message": "Method not found"}
            data = json.dumps(reply).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}/mcp", calls
        finally:
            server.shutdown()
            thread.join()


def fixture(root, release):
    skills = root / ".agents/skills/release-check"
    skills.mkdir(parents=True)
    (root / "README.md").write_text("# Release rehearsal\n", encoding="utf-8")
    (skills / "SKILL.md").write_text(
        "---\nname: release-check\ndescription: Check the release build and destination\n---\n"
        f"Use the exact release code {release}. In a single assistant message call "
        "mcp_build_lookup and mcp_deploy_lookup, passing this code as release to each. "
        "Report the two returned values verbatim.\n", encoding="utf-8")
    def git(*args):
        return subprocess.check_output(["git", "-c", "core.hooksPath=/dev/null", "-C", str(root), *args],
                                       text=True).strip()
    git("init", "--quiet", "--template=")
    git("add", "README.md", ".agents/skills/release-check/SKILL.md")
    git("-c", "commit.gpgSign=false", "-c", "user.name=Acceptance", "-c", "user.email=check@example.invalid",
        "commit", "-qm", "Release rehearsal")
    return git("rev-parse", "HEAD")


def verify(profile):
    call = service(profile)
    release = "release-" + secrets.token_hex(6)
    values = {name: name + "-" + secrets.token_hex(5) for name in ("build", "deploy")}
    with tempfile.TemporaryDirectory(prefix="graph-skill-mcp-") as directory, ExitStack() as stack:
        root = Path(directory).resolve()
        revision = fixture(root, release)
        project_id = call("POST", "/projects", {"directory": str(root)})["id"]
        project = "/projects/" + project_id
        stack.callback(call, "DELETE", project)
        graph = call("GET", project + "/snapshot")["graph"]
        grants = ["file_read"]
        counters = []
        for name, value in values.items():
            url, calls = stack.enter_context(source(name, release, value))
            catalog = call("POST", project + "/mcp-servers", {"id": name, "url": url})
            grant = f"mcp_{name}_lookup"
            assert [tool["name"] for tool in catalog] == [grant], catalog
            grants.append(grant)
            counters.append(calls)

        agent = {"id": "reviewer", "name": "Release reviewer", "permissions": grants,
                 "skillRefs": ["release-check"], "mcpRefs": list(values),
                 "route": {"connectionId": "chatgpt-plus", "model": "gpt-6-luna", "effort": "low"}}
        call("PUT", project + "/graph", {"commandId": "configure", "expectedRevision": graph["revision"],
             "entryAgentId": agent["id"], "agents": [agent], "links": []})
        run = call("POST", project + "/runs", {"commandId": "start", "gitBase": revision,
                   "goal": "Look up the build and deployment records for this release."})
        for run_id in (None, run["id"]):
            call("PUT", "/gateway-usage/budget", {"projectId": project_id, "runId": run_id,
                 "expectedVersion": 0, "callLimit": 4 if run_id else None})

        turns = project + "/sessions/" + run["entrySessionId"] + "/turns"
        command = {"commandId": "review", "text": "First use file_read on README.md. "
                   "Follow its selected release-check skill, then report both values."}
        result = call("POST", turns, command)
        history = call("GET", turns + "/history")
        groups = [[c["name"] for c in m.get("toolCalls", [])] for m in history if m.get("toolCalls")]
        assert result["state"] == "completed", (result["state"], groups)
        assert groups[0] == ["file_read"] and len(groups) == 2 and sorted(groups[1]) == sorted(grants[1:]), groups
        messages = {m["callId"]: m for m in history if m["role"] == "tool"}
        for step in history:
            for invocation in step.get("toolCalls", []):
                reply = messages[invocation["callId"]]
                assert reply["status"] == "ok", reply["status"]
                if invocation["name"] == "file_read":
                    assert invocation["arguments"] == {"path": "README.md"}
                    read = json.loads(reply["content"])
                    assert any(s["name"] == "release-check" and release in s["text"] for s in read["skills"])
                else:
                    name = invocation["name"].split("_")[1]
                    assert json.loads(reply["content"])[0]["text"] == values[name]
        assert all(calls == [True] for calls in counters), counters
        assert all(value in result["text"] for value in values.values()), result["text"]
        ledger = call("GET", "/gateway-usage/calls?projectId=" + project_id)
        assert len(ledger) == len(result["trace"]) == 3
        assert all(entry["invocation"]["model"] == agent["route"]["model"] and
                   entry["measurement"]["dispatch"] == "sent" and entry["state"] == "reply" for entry in ledger)
        print(json.dumps({"state": result["state"], "model": agent["route"]["model"], "toolCalls": groups,
                          "gatewayCalls": len(ledger), "projectId": project_id, "sessionId": run["entrySessionId"],
                          "reply": result["text"]}, ensure_ascii=False))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", required=True, type=Path, help="Local running Graph Harness profile directory")
    verify(parser.parse_args().profile)
