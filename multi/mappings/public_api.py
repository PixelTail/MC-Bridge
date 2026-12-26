"""Offline public API inventory for the build tool. Never loads or runs game classes."""

from __future__ import annotations

import hashlib
import io
import json
from contextlib import contextmanager
from dataclasses import dataclass
from struct import unpack_from
from zipfile import ZipFile


@dataclass(frozen=True)
class Member:
    owner: str
    name: str
    desc: str
    flags: int

    @property
    def field(self):
        return not self.desc.startswith("(")


@dataclass(frozen=True)
class ClassAPI:
    parents: tuple[str, ...]
    members: tuple[Member, ...]
    public: bool


@contextmanager
def game_archive(path, version):
    """Open a standalone server JAR or the exact game nested in an official bundle."""
    with ZipFile(path) as archive:
        files = archive.namelist()
        if "META-INF/versions.list" in files:
            rows = archive.read("META-INF/versions.list").decode("utf-8").splitlines()
            matching = [r.split("\t") for r in rows if r and r.split("\t")[1:2] == [version]]
            if len(matching) != 1 or len(matching[0]) != 3:
                raise ValueError(f"No unique {version} server in this bundle")
            digest, _, filename = matching[0]
            entry = archive.getinfo("META-INF/versions/" + filename)
            if entry.file_size > 256 * 1024 * 1024:
                raise ValueError("Unexpectedly large bundled game")
            inner = archive.read(entry)
            if hashlib.sha256(inner).hexdigest() != digest.lower():
                raise ValueError("Nested game does not match versions.list")
            with ZipFile(io.BytesIO(inner)) as game:
                yield game
        else:
            if "version.json" in files:
                identity = json.loads(archive.read("version.json")).get("id")
                if identity and identity != version:
                    raise ValueError(f"Expected {version} but found {identity}")
            yield archive


def read_public_api(raw: bytes, owner: str) -> ClassAPI:
    """Read JVM class header, parent links and public member declarations only.

    Skip every attribute by its byte length, including method bodies. Names
    and descriptors used by the bridge contain ASCII only.
    """
    if raw[:4] != b"\xca\xfe\xba\xbe":
        raise ValueError(f"Invalid class header for {owner}")
    pos = 8

    def u2():
        nonlocal pos
        value, = unpack_from(">H", raw, pos)
        pos += 2
        return value

    pool = [None] * u2()
    index = 1
    sizes = {3: 4, 4: 4, 5: 8, 6: 8, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4,
             15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
    while index < len(pool):
        tag = raw[pos]
        pos += 1
        if tag == 1:
            size = u2()
            pool[index] = raw[pos:pos + size].decode("utf-8", "replace")
            pos += size
        elif tag == 7:
            pool[index] = u2()
        elif tag in sizes:
            pos += sizes[tag]
            if tag in (5, 6):
                index += 1
        else:
            raise ValueError(f"Unsupported constant pool tag {tag} in {owner}")
        index += 1

    flags, this, parent = u2(), u2(), u2()
    if pool[pool[this]] != owner:
        raise ValueError(f"Class path disagrees with class name for {owner}")
    interfaces = [u2() for _ in range(u2())]
    parents = tuple(pool[pool[n]] for n in [parent, *interfaces] if n)
    public = bool(flags & 1)
    members = []
    for _ in range(2):  # fields, then methods
        for _ in range(u2()):
            access, name, desc = u2(), u2(), u2()
            if public and access & 1:
                members.append(Member(owner, pool[name], pool[desc], access))
            for _ in range(u2()):
                _, size = unpack_from(">HI", raw, pos)
                pos += 6 + size
                if pos > len(raw):
                    raise ValueError(f"Invalid member attribute in {owner}")
    return ClassAPI(parents, tuple(members), public)


def inventory(jar: ZipFile, roots, extra_jars=()) -> dict[str, ClassAPI]:
    """Read only requested game types and their transitive parents in this JAR."""
    todo = set(roots)
    seen = set()
    result = {}
    while todo:
        name = todo.pop()
        if name in seen:
            continue
        seen.add(name)
        location = name + ".class"
        for source in (jar, *extra_jars):
            try:
                info = source.getinfo(location)
                break
            except KeyError:
                continue
        else:
            continue  # The parent may belong to a platform library (e.g. Java).
        if info.file_size > 16 * 1024 * 1024:
            raise ValueError(f"Unexpected class size for {name}")
        api = read_public_api(source.read(info), name)
        result[name] = api
        todo.update(api.parents)
    return result


def hierarchy(classes: dict[str, ClassAPI], root: str):
    """Visit the selected class first, then inherited public declarations."""
    queue, seen = [root], set()
    for owner in queue:
        if owner in seen or owner not in classes:
            continue
        seen.add(owner)
        yield owner
        queue.extend(classes[owner].parents)
