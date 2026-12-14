#!/usr/bin/python3 -I
"""Proposer for the packaged-command canary. Accepts only its synthetic fixture."""

import io
import os
import struct
import sys
import tarfile


def main():
    if any(key in os.environ for key in ("DB_PASSWORD", "GITHUB_TOKEN", "OPENAI_API_KEY")):
        return 2
    if sys.argv[1:] != ["PROPOSE"]:
        return 2
    size, = struct.unpack(">I", sys.stdin.buffer.read(4))
    if not 0 < size <= 16384:
        return 2
    with tarfile.open(fileobj=io.BytesIO(sys.stdin.buffer.read(size)), mode="r:") as source:
        if source.getnames() != ["value.txt"] or source.extractfile("value.txt").read() != b"old\n":
            return 2
    head, workflow, diagnosis, profile, path = sys.stdin.buffer.read(512).decode("ascii").splitlines()
    if len(head) != 40 or (workflow, diagnosis, path) != ("55", "TEST_FAILURE", "value.txt"):
        return 2
    if profile == "empty":
        return 0
    if profile not in ("success", "ineffective", "outside"):
        return 2
    filename = "other.txt" if profile == "outside" else path
    new = "still-old" if profile == "ineffective" else "new"
    print(f"diff --git a/{filename} b/{filename}\nindex 3367afd..3e75765 100644\n"
          f"--- a/{filename}\n+++ b/{filename}\n@@ -1 +1 @@\n-old\n+{new}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
