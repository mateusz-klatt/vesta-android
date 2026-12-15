#!/usr/bin/env python3
"""Reproduce the pinned OpenAPI subset for Vesta's Android connection flow.

Alarm paths are optional additions from a later Hestia revision. Existing operations and
schemas stay as pinned from ``--revision`` and are never rewritten from the alarm source.
"""

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path


OPERATIONS = {
    "/api/auth/device-token": "post",
    "/api/budget/receipts/list": "post",
    "/api/budget/receipts/detail": "get",
    "/api/budget/receipts/parse-text": "post",
    "/api/budget/receipts/confirm": "post",
    "/api/budget/receipts/attach-evidence": "post",
    "/api/budget/receipts/delete": "post",
    "/api/budget/analytics/monthly-budget": "get",
    "/api/budget/analytics/monthly-budget/charts": "get",
    "/api/budget/analytics/overview": "get",
    "/api/budget/analytics/categories": "get",
    "/api/budget/analytics/transactions": "get",
    "/api/budget/status": "get",
    "/api/auth/features": "get",
    "/api/auth/qr-redeem": "post",
    "/api/budget/receipts/device-token/revoke": "post",
    "/api/budget/receipts/device-token/transaction-search": "post",
    "/api/calendars/instances": "get",
    "/api/login": "post",
    "/api/me/capabilities": "get",
    "/api/whoami": "get",
    "/api/discovery": "get",
    "/api/events": "get",
    "/api/logout": "post",
    "/api/control": "post",
    "/api/ir": "post",
    "/api/scene": "post",
}
# Added verbatim from Hestia 0.103.0. Paths only; shared schemas that are already pinned stay put.
ALARM_PATHS = (
    "/api/alarm/events",
    "/api/alarm/events/ack",
    "/api/alarm/events/ack-all",
    "/api/alarm/mode",
    "/api/alarm/presence",
    "/api/alarm/push-token",
    "/api/alarm/settings",
    "/api/alarm/status",
)
SCHEMA_REF = re.compile(r"#/components/schemas/([A-Za-z0-9_.-]+)")
DEFAULT_OUTPUT = Path(__file__).resolve().parents[1] / "contracts/hestia-connection.openapi.json"


def schema_refs(node):
    if isinstance(node, dict):
        for key, value in node.items():
            if key == "$ref":
                match = SCHEMA_REF.fullmatch(value) if isinstance(value, str) else None
                if match is None:
                    raise ValueError(f"Unsupported OpenAPI reference: {value!r}")
                yield match[1]
            else:
                yield from schema_refs(value)
    elif isinstance(node, list):
        for entry in node:
            yield from schema_refs(entry)


def add_alarm_paths(document, alarm_upstream, alarm_revision, alarm_source):
    if not re.fullmatch(r"[a-f0-9]{40}", alarm_revision):
        raise ValueError("--alarm-revision must be a full lowercase 40-character Hestia commit SHA")
    paths = document["paths"]
    schemas = document["components"]["schemas"]
    added = {}
    for path in ALARM_PATHS:
        if path in paths:
            raise ValueError(f"Alarm path is already pinned: {path}")
        try:
            added[path] = alarm_upstream["paths"][path]
        except KeyError:
            raise ValueError(f"Missing OpenAPI path: {path}") from None
    pending = list(schema_refs(added))
    while pending:
        name = pending.pop()
        try:
            schema = alarm_upstream["components"]["schemas"][name]
        except KeyError:
            raise ValueError(f"Missing OpenAPI schema: {name}") from None
        if name in schemas:
            if schemas[name] != schema:
                raise ValueError(f"Pinned schema differs from the alarm source: {name}")
            continue
        schemas[name] = schema
        pending.extend(schema_refs(schema))
    paths.update(added)
    document["x-hestia-source"]["alarmCommit"] = alarm_revision
    document["x-hestia-source"]["alarmPath"] = "docs/api/openapi.json"
    document["x-hestia-source"]["alarmSha256"] = hashlib.sha256(alarm_source).hexdigest()


def connection_contract(source, revision, alarm_source=None, alarm_revision=None):
    if not re.fullmatch(r"[a-f0-9]{40}", revision):
        raise ValueError("--revision must be a full lowercase 40-character Hestia commit SHA")
    if (alarm_source is None) != (alarm_revision is None):
        raise ValueError("--alarm-source and --alarm-revision must be given together")
    upstream = json.loads(source)
    paths = {}
    for path, method in OPERATIONS.items():
        try:
            paths[path] = {method: upstream["paths"][path][method]}
        except KeyError:
            raise ValueError(f"Missing OpenAPI operation: {method.upper()} {path}") from None

    schemas = {}
    pending = list(schema_refs(paths))
    while pending:
        name = pending.pop()
        if name in schemas:
            continue
        try:
            schema = upstream["components"]["schemas"][name]
        except KeyError:
            raise ValueError(f"Missing OpenAPI schema: {name}") from None
        schemas[name] = schema
        pending.extend(schema_refs(schema))

    document = {
        "openapi": upstream["openapi"],
        "info": {
            "title": f'{upstream["info"]["title"]} — Vesta Android connection',
            "version": upstream["info"]["version"],
        },
        "paths": paths,
        "components": {"schemas": schemas},
        "x-hestia-source": {
            "commit": revision,
            "path": "docs/api/openapi.json",
            "sha256": hashlib.sha256(source).hexdigest(),
        },
    }
    if alarm_source is not None:
        add_alarm_paths(document, json.loads(alarm_source), alarm_revision, alarm_source)
    return (json.dumps(document, indent=2, sort_keys=True, ensure_ascii=False) + "\n").encode()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="Local copy of Hestia's original OpenAPI JSON")
    parser.add_argument("--revision", required=True, help="Exact Hestia commit of the source file")
    parser.add_argument("--alarm-source", type=Path, help="Later Hestia OpenAPI used only for alarm paths")
    parser.add_argument("--alarm-revision", help="Exact Hestia commit of --alarm-source")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    parser.add_argument("--check", action="store_true", help="Fail if the pinned output differs")
    args = parser.parse_args()

    try:
        alarm_source = args.alarm_source.read_bytes() if args.alarm_source else None
        expected = connection_contract(args.source.read_bytes(), args.revision, alarm_source, args.alarm_revision)
        if args.check:
            if args.output.read_bytes() != expected:
                raise ValueError(f"Pinned OpenAPI subset differs: {args.output}")
        else:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_bytes(expected)
    except (OSError, ValueError, TypeError, KeyError) as error:
        print(f"hestia_contract: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
