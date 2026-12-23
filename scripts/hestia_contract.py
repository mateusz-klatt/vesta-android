#!/usr/bin/env python3
"""Reproduce the pinned OpenAPI subset for Vesta's Android connection flow.

Alarm and money paths are optional additions, each from a later Hestia revision. Existing operations
and schemas stay as pinned from ``--revision`` and are never rewritten from a later source.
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
# Added verbatim from later revisions. Paths only; shared schemas that are already pinned stay put.
LATER_PATHS = {
    # Hestia 0.103.0
    "alarm": (
        "/api/alarm/events",
        "/api/alarm/events/ack",
        "/api/alarm/events/ack-all",
        "/api/alarm/mode",
        "/api/alarm/presence",
        "/api/alarm/push-token",
        "/api/alarm/settings",
        "/api/alarm/status",
    ),
    # Hestia 0.110.0
    "money": ("/api/budget/analytics/money",),
    # Since Hestia 0.104.0
    "members": ("/api/alarm/members/leave-out",),
}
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


def add_later_paths(document, name, source, revision):
    if not re.fullmatch(r"[a-f0-9]{40}", revision):
        raise ValueError(f"--{name}-revision must be a full lowercase 40-character Hestia commit SHA")
    upstream = json.loads(source)
    paths = document["paths"]
    schemas = document["components"]["schemas"]
    added = {}
    for path in LATER_PATHS[name]:
        if path in paths:
            raise ValueError(f"Path is already pinned: {path}")
        try:
            added[path] = upstream["paths"][path]
        except KeyError:
            raise ValueError(f"Missing OpenAPI path: {path}") from None
    pending = list(schema_refs(added))
    while pending:
        ref = pending.pop()
        try:
            schema = upstream["components"]["schemas"][ref]
        except KeyError:
            raise ValueError(f"Missing OpenAPI schema: {ref}") from None
        if ref in schemas:
            if schemas[ref] != schema:
                raise ValueError(f"Pinned schema differs from the {name} source: {ref}")
            continue
        schemas[ref] = schema
        pending.extend(schema_refs(schema))
    paths.update(added)
    document["x-hestia-source"][f"{name}Commit"] = revision
    document["x-hestia-source"][f"{name}Path"] = "docs/api/openapi.json"
    document["x-hestia-source"][f"{name}Sha256"] = hashlib.sha256(source).hexdigest()


def connection_contract(source, revision, later):
    if not re.fullmatch(r"[a-f0-9]{40}", revision):
        raise ValueError("--revision must be a full lowercase 40-character Hestia commit SHA")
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
    for name, (later_source, later_revision) in later.items():
        add_later_paths(document, name, later_source, later_revision)
    return (json.dumps(document, indent=2, sort_keys=True, ensure_ascii=False) + "\n").encode()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="Local copy of Hestia's original OpenAPI JSON")
    parser.add_argument("--revision", required=True, help="Exact Hestia commit of the source file")
    for name in LATER_PATHS:
        parser.add_argument(f"--{name}-source", type=Path, help=f"Later Hestia OpenAPI used only for {name} paths")
        parser.add_argument(f"--{name}-revision", help=f"Exact Hestia commit of --{name}-source")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    parser.add_argument("--check", action="store_true", help="Fail if the pinned output differs")
    args = parser.parse_args()

    try:
        later = {}
        for name in LATER_PATHS:
            source, revision = getattr(args, f"{name}_source"), getattr(args, f"{name}_revision")
            if (source is None) != (revision is None):
                raise ValueError(f"--{name}-source and --{name}-revision must be given together")
            if source is not None:
                later[name] = (source.read_bytes(), revision)
        expected = connection_contract(args.source.read_bytes(), args.revision, later)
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
