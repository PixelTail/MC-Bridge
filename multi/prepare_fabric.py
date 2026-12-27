"""Prepare verified Fabric dedicated-server inputs without starting Minecraft.

Python 3.11+ and a Java 21+ build JDK are sufficient. Example (Linux or Windows):
  python prepare_fabric.py --cache .bridge-05 --java java --mc 1.21.1
Omit versions for the full matrix. Gradle is an optional read-only source.
All downloaded, extracted and remapped files stay under CACHE/fabric/<mc>.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
from string import Template
import subprocess
import tempfile
from urllib.request import urlopen
import zipfile

if __package__:
    from .fabric_pins import ARTIFACTS, TARGETS
else:
    from fabric_pins import ARTIFACTS, TARGETS

ROOT = Path(__file__).resolve().parent
GRADLE = Path(os.getenv("GRADLE_USER_HOME", str(Path.home() / ".gradle"))) / "caches"
MODULES = GRADLE / "modules-2/files-2.1"
LOOM = GRADLE / "fabric-loom"
MAVEN = "https://maven.fabricmc.net/"
REMAPPER = "tiny-remapper-0.15.0-fat.jar"
REMAPPER_HASH = "ca93f562ab05daea928c7b89a355188c068d6154c9f7f485e8704dbaf35bfd44"
API_MODULES = ("fabric-api-base", "fabric-lifecycle-events-v1", "fabric-networking-api-v1")
COMMAND_MODULE = "fabric-command-api-v2"


def api_modules(mc):
    # Only this target lacks Commands.getDispatcher(). Its pinned API jar
    # already contains the v2 event implementation. Older releases need no change.
    return (*API_MODULES, COMMAND_MODULE) if mc == "26.4.1" else API_MODULES


def digest(path, algorithm="sha256"):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, algorithm).hexdigest()


def fetch(path, checksum, url=None, local=(), *, embedded=None, offline=False):
    """Reuse matching bytes only. Validate before publishing each local artifact."""
    algorithm = {40: "sha1", 64: "sha256"}[len(checksum)]
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.is_file() and digest(path, algorithm) == checksum:
        return path
    with tempfile.TemporaryDirectory(dir=path.parent) as scratch:
        tmp = Path(scratch) / "artifact"
        for candidate in local:
            if candidate.is_file() and digest(candidate, algorithm) == checksum:
                shutil.copyfile(candidate, tmp)
                break
        else:
            if embedded is not None:
                tmp.write_bytes(embedded())
            elif not offline and url:
                with urlopen(url, timeout=60) as response, tmp.open("wb") as target:
                    shutil.copyfileobj(response, target, 1024 * 1024)
            else:
                raise FileNotFoundError("No verified local copy for " + path.name)
        if digest(tmp, algorithm) != checksum:
            raise ValueError("Checksum mismatch: " + path.name)
        tmp.replace(path)
    return path


def maven(folder, coordinate, checksum, offline, classifier=""):
    group, artifact, version = coordinate.split(":")
    filename = f"{artifact}-{version}{classifier}.jar"
    url = MAVEN + "/".join((group.replace(".", "/"), artifact, version, filename))
    cached = (MODULES / group / artifact / version).glob("*/" + filename)
    return fetch(folder / filename, checksum, url, cached, offline=offline)


def mojang(folder, mc, version_hash, offline):
    source = LOOM / mc
    descriptor = fetch(
        folder / "version.json", version_hash,
        f"https://piston-meta.mojang.com/v1/packages/{version_hash}/{mc}.json",
        [source / "mojang_minecraft_info.json"], offline=offline,
    )
    info = json.loads(descriptor.read_bytes())
    if info["id"] != mc:
        raise ValueError("Wrong Minecraft version")
    dl = info["downloads"]
    raw = fetch(folder / "server.jar", dl["server"]["sha1"], dl["server"]["url"],
                [source / "minecraft-server.jar"], offline=offline)
    mapping = None
    if "server_mappings" in dl:
        record = dl["server_mappings"]
        cached = (p for p in source.rglob("*") if p.is_file() and p.stat().st_size == record["size"])
        mapping = fetch(folder / "server.txt", record["sha1"], record["url"], cached, offline=offline)
    # From 1.18 Mojang ships jars inside a bundler. Check the nested SHA-256
    # inventory without invoking the bundled server main function.
    with zipfile.ZipFile(raw) as archive:
        if "META-INF/versions.list" not in archive.namelist():
            return info, raw, raw, [], mapping

        def unpack(kind):
            rows = archive.read("META-INF/" + kind + ".list").decode().splitlines()
            for row in rows:
                checksum, _, path = row.split("\t")
                dest = folder / kind / Path(path).name
                name = "META-INF/" + kind + "/" + path
                yield fetch(dest, checksum, embedded=lambda: archive.read(name))

        game, = unpack("versions")
        libraries = list(unpack("libraries"))
    return info, raw, game, libraries, mapping


def loader_inputs(folder, mc, version, offline):
    dest = folder / "loader"
    loader = maven(dest, f"net.fabricmc:fabric-loader:{version}",
                   ARTIFACTS["fabric-loader:" + version], offline)
    with zipfile.ZipFile(loader) as archive:
        libs = json.loads(archive.read("fabric-installer.json"))["libraries"]
    cp = [loader]
    for artifact in [*libs["common"], *libs["server"]]:
        cp.append(maven(dest, artifact["name"], artifact["sha256"], offline))
    if mc.startswith("26."):
        return cp, None, None
    inter = maven(dest, "net.fabricmc:intermediary:" + mc, ARTIFACTS["intermediary:" + mc], offline, "-v2")
    cp.append(inter)
    with zipfile.ZipFile(inter) as archive:
        tiny = archive.read("mappings/mappings.tiny")
    if tiny.splitlines()[0] != b"tiny\t2\t0\tofficial\tintermediary":
        raise ValueError("Unexpected intermediary mapping namespaces")
    path = fetch(folder / "mappings.tiny", hashlib.sha256(tiny).hexdigest(), embedded=lambda: tiny)
    return cp, inter, path


def api_inputs(folder, mc, version, offline):
    required = api_modules(mc)
    main = maven(folder / "mods", "net.fabricmc.fabric-api:fabric-api:" + version,
                 ARTIFACTS["fabric-api:" + version], offline)
    mods, modules = [main], []
    with zipfile.ZipFile(main) as archive:
        for name in archive.namelist():
            if not name.startswith("META-INF/jars/") or not name.endswith(".jar"):
                continue
            blob = archive.read(name)
            with zipfile.ZipFile(io.BytesIO(blob)) as jar:
                if json.loads(jar.read("fabric.mod.json"))["id"] not in required:
                    continue
            modules.append(fetch(folder / "api" / Path(name).name, hashlib.sha256(blob).hexdigest(),
                                 embedded=lambda: blob))
    # Older Maven versions ship the API marker separately from its modules.
    if not modules:
        for module in required:
            sub_version, checksum = ARTIFACTS[module + ":" + mc]
            modules.append(maven(folder / "mods", f"net.fabricmc.fabric-api:{module}:{sub_version}",
                                 checksum, offline))
        mods.extend(modules)
    if len(modules) != len(required):
        raise ValueError("Incomplete Fabric API modules")
    return mods, modules


def remap(folder, game, mappings, libs, java, offline):
    """Produce a dedicated-server compile jar. Knot handles runtime remapping separately."""
    if mappings is None:
        return game
    tool = fetch(folder / REMAPPER, REMAPPER_HASH,
                 MAVEN + "net/fabricmc/tiny-remapper/0.15.0/" + REMAPPER,
                 folder.parent.glob("*/" + REMAPPER), offline=offline)
    output = folder / "server-intermediary.jar"
    proof = folder / "remap.json"
    key = [REMAPPER_HASH, digest(game), digest(mappings)]
    if output.exists() and proof.exists():
        stamp = json.loads(proof.read_bytes())
        if stamp["inputs"] == key and stamp["sha256"] == digest(output):
            return output
    with tempfile.TemporaryDirectory(dir=folder) as scratch:
        temp = Path(scratch) / output.name
        args = [java, "-Xmx900m", "-XX:ActiveProcessorCount=2", "-Djava.io.tmpdir=" + scratch,
                "-jar", tool, game, temp, mappings, "official", "intermediary", *libs]
        subprocess.run(args, cwd=folder, check=True, timeout=180, stdin=subprocess.DEVNULL,
                       creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        with zipfile.ZipFile(temp) as jar:
            jar.getinfo("net/minecraft/class_3244.class")
            jar.getinfo("net/minecraft/server/MinecraftServer.class")
        temp.replace(output)
    proof.write_text(json.dumps({"inputs": key, "sha256": digest(output)}), encoding="utf-8")
    return output


def metadata(mc, version=None):
    if version is None:
        version = json.loads((ROOT.parent / "targets.yaml").read_text(encoding="utf-8"))["release"]
    loader, _, _ = TARGETS[mc]
    template = (ROOT / "loaders/fabric/resources/fabric.mod.json").read_text(encoding="utf-8")
    descriptor = json.loads(Template(template).substitute(mc=mc, loader=loader, version=version))
    if COMMAND_MODULE in api_modules(mc):
        descriptor["depends"][COMMAND_MODULE] = "*"
        descriptor["entrypoints"]["server"].append("cn.pixeltail.whitelist.multi.fabric.FabricCommands")
    return descriptor


def prepare(mc, cache, java, offline=False):
    loader_version, api_version, version_hash = TARGETS[mc]
    folder = Path(cache).resolve() / "fabric" / mc
    info, raw, game, libs, mojmap = mojang(folder, mc, version_hash, offline)
    loader, inter, tiny = loader_inputs(folder, mc, loader_version, offline)
    mods, modules = api_inputs(folder, mc, api_version, offline)
    mapped = remap(folder, game, tiny, libs, java, offline)
    # Before 1.18 external libraries such as authlib live inside the game jar.
    server_cp = [game, *libs]
    result = {
        "mc": mc, "java_version": info["javaVersion"]["majorVersion"],
        "loader_version": loader_version, "fabric_api_version": api_version,
        "namespace": "intermediary" if tiny else "official", "metadata": metadata(mc),
        "server_jar": raw, "game_jar": game, "mapped_game_jar": mapped,
        "intermediary_jar": inter, "mappings": tiny, "mojmap": mojmap,
        "server_classpath": server_cp, "loader_classpath": [*loader, *server_cp],
        "compile_classpath": [*loader, *modules, mapped, *libs],
        "mods": mods, "main_class": "net.fabricmc.loader.impl.launch.knot.KnotServer",
    }
    files = {raw, game, mapped, inter, tiny, mojmap, *loader, *libs, *mods, *modules} - {None}
    result["sha256"] = {p.relative_to(folder).as_posix(): digest(p) for p in sorted(files)}
    target = folder / "manifest.json"
    temp = target.with_suffix(".tmp")
    temp.write_text(json.dumps(result, indent=2, default=str) + "\n", encoding="utf-8")
    temp.replace(target)
    print(f"Prepared Fabric {mc}: {len(files)} verified inputs, {len(mods)} mod(s)", flush=True)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("versions", nargs="*")
    parser.add_argument("--mc", nargs="+", choices=tuple(TARGETS), help="Minecraft releases to prepare")
    parser.add_argument("--cache", type=Path, default=Path(".bridge-05"))
    parser.add_argument("--java", default="java", help="build JVM used only for Tiny Remapper")
    parser.add_argument("--offline", action="store_true")
    options = parser.parse_args()
    if options.mc and options.versions:
        parser.error("Pass releases as positional arguments or with --mc, not both")
    java = Path(options.java)
    executable = str(java.resolve()) if java.is_file() else options.java
    for mc in options.mc or options.versions or TARGETS:
        if mc not in TARGETS:
            parser.error("Unknown Minecraft version: " + mc)
        prepare(mc, options.cache, executable, options.offline)


if __name__ == "__main__":
    main()
