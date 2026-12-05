"""Fixed worker started by the kernel with /work mounted as its only checkout."""
import contextlib
import fcntl
import hashlib
import json
import os
import re
import stat
import sys
import uuid

DIRECTORY = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
MAX_TEXT = 24000


def parts(path):
    if path == ".":
        return []
    names = path.split("/")
    if len(names) > 30 or any(n in ("", ".", "..") or n.casefold().rstrip(" .") == ".git" or ":" in n or "\\" in n or "\0" in n for n in names):
        raise ValueError("Invalid workspace path")
    return names


@contextlib.contextmanager
def directory(names):
    fd = os.open("/work", DIRECTORY)
    try:
        for name in names:
            child = os.open(name, DIRECTORY, dir_fd=fd)
            os.close(fd)
            fd = child
        yield fd
    finally:
        os.close(fd)


def read_at(fd, name):
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
    with os.fdopen(os.open(name, flags, dir_fd=fd), "rb") as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            raise ValueError("Expected a regular checkout file")
        data = stream.read(MAX_TEXT + 1)
        if len(data) > MAX_TEXT:
            raise ValueError("File exceeds text limit")
        return data.decode("utf-8"), info.st_mode


def document(names):
    with directory(names[:-1]) as fd:
        text, _ = read_at(fd, names[-1])
    return {"path": "/".join(names), "text": text}


def read_file(names, skills, scope_root):
    value = document(names)
    instructions = []
    for depth in range(len(parts(scope_root)), len(names)):
        try:
            instructions.append(document(names[:depth] + ["AGENTS.md"]))
        except FileNotFoundError:
            pass
    selected = []
    if len(skills) > 32:
        raise ValueError("Too many selected skills")
    for skill in skills:
        if not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,63}", skill):
            raise ValueError("Invalid skill reference")
        item = document([".agents", "skills", skill, "SKILL.md"])
        item["name"] = skill
        selected.append(item)
    return {**value, "instructions": instructions, "skills": selected}


def children(names):
    with directory(names) as fd, os.scandir(fd) as entries:
        found = []
        for entry in entries:
            if entry.name.casefold().rstrip(" .") == ".git" or entry.is_symlink():
                continue
            if len(found) >= 500:
                raise ValueError("Directory exceeds listing limit")
            if entry.is_file(follow_symlinks=False) or entry.is_dir(follow_symlinks=False):
                found.append({"name": entry.name, "directory": entry.is_dir(follow_symlinks=False)})
        return sorted(found, key=lambda e: e["name"])


def edit_file(names, before, after, expected_digest=None):
    if len(after.encode("utf-8")) > MAX_TEXT:
        raise ValueError("Replacement exceeds text limit")
    with directory(names[:-1]) as fd:
        fcntl.flock(fd, fcntl.LOCK_EX)
        current, mode = read_at(fd, names[-1])
        if expected_digest is not None and hashlib.sha256(current.encode("utf-8")).hexdigest() != expected_digest:
            raise ValueError("File contents changed")
        if before == current:
            updated = after
        elif expected_digest is not None and before:
            first = current.find(before)
            if first < 0:
                raise ValueError("Fragment not found in the file")
            if current.find(before, first + 1) >= 0:
                raise ValueError("Fragment must occur exactly once")
            updated = current[:first] + after + current[first + len(before):]
        else:
            raise ValueError("File contents changed")
        encoded = updated.encode("utf-8")
        if len(encoded) > MAX_TEXT:
            raise ValueError("Updated file exceeds text limit")
        temporary = ".graph-edit-" + uuid.uuid4().hex
        tmp = os.open(temporary, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600, dir_fd=fd)
        try:
            with os.fdopen(tmp, "wb") as stream:
                stream.write(encoded)
                os.fchmod(stream.fileno(), stat.S_IMODE(mode) & 0o777)
            os.replace(temporary, names[-1], src_dir_fd=fd, dst_dir_fd=fd)
        finally:
            try:
                os.unlink(temporary, dir_fd=fd)
            except FileNotFoundError:
                pass
    return {"path": "/".join(names), "updated": True}


try:
    operation, encoded = sys.argv[1:]
    args = json.loads(encoded)
    path = parts(args["path"])
    if operation == "file_tree":
        result = children(path)
    elif not path:
        raise ValueError("Expected a file path")
    elif operation == "file_read":
        result = read_file(path, args["skills"], args["scopeRoot"])
    elif operation == "file_edit":
        result = edit_file(path, args["before"], args["after"], args.get("expectedDigest"))
    else:
        raise ValueError("Unknown operation")
    output = json.dumps(result, ensure_ascii=False)
    if len(output.encode("utf-8")) > 60000:
        raise ValueError("Result exceeds response limit")
    print(output)
except (ValueError, KeyError, OSError) as exc:
    print("Workspace operation refused:", exc.strerror if isinstance(exc, OSError) else str(exc))
    sys.exit(2)
