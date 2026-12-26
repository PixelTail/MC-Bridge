"""Optional local class-level probe of a real patched jar. Does not start a Minecraft server."""

import argparse
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile


HERE = Path(__file__).resolve().parent


def check(args, classes, server):
    pack = server.resolve()
    # Paperclip stores the patched core in versions/<mc>/ or cache/. Never
    # search unrelated parents for dependencies on a manually supplied jar.
    root = pack.parent
    if root.parent.name == "versions":
        root = root.parent.parent
    elif root.name == "cache":
        root = root.parent
    libraries = args.libraries.resolve() if args.libraries else root / "libraries"
    extras = sorted(libraries.rglob("*.jar"))
    jars = [pack] + extras
    if args.gson:
        jars.append(args.gson.resolve())
    # File URIs in a temporary manifest avoid the Windows command-line limit.
    line = "Class-Path: " + " ".join(jar.as_uri() for jar in jars)
    folded = "\r\n ".join(line[i:i+68] for i in range(0, len(line), 68))
    with TemporaryDirectory(prefix="bukkit-host-") as directory:
        work = Path(directory)
        path_file = work / "dependencies.jar"
        with ZipFile(path_file, "w") as jar:
            jar.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n" + folded + "\r\n\r\n")
        paths = os.pathsep.join(map(str, [classes, args.plugin.resolve(), path_file]))
        result = subprocess.run([args.java_home.resolve() / ("bin/java.exe" if os.name=="nt" else "bin/java"), "-Xmx192m", "-ea",
                                 "-Dlog4j2.disableJmx=true", "-cp", paths,
                                 "cn.pixeltail.whitelist.bukkit.HostListChecks", pack],
                                cwd=work, capture_output=True, timeout=40)
        evidence = result.stdout.decode("utf-8","replace")
        lines = [line for line in evidence.splitlines() if line.startswith("NATIVE_API_OK ")]
        if result.returncode or not lines:
            print(pack.name, "UNVERIFIED", result.stderr.decode("utf-8","replace")[-1100:])
            return False
        print(pack.name, *lines, flush=True)
        return True


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--plugin", type=Path, required=True)
    p.add_argument("--java-home", type=Path, required=True)
    p.add_argument("--libraries", type=Path, help="Optional extracted server library directory (e.g. Spigot)")
    p.add_argument("--gson", type=Path)
    p.add_argument("servers", type=Path, nargs="+")
    args = p.parse_args()
    if args.libraries and not args.libraries.is_dir():
        p.error("--libraries must be an existing directory")
    with TemporaryDirectory(prefix="bukkit-probe-") as directory:
        classes = Path(directory).resolve()
        subprocess.run([args.java_home.resolve() / ("bin/javac.exe" if os.name=="nt" else "bin/javac"), "-proc:none", "-encoding", "UTF-8",
                        "-d", classes, "-cp", args.plugin.resolve(), HERE / "HostListChecks.java"], check=True)
        if not all([check(args, classes, server) for server in args.servers]):
            raise SystemExit(1)


if __name__ == "__main__":
    main()
