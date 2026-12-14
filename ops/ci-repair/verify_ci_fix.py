#!/usr/bin/python3 -I
"""Fixed entry point for a reviewed CI repair verification image."""

import io
from pathlib import Path
import struct
import subprocess
import sys
import tarfile
import tempfile

SOURCE_LIMIT = 16 * 1024 * 1024
PATCH_LIMIT = 512 * 1024
ENTRY_LIMIT = 4096
WORKSPACE = Path("/workspace")
REPRODUCTION = "/usr/local/bin/reproduce-ci"


def unpack(source, workspace):
    with tarfile.open(fileobj=io.BytesIO(source), mode="r:") as archive:
        size = 0
        names = set()
        for member in archive:
            name = member.name
            parts = name.split("/")
            size += member.size
            if (len(names) >= ENTRY_LIMIT or size > SOURCE_LIMIT or member.size < 0
                    or name in names or any(p.casefold() in ("", ".", "..", ".git") for p in parts)
                    or not (member.isfile() or member.isdir()) or member.issparse()):
                raise ValueError("unsupported source entry")
            names.add(name)
            archive.extract(member, workspace, filter="data")


def git_apply(workspace, patch, *options, capture=False):
    return subprocess.run(
        ["/usr/bin/git", "apply", *options, "-"], cwd=workspace, input=patch,
        stdout=subprocess.PIPE if capture else subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        env={"PATH": "/usr/bin:/bin", "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": "/dev/null",
             "GIT_CEILING_DIRECTORIES": str(WORKSPACE)}, check=True,
    ).stdout


def apply_patch(workspace, patch):
    changes = git_apply(workspace, patch, "--numstat", "-z", capture=True).split(b"\0")
    if changes == [b""]:
        raise ValueError("empty change list")
    for change in changes[:-1]:
        added, removed, raw_path = change.split(b"\t", 2)
        path = Path(raw_path.decode("ascii"))
        if (not added.isdigit() or not removed.isdigit() or not path.parts
                or path.is_absolute() or ".." in path.parts):
            raise ValueError("unsupported change type")
        target = workspace / path
        if not target.is_file() or target.stat().st_mode & 0o111:
            raise ValueError("expected existing nonexecutable file")
    git_apply(workspace, patch, "--check")
    git_apply(workspace, patch)


def main():
    if len(sys.argv) != 2 or sys.argv[1] not in ("BASELINE", "PATCHED"):
        return 2
    source_size, = struct.unpack(">I", sys.stdin.buffer.read(4))
    if not 0 < source_size <= SOURCE_LIMIT:
        return 2
    source = sys.stdin.buffer.read(source_size)
    patch = sys.stdin.buffer.read(PATCH_LIMIT + 1)
    if (len(source) != source_size or len(patch) > PATCH_LIMIT
            or bool(patch) != (sys.argv[1] == "PATCHED")):
        return 2

    workspace = Path(tempfile.mkdtemp(dir=WORKSPACE))
    unpack(source, workspace)
    if patch:
        apply_patch(workspace, patch)
    outcome = subprocess.run(
        [REPRODUCTION], cwd=workspace, stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        env={"PATH": "/usr/local/bin:/usr/bin:/bin", "HOME": str(WORKSPACE), "TMPDIR": "/tmp"},
        check=False,
    ).returncode
    if outcome not in (0, 1):
        return 2
    print("CI_PASSED" if outcome == 0 else "CI_FAILED")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, tarfile.TarError, struct.error, subprocess.CalledProcessError):
        sys.exit(2)
