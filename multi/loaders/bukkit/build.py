"""Reproducible server-only build. Accepts real API jars or downloads pinned official copies."""

import argparse
import hashlib
import os
from pathlib import Path
import shutil
import struct
import subprocess
from tempfile import TemporaryDirectory
from urllib.error import HTTPError, URLError
from urllib.request import urlopen
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

HERE = Path(__file__).resolve().parent
API = ("https://hub.spigotmc.org/nexus/content/repositories/snapshots/org/spigotmc/spigot-api/"
       "1.8.8-R0.1-SNAPSHOT/spigot-api-1.8.8-R0.1-20160221.082514-43.jar",
       "bc50bbc4d8226d75d0d75460828567b4580841d5987cae5c1d89b321f8ffc071")
GSON = ("https://repo.maven.apache.org/maven2/com/google/code/gson/gson/2.2.4/gson-2.2.4.jar",
        "c0328cd07ca9e363a5acd00c1cf4afe8cf554bd6d373834981ba05cebec687fb")


def download(pin):
    """Retry temporary errors at trusted mirrors. Reject a checksum mismatch immediately."""
    url, expected = pin
    candidates = [url]
    central = "https://repo.maven.apache.org/maven2/"
    if url.startswith(central + "com/google/code/gson/gson/"):
        suffix = url.removeprefix(central)
        candidates = ["https://libraries.minecraft.net/" + suffix, url,
                      "https://maven-central.storage-download.googleapis.com/maven2/" + suffix]
    last = None
    for candidate in candidates:
        try:
            with urlopen(candidate, timeout=40) as response:
                data = response.read(8 * 1024 * 1024 + 1)
        except HTTPError as exc:
            if exc.code not in (408, 429, 500, 502, 503, 504):
                raise
            last = exc
            continue
        except (URLError, TimeoutError) as exc:
            last = exc
            continue
        if hashlib.sha256(data).hexdigest() != expected:
            raise ValueError("Official dependency checksum mismatch: " + url.rsplit("/", 1)[-1])
        return data
    raise OSError("No verified dependency source responded") from last


def dependency(override, pin, cache, marker):
    url, expected = pin
    path = override.resolve() if override else cache / url.rsplit("/", 1)[-1]
    if not override:
        if not path.exists():
            cache.mkdir(parents=True, exist_ok=True)
            path.write_bytes(download(pin))
        if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
            raise ValueError("Cached dependency checksum mismatch: " + path.name)
    with ZipFile(path) as jar:
        jar.getinfo(marker)
    return path


def legacy_class(data):
    """Bind the 1.7.10 host Gson namespace and its verified shutdown listener."""
    if data[:4] != b"\xca\xfe\xba\xbe" or len(data) < 16:
        raise ValueError("Not a Java class")
    count = struct.unpack_from(">H", data, 8)[0]
    result = bytearray(data[:10])
    offset, index = 10, 1
    widths = {3:4, 4:4, 5:8, 6:8, 7:2, 8:2, 9:4, 10:4, 11:4, 12:4, 15:3, 16:2,
              17:4, 18:4, 19:2, 20:2}
    names, classes, class_offsets = {}, {}, {}
    methods, signatures = [], {}
    source = b"com/google/gson/"
    target = b"org/bukkit/craftbukkit/libs/" + source
    while index < count:
        tag = data[offset]
        result.append(tag)
        offset += 1
        if tag == 1:
            size = struct.unpack_from(">H", data, offset)[0]
            offset += 2
            name = data[offset:offset+size]
            if len(name) != size or target in name:
                raise ValueError("Invalid or already relocated UTF8 record")
            names[index] = name
            changed = name.replace(source, target)
            result.extend(struct.pack(">H", len(changed)))
            result.extend(changed)
            offset += size
        else:
            width = widths[tag]
            if tag == 7:
                classes[index] = struct.unpack_from(">H", data, offset)[0]
                class_offsets[index] = len(result)
            elif tag == 10:
                methods.append((len(result), *struct.unpack_from(">HH", data, offset)))
            elif tag == 12:
                signatures[index] = struct.unpack_from(">HH", data, offset)
            result.extend(data[offset:offset+width])
            offset += width
            if tag in (5,6):
                index += 1
        index += 1
    this_class = struct.unpack_from(">H", data, offset + 2)[0]
    if index != count or not names[classes[this_class]].startswith(b"cn/pixeltail/whitelist/"):
        raise ValueError("Only PixelTail class files may be relocated")
    namespace = b"cn/pixeltail/whitelist/bukkit/"
    if names[classes[this_class]] == namespace + b"WhitelistPlugin":
        # Keep superclass index, constructor descriptor, member descriptors,
        # bytecodes and stack maps intact. Only the 1.7.10 entry point inherits
        # the monitor and calls its read() instead of the ordinary classifier.
        parent = struct.unpack_from(">H", data, offset + 4)[0]
        if names[classes[parent]] != b"org/bukkit/plugin/java/JavaPlugin" or count >= 65535:
            raise ValueError("Unexpected Bukkit entrypoint superclass")
        original = namespace + b"ExitEvidence"
        expected = (b"read", b"(Ljava/lang/Object;Ljava/lang/String;)L" + original + b";")
        constructors, readers = [], []
        for position, owner, signature in methods:
            symbol = tuple(names[i] for i in signatures[signature])
            if owner == parent:
                constructors.append(symbol)
            if names[classes[owner]] == original and symbol == expected:
                readers.append(position)
        if constructors != [(b"<init>", b"()V")] or len(readers) != 1:
            raise ValueError("Unexpected Bukkit constructor or exit method")
        supplement = namespace + b"LegacyExitEvidence"
        result.extend(struct.pack(">BH", 1, len(supplement)) + supplement)
        struct.pack_into(">H", result, 8, count + 1)
        struct.pack_into(">H", result, class_offsets[parent], count)
        struct.pack_into(">H", result, readers[0], parent)
    result.extend(data[offset:])
    if source in bytes(result).replace(target, b"") or source in data[offset:]:
        raise ValueError("Unexpected reference outside the constant pool")
    return bytes(result)


def build():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--api-jar", type=Path)
    p.add_argument("--gson-jar", type=Path)
    p.add_argument("--java-home", type=Path)
    p.add_argument("--release", type=int, default=8)
    p.add_argument("--cache", type=Path, default=Path.home() / ".cache" / "pixeltail" / "bukkit-api")
    p.add_argument("--common-source", type=Path, default=HERE.parents[2] / "common" / "src")
    p.add_argument("--test", action="store_true")
    p.add_argument("--legacy-1-7-10", action="store_true", dest="legacy_host",
                   help="Use PaperSpigot 1.7.10's relocated host Gson instead of the ordinary Gson namespace")
    p.add_argument("--legacy-test-jar", type=Path, help="Patched PaperSpigot 1.7.10 jar for host namespace test")
    p.add_argument("--output", type=Path)
    args = p.parse_args()
    if args.release < 8:
        p.error("Java 8 or later required")
    api = dependency(args.api_jar, API, args.cache, "org/bukkit/plugin/java/JavaPlugin.class")
    gson = dependency(args.gson_jar, GSON, args.cache, "com/google/gson/JsonObject.class")
    home = args.java_home or (Path(os.environ["JAVA_HOME"]) if "JAVA_HOME" in os.environ else None)

    def tool(exe):
        path = str(home.resolve() / "bin" / (exe + (".exe" if os.name == "nt" else ""))) if home else shutil.which(exe)
        if not path:
            raise FileNotFoundError(exe)
        return path

    version = subprocess.check_output([tool("javac"), "-version"], stderr=subprocess.STDOUT, text=True)
    legacy = "javac 1.8" in version
    if legacy and args.release != 8:
        p.error("Use JDK 9+ for --release other than 8")
    flags = ["-source", "8", "-target", "8"] if legacy else ["--release", str(args.release)]
    cmd = [tool("javac"), *flags, "-encoding", "UTF-8", "-proc:none"]
    sources = sorted((HERE / "src").rglob("*.java")) + sorted(args.common_source.resolve().rglob("*.java"))
    if args.legacy_host:
        sources.append(HERE / "legacy/LegacyExitEvidence.java")
    tag = "-1.7.10" if args.legacy_host else ""
    archive = (args.output or HERE / "build" / ("pixeltail-whitelist-bukkit" + tag + "-0.6.0.jar")).resolve()
    archive.parent.mkdir(exist_ok=True, parents=True)
    with TemporaryDirectory(prefix="build-", dir=archive.parent) as directory:
        work = Path(directory)
        classes = work / "classes"
        classes.mkdir()
        libraries = os.pathsep.join(map(str, [api, gson]))
        subprocess.run([*cmd, "-cp", libraries, "-d", classes, *sources], check=True)
        if args.test:
            tests = work / "tests"
            tests.mkdir()
            classpath = os.pathsep.join([str(classes), libraries])
            checks = [path for path in sorted((HERE / "tests").glob("*.java"))
                      if args.legacy_host or path.name != "LegacyExitChecks.java"]
            subprocess.run([*cmd, "-cp", classpath, "-d", tests, *checks], check=True)
            subprocess.run([tool("java"), "-Xmx128m", "-ea", "-cp", str(tests) + os.pathsep + classpath,
                            "cn.pixeltail.whitelist.bukkit.BukkitChecks"], check=True, cwd=work)
        entries = {
            "META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\r\npaperweight-mappings-namespace: mojang\r\n\r\n",
            "plugin.yml": (HERE / "resources" / "plugin.yml").read_bytes().replace(b"\r\n", b"\n"),
        }
        for source in sorted(classes.rglob("*.class")):
            name = source.relative_to(classes).as_posix()
            data = source.read_bytes()
            if not name.startswith("cn/pixeltail/whitelist/") or struct.unpack(">H", data[6:8])[0] != args.release + 44:
                raise RuntimeError("Unexpected class: " + name)
            entries[name] = legacy_class(data) if args.legacy_host else data
        for name in ("WhitelistHttp", "BridgeTelemetry", "WhitelistClaims", "bukkit/WhitelistPlugin",
                     "bukkit/BindingCommand", "bukkit/BindingInput"):
            if "cn/pixeltail/whitelist/" + name + ".class" not in entries:
                raise RuntimeError("Missing class: " + name)
        supplement = "cn/pixeltail/whitelist/bukkit/LegacyExitEvidence.class"
        if (supplement in entries) != args.legacy_host:
            raise RuntimeError("Incorrect Bukkit variant")
        staged = work / "plugin.jar"
        with ZipFile(staged, "w") as jar:
            for name, data in entries.items():
                info = ZipInfo(name, (2026, 12, 26, 0, 0, 0))
                info.create_system = 3
                info.external_attr = 0o100644 << 16
                jar.writestr(info, data, ZIP_DEFLATED)
        if args.test and args.legacy_host:
            subprocess.run([tool("java"), "-Xmx128m", "-ea", "-cp", os.pathsep.join(map(str,[tests, staged, api, gson])),
                            "cn.pixeltail.whitelist.bukkit.LegacyExitChecks"], check=True, cwd=work)
        if args.legacy_test_jar:
            if not (args.test and args.legacy_host):
                p.error("--legacy-test-jar requires --test --legacy-1-7-10")
            host = args.legacy_test_jar.resolve()
            with ZipFile(host) as jar:
                jar.getinfo("org/bukkit/craftbukkit/libs/com/google/gson/Gson.class")
            for source in tests.rglob("*.class"):
                source.write_bytes(legacy_class(source.read_bytes()))
            isolated = work / "legacy"
            isolated.mkdir()
            subprocess.run([tool("java"), "-Xmx128m", "-ea", "-cp", os.pathsep.join(map(str,[tests,staged,host])),
                            "cn.pixeltail.whitelist.bukkit.BukkitChecks"], check=True, cwd=isolated)
            subprocess.run([tool("java"), "-Xmx128m", "-ea", "-cp", os.pathsep.join(map(str,[tests,staged,host])),
                            "cn.pixeltail.whitelist.bukkit.LegacyExitChecks"], check=True, cwd=isolated)
            # The 1.7.10 host deliberately exposes two getOnlinePlayers() methods
            # with incompatible return types, which java.lang.reflect.Proxy rejects.
            # Use the pinned API for these proxies and the host for relocated libraries.
            subprocess.run([tool("java"), "-Xmx128m", "-ea", "-cp", os.pathsep.join(map(str,[tests,staged,api,host])),
                            "cn.pixeltail.whitelist.bukkit.BindingHostChecks"], check=True, cwd=isolated)
        staged.replace(archive)
    print(hashlib.sha256(archive.read_bytes()).hexdigest(), archive)


if __name__ == "__main__":
    build()
