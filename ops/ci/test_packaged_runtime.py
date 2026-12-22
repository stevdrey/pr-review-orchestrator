import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class PackagedRuntimeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        libs = Path(__file__).resolve().parents[2] / "build/libs"
        cls.jar, = [jar for jar in libs.glob("pr-review-orchestrator-*.jar")
                    if not jar.name.endswith("-plain.jar")]

    def launch(self, home, *args):
        with tempfile.TemporaryDirectory() as work:
            return subprocess.run(
                [Path(home).resolve() / "bin/java", "-jar", self.jar, *args],
                cwd=work, env={}, capture_output=True, text=True, timeout=20,
            )

    def test_patched_runtime_reaches_operator_usage(self):
        result = self.launch(os.environ["JAVA_HOME"], "propose-fix")
        self.assertEqual(2, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertEqual("USAGE: propose-fix <head-sha> <archive-sha256> <source.tar> <new-patch-file>\n",
                         result.stderr)

    @unittest.skipUnless(os.getenv("TEST_UNPATCHED_JAVA_HOME"), "requires an isolated old JDK 27")
    def test_unsupported_runtime_exits_before_service_or_operator_dispatch(self):
        for args in [(), ("propose-fix",), ("propose-ci-fix",), ("repository-policy", "show")]:
            with self.subTest(args=args):
                result = self.launch(os.environ["TEST_UNPATCHED_JAVA_HOME"], *args)
                self.assertEqual(1, result.returncode)
                self.assertEqual("", result.stdout)
                self.assertRegex(result.stderr, (
                    r"\AUNSUPPORTED_JAVA_RUNTIME: CVE-2026-114938 requires stable Java 27 >= "
                    r"27\.0\.1\.1\+4\. Current runtime is 27[.\w+\-]*\n\Z"
                ))
