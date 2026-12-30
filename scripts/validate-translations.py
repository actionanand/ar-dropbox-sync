#!/usr/bin/env python3
"""Validate complete translations and positional Android format argument contracts."""
from pathlib import Path
from collections import Counter
import re
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1]
positional_argument = re.compile(r"%\d+\$[a-zA-Z]")

def read(path):
    nodes = ET.parse(path).getroot().findall("string")
    result = {n.attrib["name"]: "".join(n.itertext()) for n in nodes}
    assert len(result) == len(nodes), f"Duplicate resource: {path}"
    assert all(v.strip() for v in result.values()), f"Empty translation: {path}"
    return result

for module, filename in (("dropbox-sync-compose", "strings.xml"), ("dropbox-sync", "transfer_strings.xml")):
    resources = root / module / "src/main/res"
    base = read(resources / "values" / filename)
    for locale in ("values-ta", "values-sa"):
        path = resources / locale / filename
        translated = read(path)
        assert base.keys() == translated.keys(), f"{path}: missing {base.keys() - translated.keys()}, extra {translated.keys() - base.keys()}"
        for key, value in base.items():
            assert Counter(positional_argument.findall(value)) == Counter(positional_argument.findall(translated[key])), (
                f"{path}: format arguments differ for {key}"
            )
        print(f"{module}/{locale}: {len(translated)} complete string resources")
