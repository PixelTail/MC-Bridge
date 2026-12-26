"""Translate small public API selections through mapping files supplied by the build."""

from __future__ import annotations

import csv
import io
import re
from pathlib import Path
from zipfile import ZipFile

PRIMITIVE = {
    "boolean": "Z", "byte": "B", "char": "C", "short": "S", "int": "I",
    "long": "J", "double": "D", "float": "F", "void": "V",
}
_OBJECT = re.compile(r"L([^;]+);")
_LINES = re.compile(r"^\d+:\d+:")


def descriptor(type_name: str, classes: dict[str, str]) -> str:
    """Convert a Java type (including arrays) to a raw JVM descriptor."""
    if type_name.endswith("[]"):
        return "[" + descriptor(type_name[:-2], classes)
    if type_name in PRIMITIVE:
        return PRIMITIVE[type_name]
    internal = type_name.replace(".", "/")
    return "L" + classes.get(internal, internal) + ";"


def translate_desc(desc: str, classes: dict[str, str]) -> str:
    """Replace object names only, leaving primitive letters and array rank intact."""
    return _OBJECT.sub(lambda m: "L" + classes.get(m[1], m[1]) + ";", desc)


def mojang_classes(path: Path) -> dict[str, str]:
    """Mojang's server_mappings file maps readable names to distribution names."""
    result = {}
    with path.open(encoding="utf-8") as source:
        for row in source:
            if row.startswith((" ", "#")) or " -> " not in row:
                continue
            name, raw = row.rstrip().split(" -> ")
            result[name.replace(".", "/")] = raw.rstrip(":").replace(".", "/")
    if not result:
        raise ValueError(f"No Mojang class mappings found in {path.name}")
    return result


def mojang_members(path: Path, classes: dict[str, str], owners) -> dict[tuple, str]:
    """Read only declarations for the inspected owner hierarchy, including exact overloads."""
    names = {}
    owner = None
    with path.open(encoding="utf-8") as source:
        for row in source:
            if row.startswith("#") or not row.strip():
                continue
            if not row.startswith(" "):
                owner = classes.get(row.split(" -> ", 1)[0].replace(".", "/"))
                continue
            if owner not in owners:
                continue
            declaration, raw = row.strip().rsplit(" -> ", 1)
            dtype, symbol = _LINES.sub("", declaration).split(" ", 1)
            desc = descriptor(dtype, classes)
            if "(" in symbol:
                name, params = symbol.split("(", 1)
                params = params.split(")", 1)[0]
                args = "".join(descriptor(p, classes) for p in params.split(",") if p)
                desc = "(" + args + ")" + desc
            else:
                name = symbol
            # Inlined line-number entries can mention another class's method.
            if "." not in name:
                names[owner, raw, desc] = name
    return names


def read_intermediary(path: Path, owners):
    """Read intermediary Tiny 2, retaining members only on the requested types."""
    classes, members = {}, {}
    with path.open(encoding="utf-8") as source:
        header = next(source, "").rstrip().split("\t")
        if (len(header) < 5 or header[:2] != ["tiny", "2"]
                or header[3] != "official" or "intermediary" not in header):
            raise ValueError("Expected a Tiny 2 official -> intermediary table")
        off = header.index("intermediary") - 3
        owner = None
        for row in source:
            if row.startswith("c\t"):
                columns = row.rstrip().split("\t")
                owner = columns[1]
                classes[owner] = columns[1 + off]
            elif owner in owners and row.startswith(("\tm\t", "\tf\t")):
                columns = row.rstrip().split("\t")
                members[owner, columns[3], columns[2]] = columns[3 + off]
    return classes, members


def read_srg(path: Path, owners=None):
    """Support MCPConfig TSRG 1 and TSRG 2 obf/srg/id. Fields omit descriptors."""
    classes, members = {}, {}
    with path.open(encoding="utf-8") as source:
        owner = None
        for row in source:
            if row.startswith("tsrg2 "):
                if row.split()[1:3] != ["obf", "srg"]:
                    raise ValueError("Expected a TSRG2 obf -> srg table")
            elif row.startswith(("#", "\t\t")) or not row.strip():
                continue
            elif not row.startswith("\t"):
                owner, named, *_ = row.split()
                classes[owner] = named
            elif owners is not None and owner in owners:
                columns = row.split()
                if columns[1].startswith("("):
                    members[owner, columns[0], columns[1]] = columns[2]
                else:
                    members[owner, columns[0], ""] = columns[1]
    return classes, members


def fields_with_descriptors(members, api):
    """Join descriptor-less SRG field names to exact fields in the local game JAR."""
    for cls in api.values():
        for member in cls.members:
            if member.field and (name := members.get((member.owner, member.name, ""))):
                members[member.owner, member.name, member.desc] = name


def legacy_members(path: Path, symbols: dict) -> dict:
    """Translate public SRG declarations via MCP snapshot CSVs for pre-Mojmap releases."""
    readable = {}
    with ZipFile(path) as archive:
        for entry in ("fields.csv", "methods.csv"):
            with io.TextIOWrapper(archive.open(entry), encoding="utf-8-sig") as stream:
                for row in csv.DictReader(stream):
                    readable[row["searge"]] = row["name"]
    return {key: readable.get(srg, srg) for key, srg in symbols.items()}
