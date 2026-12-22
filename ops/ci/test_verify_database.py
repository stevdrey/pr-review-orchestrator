from pathlib import Path
import tempfile
import unittest
from xml.etree import ElementTree as ET

from verify_database import CANARY, REQUIRED, SUITE, verify


class DatabaseReportTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.report = Path(directory.name) / "report.xml"

    def write_report(self, passed=REQUIRED, skipped=(), **counts):
        suite = ET.Element("testsuite", name=SUITE, tests=str(len(passed) + len(skipped)),
                           skipped=str(len(skipped)), errors="0", failures="0")
        suite.attrib.update(counts)
        for name in passed:
            ET.SubElement(suite, "testcase", name=name, classname=SUITE)
        for name in skipped:
            ET.SubElement(ET.SubElement(suite, "testcase", name=name, classname=SUITE), "skipped")
        ET.ElementTree(suite).write(self.report)
        return suite

    def test_complete_with_only_documented_opt_in_skip(self):
        self.write_report(skipped=[CANARY])
        self.assertEqual(len(REQUIRED), verify(self.report))
        self.write_report(REQUIRED | {CANARY, "newTest()"})
        self.assertEqual(len(REQUIRED) + 2, verify(self.report))

    def test_missing_or_malformed_report(self):
        with self.assertRaises(FileNotFoundError):
            verify(self.report)
        self.report.write_text("<testsuite>")
        with self.assertRaises(ET.ParseError):
            verify(self.report)

    def test_all_skipped_partial_skips_and_missing_mandatory_case(self):
        health = "healthEndpointReportsUpWithPostgres()"
        self.assertIn(health, REQUIRED)
        for passed, skipped in [
            (set(), REQUIRED), ({health}, REQUIRED - {health}),
            (REQUIRED - {health}, {CANARY}), (REQUIRED, {"newTest()"}),
        ]:
            with self.subTest(passed=len(passed)), self.assertRaises(ValueError):
                self.write_report(passed, skipped)
                verify(self.report)

    def test_inconsistent_summary_and_duplicate_identity(self):
        for counts in ({"tests": "1"}, {"errors": "1"}, {"failures": "1"}, {"skipped": "invalid"}):
            self.write_report(**counts)
            with self.assertRaises(ValueError):
                verify(self.report)
        self.write_report([*REQUIRED, *REQUIRED])
        with self.assertRaises(ValueError):
            verify(self.report)

    def test_case_failure_or_error_despite_clean_summary(self):
        for outcome in ("failure", "error"):
            suite = self.write_report()
            ET.SubElement(suite.find("testcase"), outcome)
            ET.ElementTree(suite).write(self.report)
            with self.assertRaises(ValueError):
                verify(self.report)

    def test_wrong_suite_or_case_identity(self):
        for target, attribute in [(".", "name"), ("testcase", "classname")]:
            suite = self.write_report()
            suite.find(target).set(attribute, "UnrelatedTest")
            ET.ElementTree(suite).write(self.report)
            with self.assertRaises(ValueError):
                verify(self.report)
