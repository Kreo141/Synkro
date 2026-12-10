#!/usr/bin/env python3
"""
Synkro Contract Validation Suite (Task X-01)

Validates:
  1. All JSON Schema (Draft 2020-12) files under shared/schemas/*.schema.json
  2. OpenAPI 3.1.0 specification at shared/contracts/openapi.yaml (syntax, structure,
     unique operationIds, path parameter binding, internal & external $ref resolution,
     and strict openapi-spec-validator check when installed / in CI)
  3. All positive and negative JSON fixtures in shared/fixtures/json/manifest.json
     (ensuring 100% coverage of every schema file with >=1 valid and >=1 invalid fixture)
  4. All SBSP/1 golden binary fixtures under shared/fixtures/sbsp/

Runs cleanly offline with Python 3 + PyYAML, and automatically engages `jsonschema`
(Draft202012Validator + FormatChecker) and `openapi-spec-validator` when available
(required when `--strict-external` is passed in CI).
"""

from __future__ import annotations

import argparse
import datetime
import json
import pathlib
import re
import sys
import uuid
from typing import Any

import yaml

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
SHARED_DIR = SCRIPT_DIR.parent
SCHEMAS_DIR = SHARED_DIR / "schemas"
OPENAPI_PATH = SHARED_DIR / "contracts" / "openapi.yaml"
JSON_FIXTURES_DIR = SHARED_DIR / "fixtures" / "json"
SBSP_FIXTURES_DIR = SHARED_DIR / "fixtures" / "sbsp"

sys.path.insert(0, str(SCRIPT_DIR))
import generate_sbsp_fixtures  # noqa: E402


# ---------------------------------------------------------------------------
# Built-in JSON Schema Draft 2020-12 validator (zero external deps fallback)
# ---------------------------------------------------------------------------

RFC3339_RE = re.compile(
    r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$"
)


def _check_format(fmt: str, value: str) -> str | None:
    if fmt == "date-time":
        if not RFC3339_RE.match(value):
            return f"invalid RFC3339 date-time: {value!r}"
        try:
            datetime.datetime.fromisoformat(value.replace("Z", "+00:00"))
        except ValueError as exc:
            return f"invalid date-time {value!r}: {exc}"
    elif fmt == "uuid":
        try:
            uuid.UUID(value)
        except ValueError:
            return f"invalid uuid: {value!r}"
    return None


def _matches_type(expected: str, value: Any) -> bool:
    if expected == "null":
        return value is None
    if expected == "boolean":
        return isinstance(value, bool)
    if expected == "integer":
        return isinstance(value, int) and not isinstance(value, bool)
    if expected == "number":
        return isinstance(value, (int, float)) and not isinstance(value, bool)
    if expected == "string":
        return isinstance(value, str)
    if expected == "array":
        return isinstance(value, list)
    if expected == "object":
        return isinstance(value, dict)
    return False


def _resolve_ref(ref: str, root_doc: dict[str, Any], schema_store: dict[str, dict[str, Any]]) -> tuple[dict[str, Any], dict[str, Any]]:
    if ref.startswith("#/"):
        target_root = root_doc
        pointer = ref[2:]
    elif "#/" in ref:
        file_part, pointer = ref.split("#/", 1)
        fname = pathlib.Path(file_part).name
        if fname not in schema_store:
            raise ValueError(f"Unresolved external schema file: {ref}")
        target_root = schema_store[fname]
    else:
        raise ValueError(f"Unsupported $ref format: {ref}")

    node: Any = target_root
    for part in pointer.split("/"):
        part = part.replace("~1", "/").replace("~0", "~")
        if not isinstance(node, dict) or part not in node:
            raise ValueError(f"Unresolved JSON pointer {ref}")
        node = node[part]
    return node, target_root


def validate_builtin(
    instance: Any,
    schema: dict[str, Any],
    root_doc: dict[str, Any],
    schema_store: dict[str, dict[str, Any]],
    path: str = "$",
) -> list[str]:
    errors: list[str] = []

    if "$ref" in schema:
        target, target_root = _resolve_ref(schema["$ref"], root_doc, schema_store)
        errors.extend(validate_builtin(instance, target, target_root, schema_store, path))

    if "allOf" in schema:
        for subschema in schema["allOf"]:
            errors.extend(validate_builtin(instance, subschema, root_doc, schema_store, path))

    if "if" in schema:
        if_errs = validate_builtin(instance, schema["if"], root_doc, schema_store, path)
        if not if_errs:
            if "then" in schema:
                errors.extend(validate_builtin(instance, schema["then"], root_doc, schema_store, path))
        elif "else" in schema:
            errors.extend(validate_builtin(instance, schema["else"], root_doc, schema_store, path))

    if "const" in schema and instance != schema["const"]:
        errors.append(f"{path}: expected const {schema['const']!r}, got {instance!r}")

    if "enum" in schema and instance not in schema["enum"]:
        errors.append(f"{path}: value {instance!r} not in enum {schema['enum']!r}")

    if "type" in schema:
        allowed_types = schema["type"] if isinstance(schema["type"], list) else [schema["type"]]
        if not any(_matches_type(t, instance) for t in allowed_types):
            errors.append(f"{path}: expected type {allowed_types}, got {type(instance).__name__} ({instance!r})")
            return errors  # Stop deeper checks if type itself is wrong

    if isinstance(instance, str):
        if "minLength" in schema and len(instance) < schema["minLength"]:
            errors.append(f"{path}: string length {len(instance)} < minLength {schema['minLength']}")
        if "maxLength" in schema and len(instance) > schema["maxLength"]:
            errors.append(f"{path}: string length {len(instance)} > maxLength {schema['maxLength']}")
        if "pattern" in schema and not re.search(schema["pattern"], instance):
            errors.append(f"{path}: string {instance!r} does not match pattern {schema['pattern']!r}")
        if "format" in schema:
            fmt_err = _check_format(schema["format"], instance)
            if fmt_err:
                errors.append(f"{path}: {fmt_err}")

    if isinstance(instance, (int, float)) and not isinstance(instance, bool):
        if "minimum" in schema and instance < schema["minimum"]:
            errors.append(f"{path}: value {instance} < minimum {schema['minimum']}")
        if "maximum" in schema and instance > schema["maximum"]:
            errors.append(f"{path}: value {instance} > maximum {schema['maximum']}")

    if isinstance(instance, list) and "items" in schema and isinstance(schema["items"], dict):
        for idx, item in enumerate(instance):
            errors.extend(validate_builtin(item, schema["items"], root_doc, schema_store, f"{path}[{idx}]"))

    if isinstance(instance, dict):
        for req_key in schema.get("required", []):
            if req_key not in instance:
                errors.append(f"{path}: missing required property {req_key!r}")

        props = schema.get("properties", {})
        addl = schema.get("additionalProperties", True)
        for key, val in instance.items():
            if key in props:
                errors.extend(validate_builtin(val, props[key], root_doc, schema_store, f"{path}.{key}"))
            elif addl is False:
                errors.append(f"{path}: unexpected additional property {key!r}")
            elif isinstance(addl, dict):
                errors.extend(validate_builtin(val, addl, root_doc, schema_store, f"{path}.{key}"))

    return errors


# ---------------------------------------------------------------------------
# OpenAPI 3.1 structural & reference checks
# ---------------------------------------------------------------------------

def validate_openapi(schema_store: dict[str, dict[str, Any]], strict_external: bool) -> list[str]:
    errors: list[str] = []
    if not OPENAPI_PATH.exists():
        return [f"Missing OpenAPI spec: {OPENAPI_PATH}"]

    doc = yaml.safe_load(OPENAPI_PATH.read_text(encoding="utf-8"))
    if not isinstance(doc, dict):
        return ["openapi.yaml did not parse as a mapping"]

    if doc.get("openapi") != "3.1.0":
        errors.append(f"Expected openapi: 3.1.0, got {doc.get('openapi')!r}")

    for top_key in ("info", "paths", "components"):
        if top_key not in doc:
            errors.append(f"openapi.yaml missing required top-level key {top_key!r}")

    seen_op_ids: set[str] = set()
    http_methods = {"get", "put", "post", "delete", "options", "head", "patch", "trace"}

    paths = doc.get("paths", {})
    for path_key, path_item in paths.items():
        if not path_key.startswith("/"):
            errors.append(f"Path must start with '/': {path_key}")
        if not isinstance(path_item, dict):
            errors.append(f"Path item must be object: {path_key}")
            continue

        path_template_params = set(re.findall(r"\{([^}]+)\}", path_key))
        path_level_params = {
            p["name"]: p for p in path_item.get("parameters", []) if isinstance(p, dict) and "name" in p
        }

        for method, op in path_item.items():
            if method.lower() not in http_methods:
                continue
            op_id = op.get("operationId")
            if not op_id:
                errors.append(f"{method.upper()} {path_key}: missing operationId")
            elif op_id in seen_op_ids:
                errors.append(f"Duplicate operationId: {op_id}")
            else:
                seen_op_ids.add(op_id)

            if not op.get("responses"):
                errors.append(f"{method.upper()} {path_key}: missing responses")

            op_params = dict(path_level_params)
            for p in op.get("parameters", []):
                if isinstance(p, dict) and "name" in p:
                    op_params[p["name"]] = p
            for tpl_param in path_template_params:
                if tpl_param not in op_params:
                    errors.append(f"{method.upper()} {path_key}: path template {{{tpl_param}}} not declared in parameters")
                elif op_params[tpl_param].get("in") != "path" or op_params[tpl_param].get("required") is not True:
                    errors.append(f"{method.upper()} {path_key}: path param {{{tpl_param}}} must have in=path and required=true")

    # Recursively check every $ref in openapi.yaml
    ref_count = 0

    def walk_refs(node: Any, loc: str) -> None:
        nonlocal ref_count
        if isinstance(node, dict):
            if "$ref" in node and isinstance(node["$ref"], str):
                ref = node["$ref"]
                ref_count += 1
                try:
                    _resolve_ref(ref, doc, schema_store)
                except ValueError as exc:
                    errors.append(f"{loc}: {exc}")
            for k, v in node.items():
                walk_refs(v, f"{loc}.{k}")
        elif isinstance(node, list):
            for idx, item in enumerate(node):
                walk_refs(item, f"{loc}[{idx}]")

    walk_refs(doc, "openapi")

    # External openapi-spec-validator check when installed
    try:
        from openapi_spec_validator import validate as oas_validate  # type: ignore

        oas_validate(doc, base_uri=OPENAPI_PATH.resolve().as_uri())
        print(f"OK   openapi-spec-validator passed on {OPENAPI_PATH.name} ({len(paths)} paths, {ref_count} $refs)")
    except ImportError:
        if strict_external:
            errors.append("--strict-external specified, but openapi-spec-validator is not installed")
        else:
            print(f"OK   OpenAPI 3.1 structural & $ref check passed ({len(paths)} paths, {len(seen_op_ids)} ops, {ref_count} $refs; external validator skipped locally)")
    except Exception as exc:
        errors.append(f"openapi-spec-validator failed: {exc}")

    return errors


# ---------------------------------------------------------------------------
# JSON Schema & Fixture validation
# ---------------------------------------------------------------------------

def validate_schemas_and_fixtures(strict_external: bool) -> tuple[dict[str, dict[str, Any]], list[str]]:
    errors: list[str] = []
    schema_store: dict[str, dict[str, Any]] = {}

    schema_files = sorted(SCHEMAS_DIR.glob("*.schema.json"))
    if not schema_files:
        return {}, [f"No schema files found in {SCHEMAS_DIR}"]

    for sf in schema_files:
        try:
            doc = json.loads(sf.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            errors.append(f"{sf.name}: invalid JSON: {exc}")
            continue
        if doc.get("$schema") != "https://json-schema.org/draft/2020-12/schema":
            errors.append(f"{sf.name}: unexpected $schema {doc.get('$schema')!r}")
        if not doc.get("$id"):
            errors.append(f"{sf.name}: missing $id")
        schema_store[sf.name] = doc

    # Optional strict external Draft 2020-12 meta-schema + fixture validation
    ext_validator_cls = None
    ext_format_checker = None
    ext_registry = None
    try:
        from jsonschema import Draft202012Validator  # type: ignore
        from referencing import Registry, Resource  # type: ignore

        resources = []
        for fname, doc in schema_store.items():
            Draft202012Validator.check_schema(doc)
            resources.append((doc["$id"], Resource.from_contents(doc)))
        ext_registry = Registry().with_resources(resources)
        ext_validator_cls = Draft202012Validator
        ext_format_checker = Draft202012Validator.FORMAT_CHECKER
        print(f"OK   jsonschema Draft202012 meta-schema check passed for {len(schema_store)} schemas")
    except ImportError:
        if strict_external:
            errors.append("--strict-external specified, but jsonschema/referencing is not installed")
        else:
            print(f"OK   Loaded {len(schema_store)} JSON Schema Draft 2020-12 files (built-in validator active)")
    except Exception as exc:
        errors.append(f"Draft202012 meta-schema check failed: {exc}")

    # Load fixture manifest
    manifest_path = JSON_FIXTURES_DIR / "manifest.json"
    if not manifest_path.exists():
        errors.append(f"Missing fixture manifest: {manifest_path}")
        return schema_store, errors

    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    valid_coverage: set[str] = set()
    invalid_coverage: set[str] = set()

    for case in manifest.get("cases", []):
        schema_name = case["schema"]
        pointer = case.get("pointer")  # e.g. "#/$defs/BatteryStatus" or None for root schema
        fixture_rel = case["fixture"]
        expect_valid = case["expect_valid"]
        fixture_path = JSON_FIXTURES_DIR / fixture_rel

        if schema_name not in schema_store:
            errors.append(f"Fixture {fixture_rel}: unknown schema {schema_name}")
            continue
        if not fixture_path.exists():
            errors.append(f"Missing fixture file: {fixture_path}")
            continue

        root_doc = schema_store[schema_name]
        if pointer:
            target_schema, target_root = _resolve_ref(pointer, root_doc, schema_store)
        else:
            target_schema, target_root = root_doc, root_doc

        payload = json.loads(fixture_path.read_text(encoding="utf-8"))

        # 1. Built-in validator
        builtin_errs = validate_builtin(payload, target_schema, target_root, schema_store)
        if expect_valid and builtin_errs:
            errors.append(f"FAIL [valid fixture rejected] {fixture_rel} ({schema_name}{pointer or ''}): {builtin_errs}")
        elif not expect_valid and not builtin_errs:
            errors.append(f"FAIL [invalid fixture accepted] {fixture_rel} ({schema_name}{pointer or ''}): expected validation failure")

        # 2. External jsonschema Draft202012Validator (when installed)
        if ext_validator_cls is not None:
            wrapper = {"$ref": f"{root_doc['$id']}{pointer or ''}"}
            validator = ext_validator_cls(wrapper, registry=ext_registry, format_checker=ext_format_checker)
            ext_errs = [e.message for e in validator.iter_errors(payload)]
            if expect_valid and ext_errs:
                errors.append(f"FAIL [jsonschema valid fixture rejected] {fixture_rel}: {ext_errs}")
            elif not expect_valid and not ext_errs:
                errors.append(f"FAIL [jsonschema invalid fixture accepted] {fixture_rel}: expected validation failure")

        if expect_valid:
            valid_coverage.add(schema_name)
        else:
            invalid_coverage.add(schema_name)

    # Enforce Task X-01 coverage rule: every schema must have >=1 valid AND >=1 invalid fixture
    for schema_name in sorted(schema_store):
        if schema_name not in valid_coverage:
            errors.append(f"Coverage gap: {schema_name} has no valid fixture in manifest.json")
        if schema_name not in invalid_coverage:
            errors.append(f"Coverage gap: {schema_name} has no invalid fixture in manifest.json")

    if not errors:
        print(
            f"OK   Validated {len(manifest.get('cases', []))} JSON fixtures "
            f"({len(valid_coverage)}/{len(schema_store)} schemas valid-covered, "
            f"{len(invalid_coverage)}/{len(schema_store)} schemas invalid-covered)"
        )

    return schema_store, errors


def main() -> int:
    parser = argparse.ArgumentParser(description="Validate Synkro OpenAPI, JSON Schemas, and SBSP/1 fixtures.")
    parser.add_argument(
        "--strict-external",
        action="store_true",
        help="Require external jsonschema + openapi-spec-validator packages (enabled in CI).",
    )
    args = parser.parse_args()

    all_errors: list[str] = []

    print("=== 1. Validating JSON Schemas & Positive/Negative Fixtures ===")
    schema_store, schema_errors = validate_schemas_and_fixtures(args.strict_external)
    all_errors.extend(schema_errors)

    print("\n=== 2. Validating OpenAPI 3.1 Specification ===")
    all_errors.extend(validate_openapi(schema_store, args.strict_external))

    print("\n=== 3. Validating SBSP/1 Golden Binary Fixtures ===")
    sbsp_rc = generate_sbsp_fixtures.verify_fixtures(SBSP_FIXTURES_DIR)
    if sbsp_rc != 0:
        all_errors.append("SBSP/1 binary fixture verification failed")

    if all_errors:
        print("\n=== CONTRACT VALIDATION FAILED ===", file=sys.stderr)
        for err in all_errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print("\n=== ALL CONTRACT CHECKS PASSED ===")
    return 0


if __name__ == "__main__":
    sys.exit(main())
