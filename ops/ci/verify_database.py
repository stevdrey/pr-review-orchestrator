"""Require the named PostgreSQL tests in Gradle's JUnit XML report."""

from pathlib import Path
from xml.etree import ElementTree


SUITE = "io.github.stevdrey.prrevieworchestrator.DatabaseIntegrationTest"
REPORT = Path("build/test-results/test") / f"TEST-{SUITE}.xml"
REQUIRED = set(Path(__file__).with_name("database-required.txt").read_text().splitlines())
CANARY = "packagedCiRepairRunsTwoImagesAndSettlesItsSlot(Path)"


def verify(report):
    suite = ElementTree.parse(report).getroot()
    if suite.tag != "testsuite" or suite.get("name") != SUITE:
        raise ValueError("Unexpected PostgreSQL test suite")
    if any(child.tag not in ("properties", "testcase", "system-out", "system-err") for child in suite):
        raise ValueError("Unexpected PostgreSQL suite content")
    if not REQUIRED or suite.get("errors") != "0" or suite.get("failures") != "0":
        raise ValueError("Missing requirements or unsuccessful PostgreSQL suite")

    passed = set()
    skipped = set()
    for case in suite.findall("testcase"):
        name = case.get("name")
        if not name or case.get("classname") != SUITE or name in passed or name in skipped:
            raise ValueError("Invalid or duplicate PostgreSQL test identity")
        outcomes = [child.tag for child in case if child.tag not in ("system-out", "system-err")]
        if name == CANARY and outcomes == ["skipped"]:
            skipped.add(name)
        elif outcomes:
            raise ValueError(f"Unsuccessful PostgreSQL test: {name}")
        else:
            passed.add(name)

    if suite.get("tests") != str(len(passed) + len(skipped)) or suite.get("skipped") != str(len(skipped)):
        raise ValueError("Inconsistent PostgreSQL test counts")
    missing = REQUIRED - passed
    if missing:
        raise ValueError(f"Missing mandatory PostgreSQL tests: {sorted(missing)}")
    return len(passed)


if __name__ == "__main__":
    try:
        count = verify(REPORT)
    except (OSError, ElementTree.ParseError, ValueError) as error:
        raise SystemExit(f"Invalid PostgreSQL evidence: {error}") from error
    print(f"DatabaseIntegrationTest passed {count} tests against disposable PostgreSQL")
