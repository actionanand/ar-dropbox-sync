#!/usr/bin/env python3
"""Validate complete translations and positional Android format argument contracts."""
from pathlib import Path
from collections import Counter
import re
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1] / "dropbox-sync-compose/src/main/res"

def read(path):
    nodes = ET.parse(path).getroot().findall("string")
    result = {n.attrib["name"]: "".join(n.itertext()) for n in nodes}
    assert len(result) == len(nodes), f"Duplicate resource: {path}"
    assert all(v.strip() for v in result.values()), f"Empty translation: {path}"
    return result

base = read(root / "values/strings.xml")
for directory in sorted(root.glob("values-*")):
    path = directory / "strings.xml"
    if not path.exists():
        continue
    translated = read(path)
    assert base.keys() == translated.keys(), f"{path}: missing {base.keys() - translated.keys()}, extra {translated.keys() - base.keys()}"
    for key, value in base.items():
        signature = lambda s: Counter(re.findall(r"%\\d+\\$[a-zA-Z]", s))
        assert signature(value) == signature(translated[key]), f"{path}: format arguments differ for {key}"
    print(f"{directory.name}: {len(translated)} complete string resources")
for required in ("values-ta", "values-sa"):
    assert (root / required / "strings.xml").is_file(), f"Missing {required}"
