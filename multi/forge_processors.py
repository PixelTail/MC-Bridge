"""Run a verified server installer, or its published server-only processor graph offline."""
from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import time
import zipfile
from pathlib import Path

from forge_inputs import PINS, atomic_write, digest, loader, maven_path, safe_path, valid


def manifest_values(jar):
    with zipfile.ZipFile(jar) as source:
        manifest = source.read("META-INF/MANIFEST.MF").decode("utf-8").replace("\r", "")
    lines = manifest.replace("\n ", "").split("\n\n")[0].splitlines()
    return dict(line.split(": ", 1) for line in lines if ": " in line)


def offline_environment(java):
    env = dict(os.environ)
    for key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH"):
        env.pop(key, None)
    # Some older postprocessors ignore the installer's offline switch. No external
    # HTTP requests are needed, including for Mojang's server mappings.
    env["JAVA_TOOL_OPTIONS"] = (
        "-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=1 -Dhttps.proxyHost=127.0.0.1 "
        "-Dhttps.proxyPort=1 -XX:ActiveProcessorCount=4 -Djava.awt.headless=true -Dfile.encoding=UTF-8"
    )
    env["PATH"] = str(java.parent) + os.pathsep + env.get("PATH", "")
    return env


def invoke(java, server, args, log):
    result = subprocess.run([java, "-Xmx2G", *args], cwd=server, stdin=subprocess.DEVNULL,
                            stdout=log, stderr=subprocess.STDOUT, env=offline_environment(java),
                            check=False, timeout=600)
    if result.returncode:
        raise RuntimeError(f"Installer step failed ({result.returncode}). See {Path(log.name).name}")


def processor_classpath(libs, task):
    coords = dict.fromkeys([task["jar"], *task["classpath"]])
    files = [safe_path(libs, maven_path(coord)) for coord in coords]
    for file in files:
        if not file.is_file():
            raise FileNotFoundError(file.name)
    main = manifest_values(files[0])["Main-Class"]
    return ["-cp", os.pathsep.join(map(str, files)), main]


def write_tsrg(path):
    """Forge 50 expects SRGUtils TSRG, while MERGE_MAPPING emits TSRG2."""
    header, *lines = path.read_text(encoding="utf-8").splitlines()
    if not header.startswith("tsrg2 "):
        raise ValueError("Expected TSRG2 mapping data")
    result = []
    for line in lines:
        if line.startswith("\t\t"):
            continue  # TSRG has no parameter/static metadata.
        parts = line.split()
        if len(parts) == 3 and not parts[1].startswith("("):
            line = f"\t{parts[0]} {parts[2]}"  # TSRG excludes field descriptors.
        result.append(line)
    atomic_write(path, ("\n".join(result) + "\n").encode("utf-8"))


def process_steps(java, base, mc, profile, server_file, log):
    """Follow the pinned install_profile.json but provide DOWNLOAD_MOJMAPS from verified cache."""
    server = base / "server"
    libs = server / "libraries"
    installer = base / "installer.jar"
    fields = {"ROOT": str(server), "LIBRARY_DIR": str(libs), "SIDE": "server",
              "MINECRAFT_JAR": str(safe_path(server, server_file)), "MINECRAFT_VERSION": mc,
              "INSTALLER": str(installer)}
    with zipfile.ZipFile(installer) as jar:
        for key, item in profile["data"].items():
            value = item["server"]
            if value.startswith("["):
                fields[key] = str(safe_path(libs, maven_path(value)))
            elif value.startswith("/data/"):
                dest = safe_path(base, value.lstrip("/"))
                atomic_write(dest, jar.read(value.lstrip("/")))
                fields[key] = str(dest)
            else:
                fields[key] = value.strip("'")

    def expand(value):
        if value.startswith("["):
            return str(safe_path(libs, maven_path(value)))
        return re.sub(r"\{([A-Z0-9_]+)\}", lambda match: fields[match[1]], value)

    for task in profile["processors"]:
        if "server" not in task.get("sides", ["client", "server"]):
            continue
        arguments = [expand(x) for x in task["args"]]
        main = processor_classpath(libs, task)
        step = arguments[1] if arguments[0] == "--task" else task["jar"]
        print(f"  {mc}: {step}", flush=True)
        log.write(f"\n=== {step} ===\n".encode())
        log.flush()
        if step == "DOWNLOAD_MOJMAPS":
            # Installertools can issue an HTTP request even under --offline.
            src = base / "mappings/server.txt"
            expected = json.loads((base / "version.json").read_bytes())["downloads"]["server_mappings"]
            if not valid(src, expected["sha1"], expected["size"]):
                raise IOError("Missing verified Mojang mapping file")
            dest = Path(fields["MOJMAPS"])
            dest.parent.mkdir(parents=True, exist_ok=True)
            if "--sanitize" in arguments:
                invoke(java, server, [*main, "--task", "MERGE_MAPPING", "--left", str(src),
                                     "--right", str(src), "--output", str(dest),
                                     "--classes", "--fields", "--methods"], log)
                write_tsrg(dest)
            else:
                shutil.copyfile(src, dest)
        else:
            invoke(java, server, [*main, *arguments], log)
        for output, expected_hash in task.get("outputs", {}).items():
            file = Path(expand(output))
            expected = expand(expected_hash)
            if not valid(file, expected):
                actual = digest(file) if file.is_file() else "missing"
                raise IOError(f"Processor output mismatch for {file.name}: {actual} / {expected}")
    if mc == "1.20.6":
        shim = safe_path(libs, maven_path(profile["path"]))
        shutil.copyfile(shim, server / shim.name)


def run_installer(java, base, mc, profile, server_file):
    """Each call owns one JVM at a time. Never start the installed game."""
    installer = base / "installer.jar"
    if not valid(installer, PINS[mc][1]) or profile["minecraft"] != mc:
        raise ValueError("Unverified installer")
    server = base / "server"
    if any((server / path).exists() for path in ("eula.txt", "server.properties", "world", "ops.json")):
        raise ValueError("Refusing to install into an active or previously launched game directory")
    log_path = base / f"install-{time.time_ns()}.log"
    with log_path.open("xb") as log:
        if any("DOWNLOAD_MOJMAPS" in task["args"] for task in profile["processors"]):
            process_steps(java, base, mc, profile, server_file, log)
            method = "offline-profile"
        else:
            invoke(java, server, ["-jar", installer, "--offline", "--installServer", "."], log)
            method = "offline-installer"
    return method, log_path.name
