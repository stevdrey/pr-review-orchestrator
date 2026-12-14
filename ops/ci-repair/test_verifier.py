import io
from pathlib import Path
import struct
import tarfile
import tempfile
import unittest
from unittest.mock import patch

import verify_ci_fix as verifier


PATCH = b"""diff --git a/value.txt b/value.txt
index 3367afd..3e75765 100644
--- a/value.txt
+++ b/value.txt
@@ -1 +1 @@
-old
+new
"""


def archive(entries):
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode="w:") as tar:
        for name, content, mode in entries:
            member = tarfile.TarInfo(name)
            member.size = len(content)
            member.mode = mode
            tar.addfile(member, io.BytesIO(content))
    return output.getvalue()


class VerifierTest(unittest.TestCase):
    def setUp(self):
        staging = tempfile.TemporaryDirectory()
        self.addCleanup(staging.cleanup)
        self.workspace = Path(staging.name)
        self.recipe = self.workspace / "reproduce-ci"
        self.recipe.write_text(
            '#!/bin/sh\nprintf "discard this output\\n"\n'
            'outcome=$(cat value.txt) || exit 2\n'
            'case "$outcome" in new) exit 0;; old) exit 1;; *) exit 2;; esac\n',
            encoding="utf-8",
        )
        self.recipe.chmod(0o700)

    def run_verifier(self, stage, source, candidate=b""):
        stdin = io.TextIOWrapper(io.BytesIO(struct.pack(">I", len(source)) + source + candidate))
        stdout = io.StringIO()
        with (
            patch.object(verifier, "WORKSPACE", self.workspace),
            patch.object(verifier, "REPRODUCTION", str(self.recipe)),
            patch("sys.argv", ["fix-worker", stage]),
            patch("sys.stdin", stdin),
            patch("sys.stdout", stdout),
        ):
            status = verifier.main()
        return status, stdout.getvalue()

    def test_reproduces_failure_and_tests_the_same_archive_with_the_patch(self):
        source = archive([("value.txt", b"old\n", 0o644)])
        self.assertEqual((0, "CI_FAILED\n"), self.run_verifier("BASELINE", source))
        self.assertEqual((0, "CI_PASSED\n"), self.run_verifier("PATCHED", source, PATCH))
        self.assertEqual((0, "CI_FAILED\n"), self.run_verifier("BASELINE", source))

    def test_harness_errors_and_invalid_payloads_have_no_marker(self):
        source = archive([("value.txt", b"other\n", 0o644)])
        self.assertEqual((2, ""), self.run_verifier("BASELINE", source))
        self.assertEqual((2, ""), self.run_verifier("BASELINE", source, PATCH))
        self.assertEqual((2, ""), self.run_verifier("PATCHED", source))

    def test_rejects_edits_to_executable_files_and_archive_traversal(self):
        source = archive([("value.txt", b"old\n", 0o755)])
        with self.assertRaises(ValueError):
            self.run_verifier("PATCHED", source, PATCH)
        outside_file = archive([("../outside.txt", b"contents", 0o644)])
        with self.assertRaises(ValueError):
            self.run_verifier("BASELINE", outside_file)
        self.assertFalse((self.workspace / "outside.txt").exists())


if __name__ == "__main__":
    unittest.main()
