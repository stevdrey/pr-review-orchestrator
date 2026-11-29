"""Single-use, budgeted Decisions capture for the checked-in synthetic routing fixtures."""

import argparse
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import time


REPO = Path(__file__).resolve().parents[3]
MODEL = "gpt-6-luna"
MAX_CASES = 22
# Round above the published Luna context plus output limits (1.05M + 128k).
TOKENS_PER_CALL = 1_200_000
# Conservative bound for Decisions' input-only charges at published rates, including uplifts.
USD_PER_CALL = Decimal("0.50")
MAX_BODY = 65_536
ROUTES = {"ACTIONABLE", "INFORMATIONAL", "INSPECT_FINDING", "GATHER_EVIDENCE", "NEEDS_HUMAN"}


class DispatchStarted(OSError):
    """Evidence could not be saved after the run directory was created; requests may already be billed."""


def encode(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode("utf-8")


def fixture_requests():
    output = subprocess.check_output(
        [REPO / "gradlew", "--offline", "-q", "decisionsRoutingSpike", "--args=--requests"],
        cwd=REPO, timeout=120,
    )
    requests = json.loads(output)
    if not 0 < len(requests) <= MAX_CASES or len({case["id"] for case in requests}) != len(requests):
        raise ValueError("invalid_fixture_count")
    for case in requests:
        request = case["request"]
        body = encode(request)
        if (request.get("model") != MODEL or len(body) > 4096
                or hashlib.sha256(body).hexdigest() != case["requestSha256"]):
            raise ValueError("invalid_fixture_request")
    return requests


def read_key(path):
    descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(descriptor, "rb") as file:
        metadata = os.fstat(file.fileno())
        if (not stat.S_ISREG(metadata.st_mode) or metadata.st_uid != os.getuid()
                or metadata.st_mode & 0o077):
            raise ValueError("key_file_must_be_private")
        value = file.read(1025).strip()
        if not re.fullmatch(rb"[!-~]{1,1024}", value):
            raise ValueError("invalid_key_file")
        return value.decode("ascii")


def post(body, key):
    connection = http.client.HTTPSConnection("api.openai.com", timeout=10)
    try:
        connection.request("POST", "/v1/decisions", body, {
            "Content-Type": "application/json",
            "Authorization": f"Bearer {key}",
        })
        response = connection.getresponse()
        if response.status != 200:
            return None, f"http_{response.status}"
        data = response.read(MAX_BODY + 1)
        if len(data) > MAX_BODY:
            return None, "oversized_response"
        decision = json.loads(data)
        if not isinstance(decision, dict):
            return None, "unexpected_model"
        capture = safe_response(decision)
        request_id = response.getheader("x-request-id", "")
        if re.fullmatch(r"[A-Za-z0-9_-]{1,128}", request_id):
            capture["request_id"] = request_id
        # Keep the billed usage even when the model differs; the failure keeps the route with a human.
        return capture, None if decision.get("model") == MODEL else "unexpected_model"
    except (OSError, http.client.HTTPException, ValueError):
        return None, "response_unavailable"
    finally:
        connection.close()


def safe_response(decision):
    model = decision.get("model")
    capture = {
        "model": model if isinstance(model, str) and re.fullmatch(r"[A-Za-z0-9._:-]{1,128}", model) else None,
        "answers": [], "usage": {},
    }
    answers = decision.get("answers")
    if isinstance(answers, list) and len(answers) == 1:
        answer = answers[0]
        if isinstance(answer, dict) and answer.get("type") == "choice" and answer.get("name") == "advisory_route":
            choice, confidence = answer.get("choice"), answer.get("confidence")
            capture["answers"].append({
                "name": "advisory_route",
                "type": "choice",
                "choice": choice if isinstance(choice, str) and choice in ROUTES else None,
                "confidence": confidence if type(confidence) in (int, float) and 0 <= confidence <= 1 else None,
            })
        else:
            capture["answers"].append({"type": "unknown"})
    usage = decision.get("usage")
    if isinstance(usage, dict):
        for field in ("input_tokens", "output_tokens", "total_tokens"):
            if type(usage.get(field)) is int and usage[field] >= 0:
                capture["usage"][field] = usage[field]
        details = usage.get("input_tokens_details")
        if isinstance(details, dict):
            capture["usage"]["input_tokens_details"] = {
                field: details[field] for field in ("cached_tokens", "cache_write_tokens")
                if type(details.get(field)) is int and details[field] >= 0
            }
    return capture


def save(directory, name, payload):
    target = directory / name
    temporary = target.with_suffix(".tmp")
    with temporary.open("xb") as file:
        file.write(encode(payload) + b"\n")
        file.flush()
        os.fsync(file.fileno())
    temporary.replace(target)
    descriptor = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def capture(directory, requests, key, usd_budget, token_budget, send=post):
    calls = len(requests)
    reserved_usd = USD_PER_CALL * calls
    reserved_tokens = TOKENS_PER_CALL * calls
    if (not 0 < calls <= MAX_CASES or not usd_budget.is_finite()
            or reserved_usd > usd_budget or reserved_tokens > token_budget):
        raise ValueError("budget_denied")

    # Each run directory permits one run. A new directory is a new run, so check earlier runs before approving one.
    directory.mkdir(mode=0o700)
    parent = os.open(directory.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(parent)
    finally:
        os.close(parent)
    started = datetime.now(timezone.utc)
    reservation = {
        "startedAtUtc": started.isoformat(),
        "reservedUsd": str(reserved_usd),
        "reservedTokens": reserved_tokens,
        "requests": {case["id"]: case["requestSha256"] for case in requests},
    }
    save(directory, "reservation.json", reservation)

    result = {"cases": {}, "observedBilledUsd": None}
    stop = None
    try:
        save(directory, "captures.json", result)
        for case in requests:
            start = time.monotonic_ns()
            try:
                response, stop = send(encode(case["request"]), key)
            except Exception:
                response, stop = None, "send_error"
            elapsed = (time.monotonic_ns() - start) / 1_000_000
            if not stop:
                usage = response["usage"]
                if not {"input_tokens", "output_tokens"} <= usage.keys():
                    stop = "usage_unavailable"
                elif usage["input_tokens"] + usage["output_tokens"] > TOKENS_PER_CALL:
                    stop = "usage_exceeds_reservation"
            attempt = {
                "requestSha256": case["requestSha256"], "elapsedMs": elapsed, "response": response,
            }
            if stop:
                attempt["failure"] = stop
            result["cases"][case["id"]] = attempt
            save(directory, "captures.json", result)
            if stop:
                break
        summary = {
            "finishedAtUtc": datetime.now(timezone.utc).isoformat(),
            "attempts": len(result["cases"]),
            "stop": stop,
        }
        save(directory, "outcome.json", summary)
    except OSError as error:
        raise DispatchStarted("evidence_write_failed") from error
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-directory", type=Path, required=True)
    parser.add_argument("--key-file", type=Path, required=True)
    parser.add_argument("--approved-usd", type=Decimal, required=True)
    parser.add_argument("--approved-tokens", type=int, required=True)
    args = parser.parse_args()
    try:
        key = read_key(args.key_file.expanduser())
        summary = capture(args.run_directory, fixture_requests(), key, args.approved_usd, args.approved_tokens)
    except DispatchStarted:
        parser.exit(1, "Capture stopped after requests may have been sent: evidence could not be saved. "
                       "Inspect the run directory and reconcile billing before any new run.\n")
    except FileExistsError:
        parser.exit(1, "Capture stopped: run directory already exists. Inspect its evidence before any new run.\n")
    except (OSError, ValueError, InvalidOperation, subprocess.SubprocessError):
        parser.exit(1, "Capture stopped: invalid approval, fixture export, key file, or evidence path.\n")
    print(json.dumps(summary))
    return int(summary["stop"] is not None)


if __name__ == "__main__":
    raise SystemExit(main())
