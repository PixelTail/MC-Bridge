"""Offline tests using synthetic declarations. No game runtime or network is needed."""

from __future__ import annotations

import hashlib
import io
import tempfile
import unittest
from pathlib import Path
from struct import pack
from zipfile import ZipFile

if __package__:
    from . import generate, names, public_api
else:
    import generate
    import names
    import public_api


def fixture(owner, declarations=(), parent="java/lang/Object", public=True):
    """Class header with enough declaration data for the inventory reader."""
    pool = []

    def utf(value):
        encoded = value.encode("ascii")
        pool.append(pack(">BH", 1, len(encoded)) + encoded)
        return len(pool)

    def cls(value):
        pool.append(pack(">BH", 7, utf(value)))
        return len(pool)

    this, base = cls(owner), cls(parent)
    fields, methods = [], []
    for flags, name, desc in declarations:
        section = methods if desc.startswith("(") else fields
        section.append(pack(">HHHH", flags, utf(name), utf(desc), 0))
    return b"".join((
        pack(">IHHH", 0xCAFEBABE, 0, 52, len(pool) + 1), *pool,
        pack(">HHHHH", 0x420 | int(public), this, base, 0, len(fields)), *fields,
        pack(">H", len(methods)), *methods, pack(">H", 0),
    ))


class PublicMappingsTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)

    def text(self, name, body):
        path = self.root / name
        path.write_text(body, encoding="utf-8")
        return path

    def test_exact_overload_and_inherited_public_only(self):
        members = [(1, "a", "(Ljava/util/UUID;)Lb;"), (1, "a", "(Ljava/lang/String;)Lb;"),
                   (2, "key", "()V"), (4, "field", "I")]
        api = {
            "a": public_api.read_public_api(fixture("a", members), "a"),
            "b": public_api.read_public_api(fixture("b", parent="a"), "b"),
        }
        self.assertEqual(len(api["a"].members), 2)
        private = public_api.read_public_api(fixture("c", members, public=False), "c")
        self.assertFalse(private.public)
        self.assertFalse(private.members)
        path = self.text("server.txt", "\n".join((
            "com.example.Roster -> a:",
            "    1:1:com.example.Member player(java.util.UUID) -> a",
            "    2:4:com.example.Member player(java.lang.String) -> a",
            "com.example.Member -> b:",
        )))
        named = names.mojang_classes(path)
        readable = names.mojang_members(path, named, api)
        self.assertEqual(
            generate._match(api, "b", generate.EXTERNAL, readable, "player(UUID)").desc,
            "(Ljava/util/UUID;)Lb;",
        )
        self.assertIsNone(generate._match(api, "a", generate.EXTERNAL, readable, "player(Object)"))
        self.assertIsNone(generate._match(api, "a", generate.EXTERNAL, readable, "key()"))

    def test_tiny_preserves_descriptors_and_unknown_namespaces_fail(self):
        path = self.text("tiny", (
            "tiny\t2\t0\tofficial\tintermediary\n"
            "c\ta\tx/Server\n"
            "\tm\t()Lb;\ta\tmethod_7\n"
            "\tf\t[Lb;\ta\tfield_9\n"
            "c\tb\tx/Player\n"
        ))
        classes, symbols = names.read_intermediary(path, {"a"})
        self.assertEqual(symbols["a", "a", "()Lb;"], "method_7")
        self.assertEqual(symbols["a", "a", "[Lb;"], "field_9")
        self.assertEqual(names.translate_desc("([Lb;II)La;", classes), "([Lx/Player;II)Lx/Server;")
        invalid = self.text("wrong.tiny", "tiny\t2\t0\tnamed\tintermediary\n")
        with self.assertRaises(ValueError):
            names.read_intermediary(invalid, {"a"})

    def test_tsrg_versions_and_legacy_csv(self):
        tsrg1 = self.text("one.tsrg", "a example/Type\n\ta field_1\n\tb ()V func_2\n")
        tsrg2 = self.text("two.tsrg", (
            "tsrg2 obf srg id\na example/Type 1\n\ta field_1 2\n\tb ()V func_2 3\n\t\tstatic\n"
        ))
        self.assertEqual(names.read_srg(tsrg1, {"a"}), names.read_srg(tsrg2, {"a"}))
        _, symbols = names.read_srg(tsrg1, {"a"})
        api = {"a": public_api.read_public_api(fixture("a", [(1, "a", "I")]), "a")}
        names.fields_with_descriptors(symbols, api)
        self.assertEqual(symbols["a", "a", "I"], "field_1")
        archive = self.root / "mcp.zip"
        with ZipFile(archive, "w") as z:
            z.writestr("fields.csv", "searge,name,side,desc\nfield_1,counter,2,\n")
            z.writestr("methods.csv", "searge,name,side,desc\nfunc_2,read,2,\n")
        result = names.legacy_members(archive, symbols)
        self.assertEqual(result["a", "a", "I"], "counter")
        self.assertEqual(result["a", "b", "()V"], "read")

    def test_runtime_verifies_field_and_method_descriptors_and_inheritance(self):
        patch, base = self.root / "patch.jar", self.root / "base.jar"
        with ZipFile(patch, "w") as archive:
            archive.writestr("a.class", fixture("a", parent="b"))
        with ZipFile(base, "w") as archive:
            archive.writestr("b.class", fixture("b", [(1, "a", "I"), (1, "b", "()Ljava/lang/String;")]))
        data = {"class.T": "a", "T.count": "a", "T.count.desc": "I", "T.count.kind": "field",
                "T.describe": "b", "T.describe.desc": "()Ljava/lang/String;"}
        self.assertEqual(generate.verify_runtime(data, [patch, base]), 2)
        data["T.describe.desc"] = "(I)Ljava/lang/String;"
        with self.assertRaisesRegex(ValueError, "T.describe"):
            generate.verify_runtime(data, [patch, base])

    def test_bundle_checks_version_and_embedded_hash(self):
        data = io.BytesIO()
        with ZipFile(data, "w") as archive:
            archive.writestr("x.class", fixture("x"))
        bundle = self.root / "bundle.jar"
        digest = hashlib.sha256(data.getvalue()).hexdigest()
        for check in (digest, "0" * 64):
            with ZipFile(bundle, "w") as archive:
                archive.writestr("META-INF/versions.list", f"{check}\t1.20.1\tserver.jar\n")
                archive.writestr("META-INF/versions/server.jar", data.getvalue())
            with self.assertRaises(ValueError), public_api.game_archive(bundle, "1.19.2"):
                self.fail("wrong version")
            if check == digest:
                with public_api.game_archive(bundle, "1.20.1") as archive:
                    self.assertIn("x.class", archive.namelist())
            else:
                with self.assertRaises(ValueError), public_api.game_archive(bundle, "1.20.1"):
                    self.fail("wrong nested digest")

    def test_resource_is_deterministic_and_rejects_line_injection(self):
        path = self.root / "build" / "bridge.properties"
        payload = {"z": "x", "a": "(Ljava/lang/String;)[Lx/Member;"}
        generate.write_properties(path, payload)
        self.assertEqual(path.read_bytes(), b"a=(Ljava/lang/String;)[Lx/Member;\nz=x\n")
        with self.assertRaises(ValueError):
            generate.write_properties(path, {"a": "value\nbad=extra"})
        with self.assertRaisesRegex(ValueError, "Missing public"):
            generate.check_contract(payload)

    def test_entry_constructor_must_accept_the_current_profile_type(self):
        raw = fixture("entry", [(1, "<init>", "(Lcom/mojang/authlib/GameProfile;)V")])
        api = {"entry": public_api.read_public_api(raw, "entry")}
        generate._check_constructors(api, {"UserWhiteListEntry": "entry"})
        with self.assertRaisesRegex(ValueError, "UserWhiteListEntry"):
            generate._check_constructors(api, {"UserWhiteListEntry": "entry", "NameAndId": "new"})


if __name__ == "__main__":
    unittest.main()
