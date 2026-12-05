"""Run the app's pinned LiteLLM Proxy or its ChatGPT device sign-in."""

import base64
import hmac
import json
import logging
import os
from pathlib import Path
import socket
import sys
import tempfile
import threading


AUTH_AAD = b"Harness LiteLLM ChatGPT auth v1"
ROUTES = {
    ("GET", "/v1/models"),
    ("POST", "/v1/chat/completions"),
}
SYSTEM_ENVIRONMENT = {
    "APPDATA", "HOME", "HOMEDRIVE", "HOMEPATH", "LANG", "LC_ALL",
    "LOCALAPPDATA", "PATH", "SYSTEMDRIVE", "SYSTEMROOT", "TEMP",
    "TMP", "TMPDIR", "USERPROFILE", "WINDIR",
}


class WorkerError(Exception):
    pass


def configure_environment(token_dir):
    # Ignore inherited LiteLLM .env, plugins, database, credentials and URL overrides.
    for name in list(os.environ):
        if name.upper() not in SYSTEM_ENVIRONMENT:
            del os.environ[name]
    os.environ.update(
        LITELLM_MODE="PRODUCTION",
        LITELLM_OFFLINE_MODE="true",
        LITELLM_DONT_SHOW_FEEDBACK_BOX="true",
        CHATGPT_TOKEN_DIR=str(token_dir),
        CHATGPT_AUTH_FILE="auth.json",
    )


def required_string(value):
    if not isinstance(value, str) or not value.strip():
        raise WorkerError("invalid-config")
    return value


def read_configuration(stream):
    try:
        config = json.loads(stream.readline().decode("utf-8"))
        if not isinstance(config, dict):
            raise WorkerError("invalid-config")
        token_dir = Path(required_string(config.get("tokenDirectory")))
        if not token_dir.is_absolute():
            raise WorkerError("invalid-config")
        token_key = None
        if config.get("tokenKey") is not None:
            token_key = base64.b64decode(required_string(config["tokenKey"]), validate=True)
            if len(token_key) != 32:
                raise WorkerError("invalid-config")
        return config, token_dir.resolve(), token_key
    except (ValueError, OSError) as exc:
        raise WorkerError("invalid-config") from exc


def install_encrypted_auth_storage(token_dir, token_key):
    from cryptography.exceptions import InvalidTag
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    from litellm.llms.chatgpt.authenticator import Authenticator

    token_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    if os.name != "nt":
        token_dir.chmod(0o700)
    auth_file = token_dir / "auth.json"
    cipher = AESGCM(token_key)

    def read_auth_file(_authenticator):
        try:
            if auth_file.is_symlink():
                return None
            if os.name != "nt":
                auth_file.chmod(0o600)
            envelope = json.loads(auth_file.read_bytes())
            if not isinstance(envelope, dict) or envelope.get("version") != 1:
                return None
            nonce = base64.b64decode(envelope["nonce"], validate=True)
            ciphertext = base64.b64decode(envelope["ciphertext"], validate=True)
            data = json.loads(cipher.decrypt(nonce, ciphertext, AUTH_AAD))
            return data if isinstance(data, dict) else None
        except (OSError, ValueError, TypeError, KeyError, InvalidTag):
            return None

    def write_auth_file(_authenticator, data):
        nonce = os.urandom(12)
        ciphertext = cipher.encrypt(nonce, json.dumps(data).encode("utf-8"), AUTH_AAD)
        envelope = {
            "version": 1,
            "nonce": base64.b64encode(nonce).decode("ascii"),
            "ciphertext": base64.b64encode(ciphertext).decode("ascii"),
        }
        path = None
        try:
            with tempfile.NamedTemporaryFile(dir=token_dir, prefix=".auth-", delete=False) as temporary:
                path = Path(temporary.name)
                temporary.write(json.dumps(envelope).encode("utf-8"))
                temporary.flush()
                os.fsync(temporary.fileno())
            os.replace(path, auth_file)
        except OSError as exc:
            raise WorkerError("token-storage-failed") from exc
        finally:
            if path is not None:
                path.unlink(missing_ok=True)

    # Pinned LiteLLM has no token persistence adapter. Both its provider and the
    # foreground device flow go through these two methods, including refreshes.
    Authenticator._read_auth_file = read_auth_file
    Authenticator._write_auth_file = write_auth_file
    return Authenticator


def sign_in(emit, token_dir, token_key):
    if token_key is None:
        raise WorkerError("invalid-config")

    from litellm.llms.chatgpt.common_utils import (
        CHATGPT_DEVICE_VERIFY_URL,
        GetAccessTokenError,
        GetDeviceCodeError,
    )

    authenticator_type = install_encrypted_auth_storage(token_dir, token_key)

    class DeviceAuthenticator(authenticator_type):
        def _request_device_code(self):
            device_code = super()._request_device_code()
            emit("device-code", url=CHATGPT_DEVICE_VERIFY_URL, userCode=device_code["user_code"])
            return device_code

    authenticator = DeviceAuthenticator()
    try:
        access_token = authenticator.get_access_token()
    except GetDeviceCodeError as exc:
        if exc.status_code in (401, 403, 404):
            raise WorkerError("device-code-unavailable") from exc
        raise
    except GetAccessTokenError as exc:
        if exc.status_code == 408:
            raise WorkerError("device-code-expired") from exc
        raise
    stored = authenticator._read_auth_file()
    if not stored or stored.get("access_token") != access_token:
        raise WorkerError("token-storage-failed")
    emit("signed-in")


def deployment_list(config, token_dir, token_key):
    models = config.get("models")
    if not isinstance(models, list):
        raise WorkerError("invalid-config")
    deployments = []
    for model in models:
        if not isinstance(model, dict):
            raise WorkerError("invalid-config")
        alias = required_string(model.get("alias"))
        provider_model = required_string(model.get("providerModel"))
        params = {"model": provider_model}
        if provider_model.startswith("chatgpt/"):
            if token_key is None:
                raise WorkerError("invalid-config")
            params["chatgpt_auth_file"] = str(token_dir / "auth.json")
        elif model.get("apiKey") is not None:
            params["api_key"] = required_string(model["apiKey"])
        deployments.append({"model_name": alias, "litellm_params": params})
    return deployments


def restrict_proxy(app, master_key):
    from starlette.responses import JSONResponse

    authorization = b"Bearer " + master_key.encode("ascii")

    async def proxy(scope, receive, send):
        if scope["type"] != "http":
            await app(scope, receive, send)
            return
        headers = dict(scope["headers"])
        if not hmac.compare_digest(headers.get(b"authorization", b""), authorization):
            response = JSONResponse({"error": {"message": "Invalid credentials"}}, status_code=401)
        elif (scope["method"], scope["path"]) not in ROUTES:
            response = JSONResponse({"error": {"message": "Route unavailable"}}, status_code=404)
        else:
            await app(scope, receive, send)
            return
        await response(scope, receive, send)

    return proxy


def serve(config, emit, token_dir, token_key):
    master_key = required_string(config.get("masterKey"))
    if not master_key.isascii():
        raise WorkerError("invalid-config")
    deployments = deployment_list(config, token_dir, token_key)
    os.environ["LITELLM_MASTER_KEY"] = master_key

    import litellm
    from litellm.proxy import proxy_server
    import uvicorn

    if token_key is not None:
        install_encrypted_auth_storage(token_dir, token_key)
    litellm.drop_params = False
    proxy_server.disable_spend_logs = True
    proxy_server.llm_router = litellm.Router(model_list=deployments, num_retries=0, timeout=80)
    proxy_server.llm_model_list = proxy_server.llm_router.registry().deployments()

    class ManagedServer(uvicorn.Server):
        async def startup(self, sockets=None):
            await super().startup(sockets=sockets)
            if self.started:
                emit("ready", port=sockets[0].getsockname()[1])

    app = restrict_proxy(proxy_server.app, master_key)
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        if os.name == "nt":
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        listener.bind(("127.0.0.1", 0))
        server = ManagedServer(uvicorn.Config(
            app, lifespan="on", access_log=False, log_config=None, ws="none",
        ))
        server.run(sockets=[listener])
        if not server.started:
            raise WorkerError("proxy-start-failed")


def stop_on_parent_exit(stream):
    # Neither a blocked device poll nor an in-flight model request should outlive
    # the Java process. Windows and POSIX close the pipe when the parent exits.
    try:
        while stream.read(4096):
            pass
    finally:
        os._exit(0)


def main():
    mode = sys.argv[1] if len(sys.argv) == 2 else ""
    sys.stdout.flush()
    with os.fdopen(os.dup(sys.stdout.fileno()), "wb", buffering=0) as protocol:
        with open(os.devnull, "wb") as quiet:
            os.dup2(quiet.fileno(), sys.stdout.fileno())
            os.dup2(quiet.fileno(), sys.stderr.fileno())
        logging.disable(logging.CRITICAL)

        def emit(event, **fields):
            message = json.dumps({"event": event, **fields}, ensure_ascii=True)
            protocol.write(f"HARNESS_LITELLM {message}\n".encode("ascii"))

        try:
            stream = sys.stdin.buffer
            config, token_dir, token_key = read_configuration(stream)
            threading.Thread(target=stop_on_parent_exit, args=(stream,), daemon=True).start()
            configure_environment(token_dir)
            if mode == "proxy":
                serve(config, emit, token_dir, token_key)
            elif mode == "sign-in":
                sign_in(emit, token_dir, token_key)
            else:
                raise WorkerError("invalid-config")
        except WorkerError as exc:
            emit("error", code=str(exc))
            return 1
        except Exception:
            emit("error", code="sign-in-failed" if mode == "sign-in" else "proxy-start-failed")
            return 1
        return 0


if __name__ == "__main__":
    sys.exit(main())
