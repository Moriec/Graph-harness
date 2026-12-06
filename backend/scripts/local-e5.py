"""Serve the pinned multilingual E5 model on a local HTTP endpoint."""
import argparse
import hashlib
import hmac
import json
import os
import re
import stat
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer

MODEL_HASH = "f80102d3f2a1229f387d3c81909990d8945513e347b0eab049f7de3c6f98c193"
TOKENIZER_HASH = "0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39"
MODEL_ID = "multilingual-e5-small-onnx:" + MODEL_HASH


def checked_file(directory, name, expected):
    path = directory / name
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != expected:
            raise ValueError(f"Incorrect fixture checksum for {name}")
    return path


class Encoder:
    def __init__(self, directory):
        tokenizer_file = checked_file(directory, "tokenizer.json", TOKENIZER_HASH)
        model_file = checked_file(directory, "model.onnx", MODEL_HASH)
        self.tokenizer = Tokenizer.from_file(str(tokenizer_file))
        self.tokenizer.enable_truncation(max_length=512)
        ort.disable_telemetry_events()
        options = ort.SessionOptions()
        options.intra_op_num_threads = 2
        options.inter_op_num_threads = 1
        self.model = ort.InferenceSession(
            str(model_file), sess_options=options, providers=["CPUExecutionProvider"]
        )

    def encode(self, text):
        encoded = self.tokenizer.encode(text)
        inputs = {
            "input_ids": np.asarray([encoded.ids], dtype=np.int64),
            "attention_mask": np.asarray([encoded.attention_mask], dtype=np.int64),
            "token_type_ids": np.asarray([encoded.type_ids], dtype=np.int64),
        }
        hidden = self.model.run(
            ["last_hidden_state"], {item.name: inputs[item.name] for item in self.model.get_inputs()}
        )[0]
        mask = inputs["attention_mask"][..., None]
        pooled = (hidden * mask).sum(axis=1)[0] / mask.sum()
        return (pooled / np.linalg.norm(pooled)).tolist()


def gateway(encoder, token):
    class EmbeddingHandler(BaseHTTPRequestHandler):
        def setup(self):
            super().setup()
            self.connection.settimeout(10)

        def log_message(self, fmt, *args):
            pass

        def send_json(self, status, value):
            payload = json.dumps(value).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def do_POST(self):
            if self.path != "/api/v1/embeddings" or not hmac.compare_digest(
                self.headers.get("Authorization", "").encode(), ("Bearer " + token).encode()
            ):
                self.send_json(401, {})
                return
            try:
                size = int(self.headers.get("Content-Length", "-1"))
                if not 0 < size <= 32_768:
                    raise ValueError("Invalid fixture request length")
                request = json.loads(self.rfile.read(size))
                purpose = request["purpose"]
                if purpose not in {"query", "passage"} or request["model"] != MODEL_ID:
                    raise ValueError("Unexpected fixture model or purpose")
                if request["maxInputTokens"] != 512:
                    raise ValueError("Unexpected fixture token budget")
                result = encoder.encode(purpose + ": " + request["text"])
            except (KeyError, TypeError, ValueError):
                self.send_json(400, {})
                return
            self.send_json(200, {
                "requestId": request["requestId"],
                "model": MODEL_ID,
                "embedding": result,
            })

    return EmbeddingHandler


def profile_endpoint(path):
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    with os.fdopen(os.open(path, flags), encoding="utf-8") as source:
        info = os.fstat(source.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_size > 8192:
            raise ValueError("Invalid memory gateway configuration file")
        if os.name == "posix" and (info.st_uid != os.getuid() or info.st_mode & 0o077):
            raise ValueError("The memory gateway configuration must be private to its owner")
        config = json.load(source)
    address = re.fullmatch(r"http://127\.0\.0\.1:([0-9]+)", config.get("url", ""))
    token = config.get("token")
    if (not address or not 1 <= int(address[1]) <= 65535 or config.get("model") != MODEL_ID
            or not isinstance(token, str) or not re.fullmatch(r"[!-~]{1,512}", token)):
        raise ValueError("Invalid local E5 endpoint, model or credential")
    return int(address[1]), token


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--model-dir", type=Path, required=True)
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--profile-config", type=Path)
    source.add_argument("--port", type=int, default=0)
    args = parser.parse_args()
    if args.profile_config:
        port, secret = profile_endpoint(args.profile_config)
    else:
        port, secret = args.port, os.environ["HARNESS_MEMORY_GATEWAY_TOKEN"]
    if not secret:
        raise ValueError("Missing gateway credential")
    with HTTPServer(("127.0.0.1", port), gateway(Encoder(args.model_dir), secret)) as server:
        label = "E5_READY" if args.profile_config else "EMBEDDING_FIXTURE_READY"
        print(f"{label} {server.server_port}", flush=True)
        server.serve_forever()
