"""Prepare isolated Forge and NeoForge servers without starting Minecraft.

Python 3.11+. Use --cache or MC_BRIDGE_CACHE for the shared cache root.
Set JAVA_HOME_21 and JAVA_HOME_25 or --java for installation. The runtime JVM
is selected separately. No launcher profiles or game credentials are needed.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import sys
import zipfile
from pathlib import Path

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from forge_inputs import (PINS, atomic_write, digest, installer_info, loader, maven_path,
                          prepare_inputs, safe_path, valid)
from forge_processors import manifest_values, run_installer


def runtime_java(mc):
    if mc.startswith("26."):
        return 25
    if mc.startswith("1.21.") or mc == "1.20.6":
        return 21
    if mc == "1.17.1":
        return 16
    return 8 if int(mc.split(".")[1]) < 17 else 17


def find_java(explicit, mc):
    major = 25 if mc.startswith("26.") else 21
    if explicit:
        java = explicit
    else:
        home = os.getenv(f"JAVA_HOME_{major}") or os.getenv("JAVA_HOME")
        java = Path(home) / "bin" / ("java.exe" if os.name == "nt" else "java") if home else shutil.which("java")
    if not java or not Path(java).is_file():
        raise FileNotFoundError(f"Set JAVA_HOME_{major} or --java to an installer JVM")
    return Path(java).resolve()


def launch_settings(server, mc, profile):
    """Read generated argument files or the legacy launcher manifest, without executing it."""
    name = loader(mc)
    version = PINS[mc][0] if name == "neoforge" else f"{mc}-{PINS[mc][0]}"
    group = "neoforged" if name == "neoforge" else "minecraftforge"
    directory = f"libraries/net/{group}/{name}/{version}"
    required = []
    if runtime_java(mc) > 8:
        windows, linux = [f"{directory}/{platform}_args.txt" for platform in ("win", "unix")]
        required.extend((windows, linux))
        win_args, linux_args = ["@" + windows], ["@" + linux]
        text = (server / windows).read_text(encoding="utf-8")
        jars = re.findall(r"libraries/[^;\s,]+?\.jar(?=$|[;\s,])", text)
        main = re.search(r"(?:^|\s)-jar\s+(\S+\.jar)", text)
        launcher = main[1] if main else None
    else:
        launcher = Path(maven_path(profile["path"])).name
        win_args = linux_args = ["-jar", launcher]
        jars = []
    if launcher:
        required.append(launcher)
        file = safe_path(server, launcher)
        jars.extend(manifest_values(file).get("Class-Path", "").split())
        with zipfile.ZipFile(file) as shim:
            if "bootstrap-shim.list" in shim.namelist():
                for line in shim.read("bootstrap-shim.list").decode().splitlines():
                    checksum, _, rel = line.split("\t")
                    relative = "libraries/" + rel
                    if digest(safe_path(server, relative), "sha256") != checksum:
                        raise IOError(f"Shim library mismatch: {relative}")
                    jars.append(relative)
    return win_args, linux_args, required, jars


def is_game(jar):
    with zipfile.ZipFile(jar) as archive:
        return "net/minecraft/server/MinecraftServer.class" in archive.namelist()


def describe(base, mc, profile, launch, server_file, method):
    """Create a relocatable, server-relative compiler and launcher inventory."""
    server = base / "server"
    windows, linux, required, runtime_jars = launch_settings(server, mc, profile)
    game = []
    for key in ("PATCHED", "MC_SRG", "MC_OFF"):
        if key in profile["data"]:
            game.append("libraries/" + maven_path(profile["data"][key]["server"]))
    if not game:
        game.append(server_file)
    universal = ["libraries/" + row["downloads"]["artifact"]["path"]
                 for row in profile["libraries"]
                 if row["name"].endswith(":universal") and
                 row["name"].startswith(("net.minecraftforge:forge:", "net.neoforged:neoforge:"))]
    if mc == "1.12.2":
        universal = [windows[-1]]
    api = [row["downloads"]["artifact"]["path"] for row in launch["libraries"]
           if not row["name"].endswith(":client") and row["downloads"]["artifact"]["path"].endswith(".jar")]
    # Forge's modular loader discovers language providers by coordinates; they
    # are not necessarily listed in version.json or the bootstrap class path.
    languages = {"fmlcore", "fmlloader", "javafmllanguage", "mclanguage", "lowcodelanguage"}
    providers = [row["downloads"]["artifact"]["path"] for row in profile["libraries"]
                 if row["name"].startswith("net.minecraftforge:") and row["name"].split(":")[1] in languages]
    cp = list(dict.fromkeys([*game, *universal, *runtime_jars,
                             *("libraries/" + rel for rel in api + providers)]))
    for rel in dict.fromkeys([*required, *cp]):
        path = safe_path(server, rel)
        if not path.is_file() or path.is_symlink():
            raise IOError(f"Missing runtime dependency: {rel}")
        if rel.endswith(".jar") and not zipfile.is_zipfile(path):
            raise IOError(f"Invalid JAR: {rel}")
    if not any(is_game(server / rel) for rel in game):
        raise IOError("No native MinecraftServer class in game jars")
    for task in profile["processors"]:
        if "server" not in task.get("sides", ["server"]):
            continue
        for variable, checksum in task.get("outputs", {}).items():
            key = variable.strip("{}")
            artifact = profile["data"][key]["server"]
            sha1 = profile["data"][checksum.strip("{}")]["server"].strip("'")
            if not valid(server / "libraries" / maven_path(artifact), sha1):
                raise IOError(f"Unexpected {key} checksum")
    maps = {item.name: item.relative_to(base).as_posix() for item in sorted((base / "mappings").glob("*"))
            if item.is_file()}
    files = {rel: digest(server / rel, "sha256") for rel in sorted(set([*required, *cp]))}
    return {
        "schema": 1, "loader": loader(mc), "minecraft": mc, "mc": mc, "loader_version": PINS[mc][0],
        "java": runtime_java(mc), "server_root": "server", "game_jars": game,
        "classpath": cp, "launch_args": windows if os.name == "nt" else linux,
        "launch_args_windows": windows, "launch_args_linux": linux, "mappings": maps,
        "installer_url": installer_info(mc)["url"], "installer_sha1": PINS[mc][1],
        "server_sha1": json.loads((base / "version.json").read_bytes())["downloads"]["server"]["sha1"],
        "server_file": server_file, "method": method, "sha256": files,
    }


def prepare(options, mc):
    base = options.cache / loader(mc) / mc
    server = base / "server"
    if any((server / p).exists() for p in ("eula.txt", "server.properties", "world", "ops.json")):
        raise ValueError("Use a separate unlaunched staging directory")
    profile, launch, server_file = prepare_inputs(options.cache, mc, official_cache=options.library_cache,
                                                 offline=options.offline, workers=options.workers)
    if options.inputs_only:
        return "inputs verified"
    marker = base / "manifest.json"
    if marker.exists() and not options.reinstall:
        previous = json.loads(marker.read_bytes())
        current = describe(base, mc, profile, launch, server_file, previous["method"])
        if any(current["sha256"].get(path) != sha for path, sha in previous["sha256"].items()):
            raise IOError("Installed files changed; inspect the cache before using --reinstall")
        if previous != current:
            atomic_write(marker, (json.dumps(current, indent=2, ensure_ascii=False) + "\n").encode())
        return "verified existing installation"
    if options.index_only:
        mapped = any("DOWNLOAD_MOJMAPS" in t["args"] for t in profile["processors"])
        method = "offline-profile" if mapped else "offline-installer"
    else:
        java = find_java(options.java, mc)
        method, log = run_installer(java, base, mc, profile, server_file)
        print(f"  {mc}: {method} {log}", flush=True)
    manifest = describe(base, mc, profile, launch, server_file, method)
    atomic_write(marker, (json.dumps(manifest, indent=2, ensure_ascii=False) + "\n").encode())
    return f"prepared {len(manifest['classpath'])} classpath entries"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("versions", nargs="*", help="Minecraft versions, defaults to all pinned builds")
    parser.add_argument("--mc", nargs="+", choices=tuple(PINS), help="Minecraft releases to prepare")
    parser.add_argument("--cache", type=Path, default=Path(os.getenv("MC_BRIDGE_CACHE", ".bridge-05")),
                        help="Shared build cache; installs go in forge/<loader>/<mc>/server")
    parser.add_argument("--library-cache", type=Path, help="Read-only Maven-style dependency directory")
    java_group = parser.add_mutually_exclusive_group()
    java_group.add_argument("--java", type=Path, help="Installer java executable")
    java_group.add_argument("--java-home", type=Path, help="Installer JDK directory")
    parser.add_argument("--offline", action="store_true", help="Use only previously staged or local inputs")
    parser.add_argument("--workers", type=int, default=3, choices=(1, 2, 3))
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--inputs-only", action="store_true", help="Verify or download inputs, no JVM")
    group.add_argument("--index-only", action="store_true", help="Inspect a previously installed tree, no JVM")
    group.add_argument("--reinstall", action="store_true", help="Repeat offline processors even when indexed")
    options = parser.parse_args()
    options.cache = options.cache.expanduser().resolve() / "forge"
    if options.java_home:
        options.java = options.java_home / "bin" / ("java.exe" if os.name == "nt" else "java")
    if options.mc and options.versions:
        parser.error("Use either --mc or positional versions")
    selected = list(dict.fromkeys(options.mc or options.versions or PINS))
    for mc in selected:
        if mc not in PINS:
            parser.error(f"Unsupported Minecraft version {mc}")
    errors = []
    for mc in selected:
        print(f"{loader(mc)} {mc} ({PINS[mc][0]})", flush=True)
        try:
            print(prepare(options, mc), flush=True)
        except Exception as error:
            errors.append(mc)
            print(f"ERROR {mc}: {error}", file=sys.stderr, flush=True)
    if errors:
        print("Unfinished: " + ", ".join(errors), file=sys.stderr)
    return int(bool(errors))


if __name__ == "__main__":
    raise SystemExit(main())
