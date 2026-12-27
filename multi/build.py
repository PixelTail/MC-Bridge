"""Build one or more independent server-only mod JARs from prepared game inputs.

The cache holds vendor files. Only our compiled classes, loader descriptors and the
small public lookup table for this exact release may enter the output archive.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

from loaders.forge import bootstrap
from prepare_fabric import metadata as fabric_metadata

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
TARGETS = json.loads((ROOT / "targets.yaml").read_text(encoding="utf-8"))
RELEASE = TARGETS["release"]
LANES = {(d["mc"], loader): d for d in TARGETS["minecraft_lanes"] for loader in d["loaders"]}
CLASS_ROOT = "cn/pixeltail/whitelist/"


def sha(path):
    with Path(path).open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def jdk_bin(version, home=None):
    """Use a JDK with the right target library and classfile support, never a bundled fake API."""
    home = home or os.getenv("JAVA_HOME_" + str(25 if version >= 25 else 21) + "_X64") or os.getenv("JAVA_HOME")
    return str(Path(home) / "bin/javac") if home else "javac"


def manifest_path(cache, loader, mc):
    base = cache / "fabric" if loader == "fabric" else cache / "forge" / loader
    return base / mc / "manifest.json"


def resources(directory):
    return {p.relative_to(directory).as_posix(): p.read_bytes()
            for p in sorted(directory.rglob("*")) if p.is_file()}


def write_jar(path, entries):
    with zipfile.ZipFile(path, "w") as jar:
        for name, data in sorted(entries.items()):
            info = zipfile.ZipInfo(name, (2026, 12, 26, 0, 0, 0))
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            jar.writestr(info, data, zipfile.ZIP_DEFLATED)


def verify(path, mc, loader, java):
    descriptors = {
        "fabric": "fabric.mod.json", "neoforge": "META-INF/neoforge.mods.toml",
        "forge": "mcmod.info" if mc == "1.12.2" else "META-INF/mods.toml",
    }
    extra = {descriptors[loader], "META-INF/MANIFEST.MF", "pixeltail-bridge.properties"}
    with zipfile.ZipFile(path) as jar:
        names = set(jar.namelist())
        required = {CLASS_ROOT + k + ".class" for k in (
            "WhitelistHttp", "WhitelistClaims", "BridgeTelemetry", "ManagedStore",
            "BindingRequests", "BindingTimeout", "multi/QqBindCommand",
            "multi/BridgeHooks", "multi/NativeAccess", "multi/NativeRoster",
        )}
        if len(names) != len(jar.namelist()) or jar.testzip() or not (extra | required) <= names:
            raise ValueError("Incomplete server archive")
        descriptor = jar.read(descriptors[loader]).decode()
        if RELEASE not in descriptor or mc not in descriptor or "pixeltail_whitelist" not in descriptor:
            raise ValueError("Loader metadata mismatch")
        mapping = jar.read("pixeltail-bridge.properties").decode("ascii").splitlines()
        if "bridge.mc=" + mc not in mapping or "bridge.loader=" + loader not in mapping:
            raise ValueError("Public member lookup does not match the loader")
        for name in names - extra:
            raw = jar.read(name)
            if not re.fullmatch(CLASS_ROOT + r"(?:[\w$]+/)*[\w$]+\.class", name):
                raise ValueError("Unexpected package member: " + name)
            if raw[:4] != bytes.fromhex("cafebabe") or int.from_bytes(raw[6:8], "big") != java + 44:
                raise ValueError("Incompatible class file: " + name)
            if any(s in raw for s in (b"net/minecraft/client/", b"org/lwjgl/", b"PT_LOCAL_FIXTURE_")):
                raise ValueError("Unexpected dependency in " + name)
        return len(names - extra)


def compile_java(javac, java, cp, sources, dest):
    # An argument file avoids a Windows CreateProcess limit on very long mod classpaths.
    args = ["--release", str(java), "-encoding", "UTF-8", "-proc:none", "-d", str(dest),
            "-cp", os.pathsep.join(map(str, cp)), *map(str, sources)]
    argv = dest.parent / "compiler.args"
    argv.write_text("\n".join('"' + s.replace("\\", "/").replace('"', '\\"') + '"'
                              for s in args), encoding="utf-8")
    subprocess.run([javac, "-J-Xmx512m", "-J-XX:ActiveProcessorCount=2", "-J-Dfile.encoding=UTF-8",
                    "@" + str(argv)], check=True, timeout=180)


def build(cache, loader, mc, output, java_home=None, generate=False):
    java = LANES[mc, loader]["java"]
    manifest_file = manifest_path(cache, loader, mc)
    manifest = json.loads(manifest_file.read_text(encoding="utf-8"))
    if manifest.get("mc", mc) != mc:
        raise ValueError("Wrong game manifest")
    manifest["_path"] = manifest_file
    mappings = cache / "mappings" / loader / mc / "bridge.properties"
    if generate or not mappings.is_file():
        subprocess.run([sys.executable, str(HERE / "mappings/generate.py"),
                        "--mc", mc, "--loader", loader, "--cache", str(cache)], check=True)
    lines = mappings.read_text(encoding="ascii").splitlines()
    if "mc=" + mc not in lines or "loader=" + loader not in lines or not all(
        re.fullmatch(r"[\w.]+=[\w.$/();\[\]-]+", line, re.ASCII) for line in lines
    ):
        raise ValueError("Invalid or mismatched game API table")
    entries = {"META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\r\n\r\n",
               "pixeltail-bridge.properties": ("\n".join(lines + [
                   "bridge.mc=" + mc, "bridge.loader=" + loader, ""]).encode("ascii"))}
    output.mkdir(exist_ok=True, parents=True)
    with tempfile.TemporaryDirectory(prefix="bridge-", dir=output) as temp:
        work = Path(temp)
        classes = work / "classes"
        classes.mkdir()
        sources = sorted((ROOT / "common/src").rglob("*.java")) + sorted((HERE / "runtime/src").rglob("*.java"))
        if loader == "fabric":
            # Compile exactly the entrypoints declared for this Minecraft version.
            descriptor = fabric_metadata(mc, RELEASE)
            source_root = HERE / "loaders/fabric/src"
            sources += [source_root.joinpath(*name.split(".")).with_suffix(".java")
                        for name in descriptor["entrypoints"]["server"]]
            cp = [Path(p) for p in manifest["compile_classpath"]]
            for p in cp:
                key = p.resolve().relative_to(manifest_file.parent).as_posix()
                if sha(p) != manifest["sha256"].get(key):
                    raise ValueError("Fabric input mismatch: " + p.name)
            entries["fabric.mod.json"] = (json.dumps(descriptor, indent=2) + "\n").encode()
        else:
            data = bootstrap.prepare(mc, loader, manifest, work, RELEASE)
            sources += data["sources"]
            cp = data["classpath"]
            entries.update(resources(data["resources"]))
        source_hash = hashlib.sha256()
        for source in sources:
            source_hash.update(source.relative_to(ROOT).as_posix().encode() + b"\x00")
            source_hash.update(bytes.fromhex(sha(source)))
        compile_java(jdk_bin(java, java_home), java, cp, sources, classes)
        entries.update(resources(classes))
        archive = output / f"pixeltail-whitelist-{loader}-{mc}-{RELEASE}.jar"
        staged = work / "checked.jar"
        write_jar(staged, entries)
        count = verify(staged, mc, loader, java)
        receipt = dict(minecraft=mc, loader=loader, loader_version=manifest["loader_version"],
                       java=java, version=RELEASE, source_sha256=source_hash.hexdigest(),
                       classes=count, sha256=sha(staged), bytes=staged.stat().st_size, file=archive.name)
        staged.replace(archive)
        archive.with_suffix(".json").write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")
        return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mc", nargs="+")
    parser.add_argument("--loader", choices=["fabric", "forge", "neoforge"])
    parser.add_argument("--stage", choices=("primary", "legacy"))
    parser.add_argument("--cache", type=Path, default=Path(".bridge-05"))
    parser.add_argument("--output", type=Path, default=ROOT / "build")
    parser.add_argument("--java-home", type=Path)
    parser.add_argument("--regenerate", action="store_true")
    parser.add_argument("--matrix", action="store_true")
    options = parser.parse_args()
    chosen = [(mc, loader) for (mc, loader), lane in LANES.items()
              if (not options.mc or mc in options.mc) and (not options.loader or loader == options.loader)
              and (not options.stage or lane["stage"] == options.stage)]
    if not chosen or options.mc and set(options.mc) != {mc for mc, _ in chosen}:
        parser.error("Unknown or incompatible target selection")
    if options.matrix:
        print(json.dumps({"include": [dict(mc=mc, loader=loader, java=LANES[mc, loader]["java"])
                                      for mc, loader in chosen]}))
        return
    failed = []
    for mc, loader in chosen:
        try:
            receipt = build(options.cache.resolve(), loader, mc, options.output.resolve(),
                            options.java_home, options.regenerate)
            print(json.dumps(receipt), flush=True)
        except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
            print(f"{loader} {mc}: {error}", file=sys.stderr, flush=True)
            failed.append((mc, loader))
    if failed:
        raise SystemExit(f"Build failed: {failed}")


if __name__ == "__main__":
    main()
