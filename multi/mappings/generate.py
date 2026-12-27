"""Generate the bridge's small Java Properties resource without running Minecraft.

Use --game-jar for the vanilla (unbundled) dedicated server. Mapping files
are local build inputs. The output contains only selected public symbols.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from contextlib import ExitStack
from pathlib import Path
from zipfile import BadZipFile, ZipFile

if __package__:
    from . import names
    from .public_api import game_archive, hierarchy, inventory
    from .spec import CLASS_NAMES, EXTERNAL, LEGACY_CLASSES, LEGACY_LOOKUPS, LOOKUPS
else:
    import names
    from public_api import game_archive, hierarchy, inventory
    from spec import CLASS_NAMES, EXTERNAL, LEGACY_CLASSES, LEGACY_LOOKUPS, LOOKUPS


def game_version(version):
    if not re.fullmatch(r"[0-9]+\.[0-9]+(?:\.[0-9]+)?", version):
        raise ValueError("Expected a numeric Minecraft release")
    return tuple(map(int, version.split(".")))


def _present(*paths):
    return next((p for p in paths if p and p.is_file()), None)


def _input(explicit, label, *candidates):
    if explicit:
        if explicit.is_file():
            return explicit
        raise FileNotFoundError(f"Missing {label}: {explicit}")
    file = _present(*candidates)
    if not file:
        raise FileNotFoundError(f"Missing {label}. Pass a local path via {label}.")
    return file


def inputs(args):
    """Accept explicit CI paths or the verified Fabric/Forge preparation layout."""
    version = game_version(args.mc)
    fabric = args.cache / "fabric" / args.mc
    forge = args.cache / "forge" / args.loader / args.mc
    local = fabric if args.loader == "fabric" else forge
    manifest_path = local / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8-sig")) if manifest_path.is_file() else {}
    if (manifest.get("mc", args.mc) != args.mc or manifest.get("minecraft", args.mc) != args.mc
            or manifest.get("loader", args.loader) != args.loader):
        raise ValueError("Prepared manifest belongs to another game version or loader")

    def from_manifest(key):
        raw = manifest.get(key)
        return Path(raw) if isinstance(raw, str) and raw else None

    original = local / "server/libraries/net/minecraft/server" / args.mc
    game = _input(args.game_jar, "--game-jar",
                  from_manifest("game_jar") if args.loader == "fabric" else None,
                  local / "server" / f"minecraft_server.{args.mc}.jar",
                  original / f"server-{args.mc}.jar", original / f"server-{args.mc}-bundled.jar",
                  local / "game.jar", local / "server.jar")
    mojmap = runtime = None
    if (1, 14) <= version < (26,):
        mojmap = _input(args.mojmap, "--mojmap", from_manifest("mojmap"),
                        local / "mappings" / "server.txt", local / "server.txt")
    if args.loader == "fabric" and version < (26,):
        runtime = _input(args.tiny, "--tiny", from_manifest("mappings"), fabric / "mappings.tiny")
    if args.loader == "forge" and version < (1, 20, 5):
        runtime = _input(args.tsrg, "--tsrg", from_manifest("tsrg"), forge / "mappings" / "joined.tsrg")
    mcp = None
    if version < (1, 14):
        mcp = _input(getattr(args, "mcp", None), "--mcp", forge / "mappings" / "mcp.zip")
    return game, mojmap, runtime, mcp


def _classes(named, aliases):
    raw = dict(EXTERNAL)
    for alias, options in aliases.items():
        for option in options:
            internal = "net/minecraft/" + option.replace(".", "/")
            if internal in named:
                raw[alias] = named[internal]
                break
    return raw


def _check_constructors(api, types):
    """Constructors use their literal JVM name rather than a mapped member alias."""
    profile = types.get("NameAndId", EXTERNAL["GameProfile"])
    for name, signature in (
        ("UserWhiteListEntry", f"(L{profile};)V"),
        ("NameAndId", "(Ljava/util/UUID;Ljava/lang/String;)V"),
        ("TextComponent", "(Ljava/lang/String;)V"),
    ):
        if name not in types:
            continue
        definition = api.get(types[name])
        if not definition or not any(m.name == "<init>" and m.desc == signature
                                     for m in definition.members):
            raise ValueError(f"Missing public constructor for {name}")


def _match(classes, root, raw_types, readable, signature):
    """Resolve a declared/inherited *public* method by parameters, not by argument count."""
    key, paren, tail = signature.partition("(")
    if paren:
        args = tail[:-1].split(",") if tail[:-1] else []
        if any(a.rstrip("[]") not in raw_types and a.rstrip("[]") not in names.PRIMITIVE for a in args):
            return None
        prefix = "(" + "".join(names.descriptor(a, raw_types) for a in args) + ")"
    for owner in hierarchy(classes, root):
        candidates = []
        for member in classes[owner].members:
            if member.field != (paren == ""):
                continue
            if readable.get((owner, member.name, member.desc), member.name) != key:
                continue
            if paren and not member.desc.startswith(prefix):
                continue
            candidates.append(member)
        if candidates:
            ordinary = [m for m in candidates if not m.flags & 0x1000]
            chosen = ordinary or candidates
            if len(chosen) != 1:
                raise ValueError(f"Multiple public signatures for {root}.{signature}")
            return chosen[0]
    return None


def _runtime_name(classes, member, readable, mapped, lookup):
    """A virtual override can inherit an intermediary mapping from a declaring parent."""
    for owner in hierarchy(classes, member.owner):
        value = mapped.get((owner, member.name, member.desc))
        if value:
            return value
    # Public library names like Supplier.get() intentionally remain unmapped.
    if readable.get((member.owner, member.name, member.desc), member.name) == member.name:
        return member.name
    raise ValueError(f"No exact runtime mapping for {lookup} on {member.owner}{member.desc}")


def build(mc, loader, jar, mojmap=None, runtime=None, mcp=None):
    version = game_version(mc)
    legacy = version < (1, 14)
    if legacy and (loader != "forge" or not runtime or not mcp):
        raise ValueError("Legacy releases require Forge, TSRG and MCP CSV inputs")
    aliases = LEGACY_CLASSES if legacy else CLASS_NAMES
    lookups = LEGACY_LOOKUPS if legacy else LOOKUPS
    with game_archive(jar, mc) as archive:
        if legacy:
            runtime_classes, _ = names.read_srg(runtime)
            named = {value: raw for raw, value in runtime_classes.items()}
        elif mojmap:
            named = names.mojang_classes(mojmap)
        else:
            named = {n[:-6]: n[:-6] for n in archive.namelist() if n.endswith(".class")}
        raw_types = _classes(named, aliases)
        api = inventory(archive, raw_types.values())
    if "MinecraftServer" not in raw_types or raw_types["MinecraftServer"] not in api:
        raise ValueError("No matching public server API. Use the unbundled vanilla game JAR.")
    _check_constructors(api, raw_types)
    readable = names.mojang_members(mojmap, named, api) if mojmap else {}
    to_named = {raw: logical for logical, raw in named.items()}
    namespace = "mojmap"
    translated, symbols = to_named, readable
    if loader == "fabric" and runtime:
        namespace = "intermediary"
        translated, symbols = names.read_intermediary(runtime, api)
    elif loader == "forge" and version < (1, 20, 5):
        namespace = "srg"
        mapped_classes, symbols = names.read_srg(runtime, api)
        names.fields_with_descriptors(symbols, api)
        if legacy:
            readable = names.legacy_members(mcp, symbols)
        # Since 1.17 Forge runtime classes retain their official Mojang names.
        # MCPConfig C_* identifiers are not binary names in the installed JAR.
        translated = to_named if version >= (1, 17) else mapped_classes

    result = {"mc": mc, "loader": loader, "namespace": namespace,
              "class.GameProfile": EXTERNAL["GameProfile"].replace("/", ".")}
    for alias, raw in sorted(raw_types.items()):
        if alias in EXTERNAL or raw not in api or not api[raw].public:
            continue
        target = translated.get(raw, raw)
        if "/" not in target:
            raise ValueError(f"Unresolved runtime class for {alias}")
        result["class." + alias] = target.replace("/", ".")
        for key, alternatives in lookups.get(alias, {}).items():
            member = None
            for signature in alternatives.split():
                member = _match(api, raw, raw_types, readable, signature)
                if member:
                    break
            if member is None:
                continue
            lookup = alias + "." + key
            result[lookup] = _runtime_name(api, member, readable, symbols, lookup)
            result[lookup + ".desc"] = names.translate_desc(member.desc, translated)
            if member.field:
                result[lookup + ".kind"] = "field"
    check_contract(result)
    return result


def check_contract(data):
    """Fail the build if a core capability loses all public implementations."""
    required = (
        "class.MinecraftServer", "class.UserWhiteListEntry", "class.GameProfile",
        "MinecraftServer.getPlayerList", "MinecraftServer.getServerDirectory",
        "MinecraftServer.isRunning", "MinecraftServer.isStopped", "MinecraftServer.isSameThread",
        "MinecraftServer.getCommands", "class.CommandSource", "CommandSource.sendSystemMessage",
        "CommandSource.acceptsSuccess", "Component.getString",
        "PlayerList.getWhiteList", "PlayerList.getPlayers", "PlayerList.getPlayer",
        "PlayerList.isWhiteListed", "PlayerList.isOp", "PlayerList.getOps",
        "UserWhiteList.getUserList", "StoredUserList.get",
        "StoredUserList.getFile", "StoredUserList.isEmpty", "StoredUserList.add",
        "StoredUserList.remove", "StoredUserList.save", "ServerPlayer.getGameProfile",
        "ServerPlayer.getUUID", "ServerPlayer.getStats", "ServerPlayer.connection",
        "ServerPlayer.getChatVisibility", "ChatVisibility.HIDDEN", "ServerGamePacketListenerImpl.player",
        "ServerGamePacketListenerImpl.disconnect", "ServerStatsCounter.getValueByStat", "Stats.PLAY_TIME",
    )
    alternatives = (
        ("StoredUserList.getEntries", "UserWhiteList.getByName"),
        ("ServerPlayer.sendSystemMessage", "ServerPlayer.sendMessage"),
        ("Component.literal", "class.TextComponent"),
        ("PlayerList.isUsingWhitelist", "MinecraftServer.isUsingWhitelist"),
        ("PlayerList.setUsingWhiteList", "MinecraftServer.setUsingWhitelist"),
    )
    # The native command collector requires explicit result evidence. A
    # String-returning dedicated-server console method is not that evidence.
    if data.get("mc") == "1.12.2":
        required += ("Commands.executeCommand", "Commands.commandMap", "LegacyHandler.register",
                     "LegacyCommand.getName", "LegacyCommand.getUsage", "LegacyCommand.getAliases",
                     "LegacyCommand.checkPermission", "LegacyCommand.execute",
                     "LegacyCommand.getTabCompletions", "LegacyCommand.isUsernameIndex")
    else:
        required += ("MinecraftServer.createCommandSourceStack", "CommandSourceStack.withCallback",
                     "CommandSource.acceptsFailure", "CommandSource.shouldInformAdmins",
                     "CommandSourceStack.getServer", "CommandSourceStack.getEntity", "Commands.sendCommands")
        version = game_version(data.get("mc", "0.0"))
        if version < (26, 4):
            required += ("Commands.getDispatcher",)
        if version >= (1, 21, 11):
            required += ("ServerPlayer.commandSource",)
        alternatives += (("Commands.performPrefixedCommand", "Commands.performCommand"),)
        if "CommandSourceStack.withSource" not in data:
            required += ("ServerGamePacketListenerImpl.handleChat", "CommandSourceStack.withSuppressedOutput")
            required += tuple("CommandSourceStack." + key for key in (
                "getPosition", "getRotation", "getLevel", "getTextName", "getDisplayName",
                "getEntity", "hasPermission",
            ))
        if not data.get("CommandSourceStack.withCallback.desc", "").startswith(
                "(Lcom/mojang/brigadier/ResultConsumer;)"):
            required += ("class.CommandResultCallback", "CommandResultCallback.onResult",
                         "CommandResultCallback.onSuccess", "CommandResultCallback.onFailure")
    missing = [key for key in required if key not in data]
    missing += [" or ".join(group) for group in alternatives if not set(group).intersection(data)]
    if missing:
        raise ValueError("Missing public bridge lookups: " + ", ".join(missing))


def verify_runtime(data, jars):
    """Check the generated names and descriptors against the loader's public class files."""
    if not jars:
        raise ValueError("No runtime JARs supplied")
    classes = {key[6:]: value.replace(".", "/") for key, value in data.items()
               if key.startswith("class.") and key != "class.GameProfile"}
    with ExitStack() as stack:
        archives = [stack.enter_context(ZipFile(jar)) for jar in jars]
        api = inventory(archives[0], classes.values(), archives[1:])
    _check_constructors(api, classes)
    missing = ["class." + key for key, owner in classes.items() if owner not in api or not api[owner].public]
    count = 0
    for key, desc in data.items():
        if not key.endswith(".desc"):
            continue
        lookup = key[:-5]
        root = classes[lookup.partition(".")[0]]
        field = data.get(lookup + ".kind") == "field"
        if not any(m.name == data[lookup] and m.desc == desc and m.field == field
                   for owner in hierarchy(api, root) for m in api[owner].members):
            missing.append(lookup)
        count += 1
    if missing:
        raise ValueError("Runtime declarations differ: " + ", ".join(missing))
    return count


def write_properties(output, data):
    """Write deterministic ASCII only, with no timestamps, credentials or input paths."""
    for key, value in data.items():
        if not re.fullmatch(r"[a-zA-Z0-9_.]+", key) or not re.fullmatch(r"[\w.$/();\[\]-]+", value, re.ASCII):
            raise ValueError(f"Invalid resource value for {key}")
    content = "".join(f"{k}={v}\n" for k, v in sorted(data.items())).encode("ascii")
    output.parent.mkdir(parents=True, exist_ok=True)
    temp = output.with_name(f".{output.name}.{os.getpid()}.tmp")
    try:
        temp.write_bytes(content)
        temp.replace(output)
    finally:
        temp.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mc", required=True)
    parser.add_argument("--loader", required=True, choices=("fabric", "forge", "neoforge"))
    parser.add_argument("--cache", type=Path, default=Path.cwd())
    parser.add_argument("--game-jar", type=Path)
    parser.add_argument("--mojmap", type=Path)
    parser.add_argument("--tiny", type=Path)
    parser.add_argument("--tsrg", type=Path)
    parser.add_argument("--mcp", type=Path, help="MCP snapshot CSV ZIP for 1.12.2 or 1.13.2")
    parser.add_argument("--runtime-jar", action="append", type=Path,
                        help="Verify against a prepared runtime game JAR. Repeat for split JARs, patches first.")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    try:
        paths = inputs(args)
        result = build(args.mc, args.loader, *paths)
        if args.runtime_jar:
            verify_runtime(result, args.runtime_jar)
        output = args.output or args.cache / "mappings" / args.loader / args.mc / "bridge.properties"
        if any(p and p.resolve() == output.resolve() for p in (*paths, *(args.runtime_jar or []))):
            raise ValueError("The output must not replace a build input")
        write_properties(output, result)
    except (OSError, ValueError, KeyError, BadZipFile) as error:
        print(f"{args.mc} {args.loader}: {error}", file=sys.stderr)
        return 1
    print(f"{args.mc} {args.loader} {result['namespace']}: "
          f"{sum(k.endswith('.desc') for k in result)} public members -> {output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
