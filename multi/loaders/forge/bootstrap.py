"""Select one Forge-family dedicated server adapter and emit its loader metadata."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import re


_ROOT = Path(__file__).resolve().parent
_ID = "pixeltail_whitelist"
_NAME = "PixelTail Whitelist Bridge"
_DESCRIPTION = "Dedicated server bridge for whitelist management and server telemetry."
_VERSION = re.compile(r"[0-9]+(?:\.[0-9]+)*(?:[-+][A-Za-z0-9_.-]+)?")
# FML major, server lifecycle package, player and tick API.
_FORGE = {
    "1.12.2": (14, None, None),
    "1.13.2": (25, "forge13", "forge13"),
    "1.14.4": (28, "forge13", "forge14"),
    "1.15.2": (31, "forge13", "forge14"),
    "1.16.5": (36, "forge13", "forge14"),
    "1.17.1": (37, "forge17", "forge14"),
    "1.18.2": (40, "forge18", "forge14"),
    "1.19.2": (43, "forge18", "forge19"),
    "1.19.4": (45, "forge18", "forge19"),
    "1.20.1": (47, "forge18", "forge19"),
    "1.20.6": (50, "forge18", "forge206"),
}
_NEOFORGE = {"1.21.1", "1.21.11", "26.1.2", "26.2", "26.3", "26.4.1"}


def _sources(mc: str, loader: str) -> list[Path]:
    files = [_ROOT / "common/BridgeEvents.java"]
    if loader == "neoforge" and mc in _NEOFORGE:
        files.append(_ROOT / "neoforge/NeoForgeMod.java")
        if mc == "26.4.1":
            files.append(_ROOT / "neoforge/NeoForgeCommands.java")
        return files
    if loader != "forge" or mc not in _FORGE:
        raise ValueError(f"Unsupported Forge-family target: {loader} {mc}")
    if mc == "1.12.2":
        return [*files, _ROOT / "forge12/ForgeMod.java"]
    _, lifecycle, game = _FORGE[mc]
    return [*files, _ROOT / "forge/ForgeMod.java",
            _ROOT / lifecycle / "ServerEvents.java", _ROOT / game / "GameEvents.java"]


def _classpath(manifest: dict) -> list[Path]:
    """Relative installer paths are resolved from server_root beside the manifest."""
    base = Path(manifest.get("server_root", "server"))
    if not base.is_absolute() and manifest.get("_path"):
        base = Path(manifest["_path"]).resolve().parent / base
    hashes = manifest.get("sha256")
    if manifest.get("schema") == 1 and not isinstance(hashes, dict):
        raise ValueError("Missing Forge installation checksums")
    if hashes is not None:
        if not base.is_absolute():
            raise ValueError("Provide an absolute server_root or the manifest file as _path")
        base = base.resolve()
    paths = []
    for item in manifest["classpath"]:
        entry = Path(item)
        if not entry.is_absolute():
            if not base.is_absolute():
                raise ValueError("Provide an absolute server_root or the manifest file as _path")
            entry = base / entry
        if not entry.is_file() or entry.suffix.lower() != ".jar":
            raise FileNotFoundError(entry)
        entry = entry.resolve()
        if hashes is not None:
            name = entry.relative_to(base).as_posix()
            digest = hashlib.sha256()
            with entry.open("rb") as handle:
                for chunk in iter(lambda: handle.read(1024 * 1024), b""):
                    digest.update(chunk)
            if digest.hexdigest() != hashes.get(name):
                raise ValueError(f"Forge input mismatch: {name}")
        paths.append(entry)
    if not paths:
        raise ValueError("Missing loader classpath")
    return list(dict.fromkeys(paths))


def _descriptor(mc: str, loader: str, release: str, version: str) -> tuple[str, str]:
    if not _VERSION.fullmatch(version) or not _VERSION.fullmatch(release):
        raise ValueError("Invalid bridge or loader version")
    if loader == "forge":
        major = _FORGE[mc][0]
        if not release.startswith(f"{major}."):
            raise ValueError(f"Forge {release} is not a {mc} loader")
        if mc == "1.12.2":
            data = {"modid": _ID, "name": _NAME, "description": _DESCRIPTION,
                    "version": version, "mcversion": mc, "authorList": ["PixelTail"]}
            return "mcmod.info", json.dumps([data], indent=2) + "\n"
        header = f'modLoader="javafml"\nloaderVersion="[{major},{major + 1})"\n'
        dependency = "mandatory=true"
        display = major >= 40
    else:
        if not release.startswith(mc.removeprefix("1.") + "."):
            raise ValueError(f"NeoForge {release} is not a {mc} loader")
        header = 'modLoader="javafml"\nloaderVersion="[4,)"\n' if mc == "1.21.1" else ""
        dependency = 'type="required"'
        display = mc == "1.21.1"
    text = header + f'''license="All rights reserved"

[[mods]]
modId="{_ID}"
version="{version}"
displayName="{_NAME}"
description="{_DESCRIPTION}"
'''
    if display:
        text += 'displayTest="IGNORE_SERVER_VERSION"\n'
    for dep, bounds in (("minecraft", f"[{mc}]"), (loader, f"[{release},)")):
        text += f'''
[[dependencies.{_ID}]]
modId="{dep}"
{dependency}
versionRange="{bounds}"
ordering="NONE"
side="SERVER"
'''
    filename = "neoforge.mods.toml" if loader == "neoforge" else "mods.toml"
    return f"META-INF/{filename}", text


def prepare(mc: str, loader: str, manifest: dict, output: Path, version: str) -> dict:
    """Return selected sources, metadata root and existing installer jars, without downloading."""
    if manifest.get("minecraft", mc) != mc or manifest.get("loader", loader) != loader:
        raise ValueError("Target does not match the supplied loader manifest")
    sources = _sources(mc, loader)
    release = manifest["loader_version"].removeprefix(mc + "-")
    filename, text = _descriptor(mc, loader, release, version)
    classpath = _classpath(manifest)
    resources = Path(output) / f"{loader}-{mc}-resources"
    mod = resources / filename
    mod.parent.mkdir(parents=True, exist_ok=True)
    mod.write_text(text, encoding="utf-8", newline="\n")
    return {"sources": sources, "resources": resources, "classpath": classpath}
