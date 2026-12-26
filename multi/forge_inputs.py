"""Verified Mojang, Forge and NeoForge server inputs. No launcher profiles are read."""
from __future__ import annotations

import hashlib
import json
import os
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path, PurePosixPath

# Pinned to the loader builds used for the compatibility matrix.
# Minecraft version: (loader version, installer SHA-1 published by the loader's Maven origin).
PINS = {
    "1.20.1": ("47.4.23", "ed31ce02ac69176f34353235cb2508d5a0f1e088"),
    "1.21.1": ("21.1.248", "e818014b2ef9cdaa76dc9fedddaf17f46ade8fce"),
    "1.21.11": ("21.11.48", "cbee85d1bfd39bec102e8ce181a9d1b27319eb54"),
    "26.1.2": ("26.1.2.94", "3bcef6cc370a6db9dde9741724bdc455b14fc304"),
    "26.2": ("26.2.0.72", "d0e710cda81f6da8054ff79983fb2353ca0e083d"),
    "26.3": ("26.3.0.119", "088eb0a44f7644ad86fd65a35f30e1c9ad27723d"),
    "26.4.1": ("26.4.1.5-beta", "1474923f4050055dd272f631f571e39665410c88"),
    "1.20.6": ("50.2.17", "086ae4b7828d1c086819d3125ccb1a98aba18bc5"),
    "1.19.4": ("45.4.5", "39220c86d601f0f783546628a6c3db73cb74a7fe"),
    "1.19.2": ("43.5.1", "cabe57df73003fda0554d2d35d7dd7f48264a752"),
    "1.18.2": ("40.3.11", "97410c659dd7a845ddfd81445aca4f7a94efb57b"),
    "1.17.1": ("37.1.1", "356db842e0f316d37f566dfa8e0742230c36b094"),
    "1.16.5": ("36.2.42", "e09ecf910e4d5eae12fb3564d9b7de212c1958b2"),
    "1.15.2": ("31.2.62", "b360e3febe85acb1c2bd0ed05124051f9d9cca75"),
    "1.14.4": ("28.2.30", "9b35820be01892d2da68de981db1d1972e1215fc"),
    "1.13.2": ("25.0.223", "7ac4c121dbada61674fda81aebbbcc2cfd3f28cd"),
    "1.12.2": ("14.23.5.2864", "b5ec0016c292830f2325e39417d1ec4d9e166cab"),
}
SNAPSHOTS = {
    "1.12.2": ("20171003-1.12", "9d24a025275cee11224d076e38bd6d00026e4c9f"),
    "1.13.2": ("20190530-1.13.2", "7751286950312dcf6946ff432515e93066cae847"),
}
# Pin Mojang's immutable version JSON files to keep downloads reproducible
# when a release disappears from the rolling version_manifest_v2.json.
MOJANG_PINS = {
    "26.4.1": "2e78ccd27d8b41f8450ba452a9d47689ee544578",
    "26.3": "8a56e718e635b6285e362744be29149f3402cc6c",
    "26.2": "fee09fdb5a5345b3299abdf8c3bf3510ecbb145a",
    "26.1.2": "b3013c0ca7ee49df3f76426290d178dab9bfd01e",
    "1.21.11": "4d5135cf09ae5cffc9af649d7a5ab24934ebca7b",
    "1.21.1": "467f556e32880aa59b8eb2d209e83d96202cf94a",
    "1.20.6": "2518df1b7e3054b24a09ccf8d22b2cdab74a42a5",
    "1.20.1": "7d22ec1fc932b4fcd0606ad7d076e47c31bb98c9",
    "1.19.4": "b9e082c2eab298e272a48877fd5c51deea627ecb",
    "1.19.2": "9ffd2bd611f007a11d9f1429f74b3d01bb8e84eb",
    "1.18.2": "1a561f13f2d007d968f01636e726bbb5aabbf01f",
    "1.17.1": "e0e7ab5ed6f55bbd874ef95be3c9356d67e64b57",
    "1.16.5": "fba9f7833e858a1257d810d21a3a9e3c967f9077",
    "1.15.2": "e9d0adb8f642abe422909ede50f651b2b58a3573",
    "1.14.4": "be146d5f66a3627ed0a87c234c4d8dde8ab35098",
    "1.13.2": "fa3ddc22146c46bfeb0e9d322c6f83b937e25005",
    "1.12.2": "832d95b9f40699d4961394dcf6cf549e65f15dc5",
}
FORGE = "https://maven.minecraftforge.net/"
NEO = "https://maven.neoforged.net/releases/"
GRADLE = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches"
MODULES = GRADLE / "modules-2/files-2.1"
HOSTS = {"piston-meta.mojang.com", "piston-data.mojang.com", "libraries.minecraft.net",
         "launcher.mojang.com", "launchermeta.mojang.com", "maven.neoforged.net",
         "maven.minecraftforge.net", "repo.maven.apache.org"}
LIMIT = 200 * 1024 * 1024


def loader(mc):
    return "neoforge" if mc.startswith(("1.21.", "26.")) else "forge"


def maven_path(coordinate):
    coordinate, _, suffix = coordinate.removeprefix("[").removesuffix("]").partition("@")
    group, name, version, *classifier = coordinate.split(":")
    filename = "-".join((name, version, *classifier)) + "." + (suffix or "jar")
    return f"{group.replace('.', '/')}/{name}/{version}/{filename}"


def safe_path(directory, relative):
    path = PurePosixPath(relative)
    if not path.parts or path.is_absolute() or ".." in path.parts or ":" in relative or "\\" in relative:
        raise ValueError("Invalid artifact path")
    full = directory.joinpath(*path.parts)
    if not full.resolve().is_relative_to(directory.resolve()):
        raise ValueError("Artifact outside the requested staging directory")
    return full


def digest(path, kind="sha1"):
    with path.open("rb") as source:
        return hashlib.file_digest(source, kind).hexdigest()


def valid(path, sha1, size=None):
    return (path.is_file() and not path.is_symlink() and (not size or path.stat().st_size == size)
            and digest(path) == sha1)


def atomic_write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_name(f".{path.name}.{os.getpid()}.{threading.get_ident()}.part")
    try:
        with temp.open("xb") as stream:
            stream.write(data)
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def fetch(url, cap=LIMIT):
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme != "https" or parsed.hostname not in HOSTS or parsed.username or parsed.password:
        raise ValueError(f"Unexpected artifact origin: {parsed.hostname}")
    for attempt in range(3):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "MC-Bridge-Preparation/0.5"})
            with urllib.request.urlopen(req, timeout=45) as response:
                if urllib.parse.urlparse(response.geturl()).scheme != "https":
                    raise ValueError("Refusing insecure artifact redirect")
                data = response.read(cap + 1)
            if len(data) > cap:
                raise ValueError("Download exceeded artifact size limit")
            return data
        except (OSError, urllib.error.URLError) as error:
            if attempt == 2 or getattr(error, "code", None) in (403, 404):
                raise
            time.sleep(1 + attempt)


def materialize(path, sha1, url, candidates=(), size=None, embedded=None, offline=False):
    if not re.fullmatch("[0-9a-f]{40}", sha1 or ""):
        raise ValueError(f"Missing digest for {path.name}")
    if valid(path, sha1, size):
        return "existing"
    for source in candidates:
        if valid(source, sha1, size):
            atomic_write(path, source.read_bytes())
            origin = "cache"
            break
    else:
        if embedded is not None:
            data = embedded
            origin = "embedded"
        elif offline:
            raise FileNotFoundError(f"Offline cache miss: {path.name}")
        else:
            data = fetch(url, min(size or LIMIT, LIMIT))
            origin = "download"
        if hashlib.sha1(data).hexdigest() != sha1 or size and len(data) != size:
            raise ValueError(f"Checksum or size mismatch: {path.name}")
        atomic_write(path, data)
    if not valid(path, sha1, size):
        raise IOError(f"Cannot verify {path.name} after staging")
    return origin


def installer_info(mc):
    name = loader(mc)
    neo = name == "neoforge"
    version, sha1 = PINS[mc]
    version = version if neo else mc + "-" + version
    group = "net.neoforged" if neo else "net.minecraftforge"
    path = maven_path(f"{group}:{name}:{version}:installer")
    return {"url": (NEO if neo else FORGE) + path, "sha1": sha1, "path": path}


def gradle_sources(relpath, sha1):
    *group, artifact, version, name = relpath.split("/")
    folder = MODULES / ".".join(group) / artifact / version
    return [folder / sha1 / name, folder / sha1.lstrip("0") / name]


def stage_library(root, libraries, entry, embedded, official_cache, offline):
    rel, sha1, size = entry["path"], entry["sha1"], entry["size"]
    target = safe_path(libraries, rel)
    if valid(target, sha1, size):
        return
    pooled = root / "_objects" / sha1
    sources = gradle_sources(rel, sha1)
    if official_cache:
        sources.append(official_cache / rel)
    if not valid(pooled, sha1, size):
        urls = [entry["url"]]
        # The same bytes may also be hosted on Maven Central or Mojang's library CDN.
        if urls[0]:
            urls += [base + rel for base in (FORGE, NEO, "https://libraries.minecraft.net/",
                                           "https://repo.maven.apache.org/maven2/") if base + rel != urls[0]]
        for url in urls:
            try:
                materialize(pooled, sha1, url, sources, size, embedded, offline)
                break
            except (OSError, ValueError) as exc:
                failure = exc
        else:
            raise IOError(f"Missing {rel}: {failure}")
    materialize(target, sha1, "", [pooled], size, offline=True)


def prepare_inputs(root, mc, *, official_cache=None, offline=False, workers=3):
    base = root / loader(mc) / mc
    server = base / "server"
    libraries = server / "libraries"
    install = installer_info(mc)
    materialize(base / "installer.jar", install["sha1"], install["url"],
                gradle_sources(install["path"], install["sha1"]), offline=offline)
    version_sha = MOJANG_PINS[mc]
    version_url = f"https://piston-meta.mojang.com/v1/packages/{version_sha}/{mc}.json"
    loom = GRADLE / "fabric-loom" / mc
    neo = GRADLE / "neoformruntime/artifacts"
    materialize(base / "version.json", version_sha, version_url,
                [loom / "mojang_minecraft_info.json", neo / f"minecraft_{mc}_version_manifest.json"],
                offline=offline)
    version = json.loads((base / "version.json").read_bytes())
    with zipfile.ZipFile(base / "installer.jar") as archive:
        profile = json.loads(archive.read("install_profile.json"))
        launch = json.loads(archive.read("version.json"))
        if profile["minecraft"] != mc or version["id"] != mc:
            raise ValueError(f"Incorrect installer/version data for {mc}")
        entries = {}
        bundled = {}
        for row in profile["libraries"] + launch["libraries"]:
            artifact = row["downloads"]["artifact"]
            rel = artifact["path"]
            if not artifact.get("url"):
                if "maven/" + rel in archive.namelist():
                    bundled[rel] = archive.read("maven/" + rel)
                elif row["name"].endswith(":client"):
                    continue
            if rel in entries and entries[rel]["sha1"] != artifact["sha1"]:
                raise ValueError(f"Conflicting dependency {rel}")
            entries[rel] = artifact

    server_file = profile.get("serverJarPath", f"minecraft_server.{mc}.jar")
    server_file = server_file.replace("{LIBRARY_DIR}", "libraries").replace("{MINECRAFT_VERSION}", mc)
    jar = safe_path(server, server_file)
    vanilla = version["downloads"]["server"]
    alternatives = [loom / "minecraft-server.jar", neo / f"minecraft_{mc}_server.jar",
                    GRADLE / f"unimined/net/minecraft/minecraft/{mc}/minecraft-{mc}-server.jar"]
    if official_cache:
        alternatives.append(official_cache / f"net/minecraft/server/{mc}/server-{mc}.jar")
    materialize(jar, vanilla["sha1"], vanilla["url"], alternatives, vanilla["size"], offline=offline)

    maps = version["downloads"].get("server_mappings")
    if maps:
        path = base / "mappings/server.txt"
        materialize(path, maps["sha1"], maps["url"], list(loom.rglob("*server*.txt")),
                    maps["size"], offline=offline)
        if "MOJMAPS" in profile.get("data", {}) and "MOJMAPS_SHA" not in profile["data"]:
            dest = safe_path(libraries, maven_path(profile["data"]["MOJMAPS"]["server"]))
            materialize(dest, maps["sha1"], "", [path], maps["size"], offline=True)
    errors = []
    def stage(item):
        rel, entry = item
        try:
            stage_library(root, libraries, entry, bundled.get(rel), official_cache, offline)
        except (OSError, ValueError) as exc:
            return str(exc)
    with ThreadPoolExecutor(max_workers=min(max(1, workers), 3)) as pool:
        for error in pool.map(stage, entries.items()):
            if error:
                errors.append(error)
    if errors:
        raise IOError(f"{len(errors)} unresolved artifacts: " + " | ".join(errors))
    for rel in entries:
        if rel.startswith("de/oceanlabs/mcp/mcp_config/") and rel.endswith(".zip"):
            with zipfile.ZipFile(libraries / rel) as archive:
                atomic_write(base / "mappings/joined.tsrg", archive.read("config/joined.tsrg"))
    if mc in SNAPSHOTS:
        snapshot, sha1 = SNAPSHOTS[mc]
        rel = maven_path(f"de.oceanlabs.mcp:mcp_snapshot:{snapshot}@zip")
        materialize(base / "mappings/mcp.zip", sha1, FORGE + rel, gradle_sources(rel, sha1), offline=offline)
    return profile, launch, server_file
