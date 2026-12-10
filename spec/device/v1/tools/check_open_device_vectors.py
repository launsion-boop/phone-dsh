#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Validate the shared `pdsh-enroll-v1` and `pdsh-lan-pair-v1` golden vectors.

The two JSON files under ``spec/device/v1/golden/`` are consumed byte-for-byte by
the Swift and Kotlin decoders (see ``Tests/PhoneDSHLANTests`` and
``android/app/src/test/.../probe/opendevice``).  This checker is the
platform-independent half: it validates every payload against the owning schema,
rejects duplicate object member names, and applies the semantic rules the JSON
Schema subset cannot express (canonical hostname, forbidden explicit ``:443``,
port range, SPKI pin decoding, token byte set, and the closed response shapes).

Invalid vectors must fail either the schema or a semantic rule; valid vectors must
pass both and match the recorded expectation fields.  The tool is read-only and
uses only the standard library plus ``spec/v1/tools/spec_golden.py``.
"""

import argparse
import base64
import json
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[4]
sys.path.insert(0, str(REPO / "spec" / "v1" / "tools"))
from spec_golden import SpecError, validate_json  # noqa: E402

SCHEMA_DIR = "spec/device/v1/schema"
ENROLLMENT_SCHEMA = "open-device-enrollment.schema.json"
REQUEST_SCHEMA = "open-device-lan-pair-request.schema.json"
POLL_SCHEMA = "open-device-lan-pair-poll.schema.json"
RESPONSE_SCHEMA = "open-device-lan-pair-response.schema.json"
ENROLLMENT_GOLDEN = "spec/device/v1/golden/open-device-enrollment.json"
LAN_PAIR_GOLDEN = "spec/device/v1/golden/open-device-lan-pair.json"

PAIR_SECRET_RE = re.compile(r"[0-9a-f]{32}")
PIN_RE = re.compile(r"sha256/([A-Za-z0-9+/]{43}=)")
HOST_LABEL_RE = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
TOKEN_BYTES = range(0x21, 0x7F)
ERROR_CODES = {"bad_request", "unsupported_media_type", "pair_busy", "pair_not_found"}


class CaseError(Exception):
    """One vector disagrees with the contract."""


def strict_load(text):
    def hook(pairs):
        seen = {}
        for key, value in pairs:
            if key in seen:
                raise CaseError("duplicate JSON member {!r}".format(key))
            seen[key] = value
        return seen

    def refuse_constant(token):
        raise CaseError("non-JSON constant {}".format(token))

    return json.loads(text, object_pairs_hook=hook, parse_constant=refuse_constant)


def canonical_host(value):
    if not isinstance(value, str) or not value:
        return None
    if not value.isascii() or len(value.encode()) > 253:
        return None
    if value != value.lower() or value.endswith("."):
        return None
    labels = value.split(".")
    for label in labels:
        if not HOST_LABEL_RE.fullmatch(label):
            return None
        if label.startswith("xn--"):
            return None
    final = labels[-1]
    if final.isdigit():
        return None
    if final.startswith("0x") and all(c in "0123456789abcdef" for c in final[2:]):
        return None
    return value


def canonical_mcp_endpoint(url):
    if not isinstance(url, str) or not url.startswith("https://"):
        return None
    if any(ord(c) < 0x21 or ord(c) > 0x7E for c in url):
        return None
    rest = url[len("https://"):]
    if "/" not in rest:
        return None
    authority, _, path = rest.partition("/")
    if path != "mcp":
        return None
    if any(ch in authority for ch in "@?#[]"):
        return None
    if authority.count(":") > 1:
        return None
    if ":" in authority:
        host, _, port_text = authority.partition(":")
        if not port_text or len(port_text) > 5 or port_text[0] == "0":
            return None
        if not port_text.isdigit():
            return None
        port = int(port_text)
        if not 1 <= port <= 65535 or port == 443:
            return None
    else:
        host, port = authority, 443
    if canonical_host(host) != host:
        return None
    return host, port


def validate_enrollment(obj, payload):
    if len(payload.encode("utf-8")) > 512:
        raise CaseError("enrollment payload exceeds 512 UTF-8 bytes")
    if not isinstance(obj, dict) or set(obj) != {"v", "url", "pins", "token"}:
        raise CaseError("enrollment must be a closed object with v, url, pins, token")
    if type(obj["v"]) is not int or obj["v"] != 1:
        raise CaseError("enrollment v must be the integer 1")
    endpoint = canonical_mcp_endpoint(obj["url"])
    if endpoint is None:
        raise CaseError("enrollment url is not a canonical https://H[:port]/mcp endpoint")
    pins = obj["pins"]
    if not isinstance(pins, list) or not 1 <= len(pins) <= 2 or len(set(pins)) != len(pins):
        raise CaseError("enrollment pins must contain 1 or 2 distinct pins")
    for pin in pins:
        match = PIN_RE.fullmatch(pin) if isinstance(pin, str) else None
        if match is None:
            raise CaseError("enrollment pin is not an RFC 7469 sha256/ pin")
        digest = base64.b64decode(match.group(1), validate=True)
        if len(digest) != 32 or base64.b64encode(digest).decode() != match.group(1):
            raise CaseError("enrollment pin does not decode to a padded 32-byte digest")
    token = obj["token"]
    if not isinstance(token, str) or not 32 <= len(token.encode("utf-8")) <= 128:
        raise CaseError("enrollment token must be 32..128 bytes")
    if any(ord(c) not in TOKEN_BYTES for c in token):
        raise CaseError("enrollment token must be printable ASCII without whitespace")
    return {"host": endpoint[0], "port": endpoint[1], "pins": pins, "token": token}


def validate_pair_secret(obj, expected_keys, kind):
    if not isinstance(obj, dict) or set(obj) != expected_keys:
        raise CaseError("{} must be a closed object with {}".format(kind, ", ".join(sorted(expected_keys))))
    if type(obj["v"]) is not int or obj["v"] != 1:
        raise CaseError("{} v must be the integer 1".format(kind))
    secret = obj["pairSecret"]
    if not isinstance(secret, str) or PAIR_SECRET_RE.fullmatch(secret) is None:
        raise CaseError("{} pairSecret must be 32 lowercase hex characters".format(kind))
    name = obj.get("clientName")
    if name is not None:
        if not isinstance(name, str) or not 1 <= len(name) <= 32:
            raise CaseError("clientName must be 1..32 characters")
        if any(ord(c) < 0x20 or ord(c) == 0x7F for c in name):
            raise CaseError("clientName must not contain control characters")
    return obj


def validate_response(obj, enrollment_check):
    if not isinstance(obj, dict) or "ok" not in obj or type(obj["ok"]) is not bool:
        raise CaseError("response must carry a boolean ok member")
    if obj["ok"]:
        status = obj.get("status")
        if status in {"pending", "denied", "expired"}:
            if not set(obj) <= {"ok", "status", "expiresIn"}:
                raise CaseError("{} response has unexpected members".format(status))
            if "expiresIn" in obj:
                value = obj["expiresIn"]
                if type(value) is not int or not 10 <= value <= 300:
                    raise CaseError("expiresIn must be an integer in 10..300")
            return {"status": status}
        if status == "approved":
            if set(obj) != {"ok", "status", "enrollment"}:
                raise CaseError("approved response must be {ok, status, enrollment}")
            return {"status": "approved", **enrollment_check(obj["enrollment"])}
        raise CaseError("unknown pairing status {!r}".format(status))
    if "status" in obj:
        raise CaseError("error response must not carry status")
    if not set(obj) <= {"ok", "code", "message"} or "code" not in obj:
        raise CaseError("error response must be {ok:false, code, message?}")
    if obj["code"] not in ERROR_CODES:
        raise CaseError("unknown pairing error code {!r}".format(obj["code"]))
    if "message" in obj:
        message = obj["message"]
        if not isinstance(message, str) or not 1 <= len(message) <= 160:
            raise CaseError("pairing error message must be 1..160 characters")
    return {"status": "error", "code": obj["code"]}


def load_schema(root, name):
    path = root / SCHEMA_DIR / name
    try:
        return strict_load(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError, CaseError) as exc:
        raise CaseError("{}: cannot load schema ({})".format(path, exc)) from exc


def check_schema(schema, instance, label, errors):
    try:
        validate_json(instance, schema, label)
        return True
    except SpecError as exc:
        errors.append(str(exc))
        return False


def run_case(schema, case, label, validator, errors):
    name = case.get("name", "<unnamed>")
    expect = case.get("expect")
    if expect not in {"valid", "invalid"}:
        errors.append("{}: {} has unknown expect {!r}".format(label, name, expect))
        return
    payload = case.get("payload")
    if not isinstance(payload, str):
        errors.append("{}: {} payload must be a string".format(label, name))
        return
    schema_errors = []
    schema_ok = check_schema(schema, strict_ok(payload, label, name, schema_errors), label, schema_errors)
    semantic_ok, value = False, None
    try:
        value = validator(strict_load(payload), payload)
        semantic_ok = True
    except (CaseError, json.JSONDecodeError, UnicodeDecodeError):
        pass
    accepted = schema_ok and semantic_ok
    if expect == "valid":
        if not accepted:
            detail = "; ".join(schema_errors) or "semantic rule rejected it"
            errors.append("{}: {} must be valid ({})".format(label, name, detail))
            return
        for key, expected in case.items():
            if key in {"name", "expect", "payload"}:
                continue
            actual = value.get(key)
            if actual != expected:
                errors.append("{}: {} field {!r} is {!r}, expected {!r}".format(
                    label, name, key, actual, expected))
    elif accepted:
        errors.append("{}: {} must be rejected but was accepted".format(label, name))


def strict_ok(payload, label, name, errors):
    try:
        return strict_load(payload)
    except (CaseError, json.JSONDecodeError, UnicodeDecodeError) as exc:
        errors.append("{}: {} is not strict JSON ({})".format(label, name, exc))
        return None


def check_canonical_wire(cases, label, errors):
    """Valid request/poll vectors must be the compact member order the phone emits."""
    for case in cases:
        if case.get("expect") != "valid":
            continue
        try:
            obj = strict_load(case["payload"])
        except (CaseError, json.JSONDecodeError, UnicodeDecodeError):
            continue
        expected = json.dumps(obj, separators=(",", ":"), ensure_ascii=False)
        if case["payload"] != expected:
            errors.append("{}: {} is not the canonical compact wire form".format(label, case["name"]))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=str(REPO))
    args = parser.parse_args(argv)
    root = Path(args.root).resolve()
    errors = []
    checked = 0
    try:
        enrollment_schema = load_schema(root, ENROLLMENT_SCHEMA)
        request_schema = load_schema(root, REQUEST_SCHEMA)
        poll_schema = load_schema(root, POLL_SCHEMA)
        response_schema = load_schema(root, RESPONSE_SCHEMA)
    except CaseError as exc:
        print("FAIL open-device-vectors: {}".format(exc))
        return 1

    try:
        enrollment = strict_load((root / ENROLLMENT_GOLDEN).read_text(encoding="utf-8"))
    except (OSError, CaseError, json.JSONDecodeError, UnicodeDecodeError) as exc:
        print("FAIL open-device-vectors: {}: {}".format(ENROLLMENT_GOLDEN, exc))
        return 1
    for case in enrollment.get("cases", []):
        run_case(enrollment_schema, case, ENROLLMENT_GOLDEN, validate_enrollment, errors)
        checked += 1

    try:
        pairing = strict_load((root / LAN_PAIR_GOLDEN).read_text(encoding="utf-8"))
    except (OSError, CaseError, json.JSONDecodeError, UnicodeDecodeError) as exc:
        print("FAIL open-device-vectors: {}: {}".format(LAN_PAIR_GOLDEN, exc))
        return 1

    request_cases = pairing.get("request", [])
    poll_cases = pairing.get("poll", [])
    response_cases = pairing.get("response", [])
    for case in request_cases:
        run_case(request_schema, case, LAN_PAIR_GOLDEN + ":request",
                 lambda obj, payload: validate_pair_secret(obj, {"v", "clientName", "pairSecret"}, "request"),
                 errors)
        checked += 1
    for case in poll_cases:
        run_case(poll_schema, case, LAN_PAIR_GOLDEN + ":poll",
                 lambda obj, payload: validate_pair_secret(obj, {"v", "pairSecret"}, "poll"),
                 errors)
        checked += 1
    for case in response_cases:
        run_case(response_schema, case, LAN_PAIR_GOLDEN + ":response", _response_validator, errors)
        checked += 1

    check_canonical_wire(request_cases, LAN_PAIR_GOLDEN + ":request", errors)
    check_canonical_wire(poll_cases, LAN_PAIR_GOLDEN + ":poll", errors)

    if errors:
        print("FAIL open-device-vectors: {} case(s) checked, {} error(s)".format(checked, len(errors)))
        for error in errors[:40]:
            print("      - " + error)
        return 1
    print("PASS open-device-vectors: {} cases across pdsh-enroll-v1 and pdsh-lan-pair-v1".format(checked))
    return 0


def _response_validator(obj, payload):
    return validate_response(obj, lambda value: validate_enrollment(value, json.dumps(
        value, separators=(",", ":"), ensure_ascii=False)))


if __name__ == "__main__":
    sys.exit(main())
