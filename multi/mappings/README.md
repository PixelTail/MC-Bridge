# 生成公开成员对照表

在 MC Bridge 仓库根目录执行。使用 Python 3.10 或更新版本，无第三方 Python 依赖。生成器只读取已准备的 JAR 与映射，不下载文件、不执行游戏类、不启动服务器。每个加载器和游戏版本都要单独生成。打包时只带本插件用到的 `bridge.properties` 内容，原版 JAR、完整映射、依赖和安装器都留在构建缓存。

## 全新 Linux 运行环境

Forge 和 NeoForge 共用 [prepare_forge.py](../prepare_forge.py)。`--cache` 指向公共缓存根目录。只生成对照表时，`--inputs-only` 会按固定版本准备并验证输入，不启动 JVM，也不依赖 Fabric 或已有的 Gradle 缓存。编译完整插件时仍需完成对应加载器的准备步骤。

```sh
CACHE="${RUNNER_TEMP:-/tmp}/mc-bridge"
python3 multi/prepare_forge.py --cache "$CACHE" --inputs-only --mc 1.12.2 1.20.1 1.21.1 26.1.2
python3 multi/mappings/generate.py --cache "$CACHE" --loader forge --mc 1.12.2
python3 multi/mappings/generate.py --cache "$CACHE" --loader forge --mc 1.20.1
python3 multi/mappings/generate.py --cache "$CACHE" --loader neoforge --mc 1.21.1
python3 multi/mappings/generate.py --cache "$CACHE" --loader neoforge --mc 26.1.2
```

Fabric 使用 [prepare_fabric.py](../prepare_fabric.py) 和构建用 Java。它的 `--cache` 与生成器相同。`--runtime-jar` 可额外检查运行时命名空间中的公开类、字段和方法签名。如果运行时由多个 JAR 组成，按优先级重复指定，补丁在前。

```sh
python3 multi/prepare_fabric.py --cache "$CACHE" 1.21.1
python3 multi/mappings/generate.py --cache "$CACHE" --loader fabric --mc 1.21.1 \
  --runtime-jar "$CACHE/fabric/1.21.1/server-intermediary.jar"
python3 -B -m unittest discover -s multi/mappings -p 'test_*.py'
```

默认输出为 `$CACHE/mappings/<loader>/<mc>/bridge.properties`。需要覆盖输出路径时用 `--output`。在完整构建中，[build.py](../build.py) 将该文件与目标元数据一并放入 JAR 的 `/pixeltail-bridge.properties`。每轮发布应从已校验输入重新生成，避免复用过期的表。

## 输入和校验

所有版本均可用 `--game-jar` 指定官方原版服务端 JAR。对于含 `META-INF/versions.list` 的发行包，工具会在内存中选取精确版本并核对内层 JAR 的 SHA-256。其他参数用于显式指定路径，通常由准备脚本放到缓存中的对应目录。

| 目标 | 附加输入 | 运行时成员名 |
| --- | --- | --- |
| Forge 1.12.2、1.13.2 | `--tsrg` 和 `--mcp`，分别为 MCPConfig 的 `joined.tsrg` 和 MCP snapshot CSV ZIP | SRG |
| Forge 1.14.4 至 1.20.1 的已列目标 | `--mojmap` 和 `--tsrg` | SRG |
| Fabric 1.14.4 至 1.21.11 的已列目标 | `--mojmap` 和 `--tiny`，后者为 Tiny 2 的 official → intermediary | intermediary |
| Forge 1.20.6 和 NeoForge 1.21.x | `--mojmap`，官方服务端的 `server_mappings` | Mojang |
| Fabric 和 NeoForge 26.x | 无需混淆名对照表 | Mojang |

[spec.py](spec.py) 声明所需的公开接口和准确参数类型。工具按 [JVM 类文件格式](https://docs.oracle.com/javase/specs/jvms/se21/html/jvms-4.html) 读取类的继承关系和公开声明，跳过方法体。查找会区分同名、同参数个数但参数类型不同的重载，并保留 JVM 描述符。没有公开实现的可选功能不会生成键。缺少核心接口、重载不唯一或运行时校验不符会终止本次构建。

`class.<类型>` 为可加载的完整二进制类名，`<类型>.<操作>` 为成员名，后缀 `.desc` 为运行时 JVM 描述符。只有字段另写 `.kind=field`。例如 `PlayerList.getPlayer` 精确选取 UUID 参数，`StoredUserList.remove` 精确选取擦除后的 Object 参数。1.12.2 需用 `UserWhiteList.getByName` 逐项检查，不能假设存在公开的 `getEntries`。

声明检查只证明符号可解析。完整运行验收还需要对应版本的服务器启动、玩家交互和白名单回执。Forge 1.12.2 的安装目录只保留原版游戏 JAR，由加载器运行时转换名称，不能直接把它当成已转换的 SRG JAR 传给 `--runtime-jar`。

若要在不启动 Forge 1.12.2 的情况下独立交叉检查，可复用上述 Fabric 准备步骤校验过的 Tiny Remapper。以下命令仅在单独的临时目录生成 SRG 副本。TSRG 1 不含字段类型，转换时按名称定位，生成器仍按实际公开字段描述符复核。此副本不用于启动或分发。

```sh
OLD="$CACHE/forge/forge/1.12.2"
CHECK="$(mktemp -d)"
java -Xmx1g -jar "$CACHE/fabric/1.21.1/tiny-remapper-0.15.0-fat.jar" \
  "$OLD/server/minecraft_server.1.12.2.jar" "$CHECK/server-srg.jar" \
  "$OLD/mappings/joined.tsrg" source target --ignoreFieldDesc --threads=2
python3 multi/mappings/generate.py --cache "$CACHE" --loader forge --mc 1.12.2 \
  --runtime-jar "$CHECK/server-srg.jar" --output "$CHECK/bridge.properties"
```
