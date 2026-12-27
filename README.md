# PixelTail MC Bridge

Minecraft Java 版的服务端桥接。通过协议 2 把白名单管理、在线玩家、游戏时长和运行状态接入外部管理端。支持只在游戏里向本人发送白名单认领提示。玩家无需为桥接安装客户端模组。

## 版本与产物

当前版本为 **0.6.0**。[构建清单](targets.yaml)列出了 17 个游戏版本、32 个服务端模组组合。清单表示构建目标。请根据 JAR 名选择完全匹配的游戏版本和加载器。每个服务端只安装一个对应的 JAR。

[逐版本游戏验收](SUPPORT.md)列出服务器构建号、实测的 Fabric API 和已知限制。[机器可读状态](compatibility.json)提供每个组合的验证状态、文件名和 SHA-256。构建目标与实际验证结果分别维护。请始终核对表中的版本和提交，旧版结果不自动适用于新版。

| 平台 | 文件 | 位置 |
| --- | --- | --- |
| Fabric | `pixeltail-whitelist-fabric-<游戏版本>-0.6.0.jar`，需要该版本的 Fabric API | `mods/` |
| Forge | `pixeltail-whitelist-forge-<游戏版本>-0.6.0.jar` | `mods/` |
| NeoForge | `pixeltail-whitelist-neoforge-<游戏版本>-0.6.0.jar` | `mods/` |
| Bukkit 系插件服 | `pixeltail-whitelist-bukkit-0.6.0.jar` | `plugins/` |
| PaperSpigot 1.7.10 | 使用文件名含 `bukkit-1.7.10` 的专用包 | `plugins/` |

插件服按实际可用的服务器 API、调度模型和版本选择能力。功能可用性以认证握手和实际游戏验证为准。Folia 的区域线程与普通服务器主线程不同。管理端必须尊重未声明或被拒绝的操作。

- [插件服说明](multi/loaders/bukkit/README.md)列出了重载、手工替换、存档位置及 Folia 的线程限制。
- **NeoForge 26.4.1 暂列为实验支持。** 在 26.4.1.5-beta 和 26.4.1.7-beta 上，原版测试客户端均可能在配置阶段断线。单独启动相同加载器、移除本桥接的本机对照也复现了 `neoforge:vanilla_filter` 重复注册。请先在独立服务器验证自己的客户端和加载器组合。

## 0.6.0 游戏内绑定

- `/qqbind` 仅供已登录玩家本人使用。它向已认证的管理端请求本服旧名单认领码，不能替他人取码，也不赋予管理员权限。
- `/qqbind status` 查看当前进度，`/qqbind help` 显示用法。无需打开远程命令功能。若与其他模组或插件的命令冲突，先核对命令归属。
- 旧手工名单玩家在管理端开启认领后收到引导，执行指令才会私下收到一次性码。保持在线，按管理端说明到指定群提交。名单为空或没有本人条目时，走普通申请流程。
- 管理端可另行逐服启用未绑定超时处理。默认关闭。管理端负责累计有效在线时间、核对资格、处理审批和暂停。桥接在当前会话确认已发送计时提示，复核原生条目、OP 身份、原登录会话和时间下限后，才接受一次性移除请求。失联时桥接不会自行踢人或删白。
- 此功能需要配套管理端支持 `whitelist.bind_command` 和 `whitelist.bind_timeout`。启用前确认游戏身份可信、正常接收系统私信以及管理端的认领群可用。发生换人、换服或名单变更时重新核对。

## 配置

先在测试环境中设置配置文件。模组读取 `config/pixeltail-whitelist.properties`，Bukkit 系读取 `plugins/PixelTailWhitelist/bridge.properties`。下方模板默认禁用，不包含可用密钥。

```properties
enabled=false
bind_address=127.0.0.1
port=42170
server_identity=example
token=
commands_enabled=false
```

在服务器本机生成独立的高强度令牌，填入 32 至 128 个字母、数字、下划线或短横线。配置好调用端后再启用。检查监听范围、心跳和名单归属。升级前备份游戏名单、配置、世界和托管记录。详见[运行安全说明](SECURITY.md)。

- 外部管理端主动连接每台服的 `/v2/ws`。各服独立核对本机状态。不依赖 RCON 网络端口。
- 普通加白不会接管已有手工条目。管理员逐次预览并确认后才可开启游戏白名单。启用同步不会自行开启游戏限制。
- 只有完整的名单和托管证据仍一致时，原生重载才保留原有管理权。重新添加的手工条目不继承旧凭据。不要在服务器运行期间直接编辑托管记录。
- 邀请旧玩家须单独配置管理端及认领群。本人在游戏里输入 `/qqbind` 取码，保持在线并到指定群提交。验证通过只转交原条目的管理权。桥接不保存 QQ 凭据。
- 服务器主动报告的异常、意外断线与主线程停滞有各自的信号。是否向群发送提醒由外部管理端决定。
- 本仓库提供独立服务端代码和构建测试。外部机器人、身份服务、游戏本体、玩家数据和部署配置均不随包提供。

## 从源码构建

日常取包可以使用 [Build and test](https://github.com/PixelTail/MC-Bridge/actions/workflows/build.yml)。选择已成功的运行记录，在页面底部按游戏版本和加载器下载对应制品。Bukkit 系的两个包在 `bukkit` 制品里。解压后只安装匹配的 JAR。制品保留一天，过期后有运行权限的维护者可选择 `Run workflow` 再次构建。

手动运行时，`scope` 可选全部组合、1.17.1 及以上、旧版或三个代表性组合。填写 `minecraft` 会在所选范围内进一步筛选一个准确的游戏版本。公共协议测试和插件服构建仍会执行。工作流只构建和验证，不自动发布版本。

准备 Python 3.11+ 以及编译用的 JDK 21 或 25。26.x 用 JDK 25。旧版目标仍会按清单指定的 Java 版本编译。首次构建需要访问依赖发布方，后续可复用校验过的构建缓存。

```sh
python multi/build.py --matrix
python multi/prepare_fabric.py --mc 1.21.1
python multi/build.py --loader fabric --mc 1.21.1 --regenerate
python multi/prepare_forge.py --mc 1.20.1 1.21.1
python multi/build.py --loader forge --mc 1.20.1 --regenerate
python multi/build.py --loader neoforge --mc 1.21.1 --regenerate
python multi/loaders/bukkit/build.py --test
python multi/loaders/bukkit/build.py --legacy-1-7-10
```

模组输出到 `build/`，插件输出到 `multi/loaders/bukkit/build/`。构建过程从目标服的公开 API 生成[成员对照表](multi/mappings/README.md)。仅将桥接类、所需的接口信息和加载器描述文件写入产物。

## 验证

主分支代码变更时构建全部目标。拉取请求先检查共用协议、插件和三个代表性模组。工作流不会启动正式服务器或接受游戏许可。

```sh
python -m unittest discover -s multi/mappings
python tests/common/protocol_test.py --gson /path/to/gson-2.10.1.jar
python tests/common/binding_protocol_test.py --gson /path/to/gson-2.10.1.jar
```

协议测试在回环地址启动独立 Java 测试进程，核验连接隔离、一次性授权、认领和重启。每个模组组合还要在独立服务端检查加载、游戏登录、原名单保留、定向私信、撤权、断开和重连。编译成功不能证明实服兼容。
