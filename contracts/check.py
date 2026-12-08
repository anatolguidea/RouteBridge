"""Validate the versioned schemas and local reference targets."""

import json
from pathlib import Path
from jsonschema import Draft202012Validator, FormatChecker
import yaml

ROOT = Path(__file__).resolve().parent


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def validate_refs(node, root):
    if isinstance(node, list):
        for child in node:
            validate_refs(child, root)
    elif isinstance(node, dict):
        if "$ref" in node:
            reference = node["$ref"]
            if reference.startswith("#/"):
                child = root
                for name in reference[2:].split("/"):
                    child = child[name.replace("~1", "/").replace("~0", "~")]
            elif reference.startswith("./"):
                Draft202012Validator.check_schema(read(ROOT / reference[2:]))
        for child in node.values():
            validate_refs(child, root)


def main():
    incoming = read(ROOT / "import-batch.schema.json")
    mapped = read(ROOT / "mapped-import-batch.schema.json")
    solver = read(ROOT / "solver-request.schema.json")
    for schema in (incoming, mapped, solver):
        Draft202012Validator.check_schema(schema)
    example = read(ROOT.parent / "fixtures" / "import-batch.json")
    validator = Draft202012Validator(incoming, format_checker=FormatChecker())
    validator.validate(example)
    del example["items"][0]["source_revision"]
    assert not validator.is_valid(example), "A push without source revision should fail schema validation"
    mapped_validator = Draft202012Validator(mapped)
    mapped_example = {"schema_version": "mapped-1", "mapping_version": 1, "records": [{"document": {"id": "00042"}}]}
    mapped_validator.validate(mapped_example)
    assert not mapped_validator.is_valid({**mapped_example, "mapping_version": 0})
    assert not mapped_validator.is_valid({**mapped_example, "records": []})
    openapi = yaml.safe_load((ROOT / "openapi.yaml").read_text(encoding="utf-8"))
    assert openapi["openapi"] == "3.1.0" and len(openapi["paths"]) >= 20
    validate_refs(openapi, openapi)
    print(f"Validated three JSON Schemas, examples, and {len(openapi['paths'])} OpenAPI paths")


if __name__ == "__main__":
    main()

