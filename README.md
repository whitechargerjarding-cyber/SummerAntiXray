# SummerAntiXray

给 Paper 系服务端用的反矿透插件。矿石被挡住时，客户端收到的是周围常见的石材。挖开墙能看见矿，绕到墙后又会隐藏。没有假矿，也不需要玩家装 Mod。

[下载 SummerAntiXray.jar（3.2.0-rc3）](https://github.com/whitechargerjarding-cyber/SummerAntiXray/releases/download/v3.2.0-rc3/SummerAntiXray.jar) · [稳定版 3.1.0](https://github.com/whitechargerjarding-cyber/SummerAntiXray/releases/tag/v3.1.0) · [默认配置](v/resources/config.yml)

## 安装

从 3.2.0-rc3 开始，下表里的版本共用一个 JAR。插件按服务端协议自动选择适配，使用 ViaVersion 也不用另选客户端版本。

| 服务端 Minecraft 版本 | Java |
| --- | --- |
| 1.20.6、1.21、1.21.1、1.21.3 至 1.21.11 | 21 |
| 26.1.1、26.1.2、26.2、26.3 | 25 |

1. 停服备份，把 `SummerAntiXray.jar` 放进 `plugins`。升级时移走旧版，只留一个。无需 PacketEvents 或 ProtocolLib。
2. 关闭目标世界的 Paper Anti-Xray，移走其他反矿透插件，正常启动。
3. 有玩家进服后，执行 `/sax status` 看实际接入人数、世界和矿种。修改配置后重启。

默认保护所有世界的 19 种矿石，包括玩家放置的矿石和亮起的红石矿。普通安装可以用于已有地图，不改存档和矿物生成。

新图如果还想改变钻石和远古残骸的分布，请看[私有生成](GENERATION.md)。这项功能只适用于 26.3 的指定核心，需要额外的启动参数。已有联合世界请保留原来的整套组件和凭据。

## 可选保护

可选隐藏粗铁块、粗铜块。将配置里的目标改为 `targets: [all, raw_iron_block, raw_copper_block]` 并重启。可以只选其中一种，玩家放置的同类方块也会受影响。默认范围不变。

## 排查

| 命令 | 权限 | 用途 |
| --- | --- | --- |
| `/sax status` | `summerantixray.admin` | 核对接入状态和冲突 |
| `/sax why <玩家> <x> <y> <z>` | `summerantixray.admin` | 检查该玩家在指定位置的通视情况 |
| `/sax inspect`（3.2） | `summerantixray.admin` | 对准六格内的方块，复现后在 30 秒内再查一次，对照输入和出站状态 |
| `/saxstats` | `summerantixray.stats` | 查看区块、射线和更新计数 |

默认只有 OP 可以使用。遇到裸露矿物没显示，先记下观察位置和矿物坐标，在玩家还站在原地时运行 `/sax why`。

## 使用限制

插件直接处理区块数据包，换核心或升级 Minecraft 前建议先在测试服确认矿石显示正常。

判断从玩家眼位向所有方向进行，身后通视的矿物也可能显示。快速移动时会有短暂过渡。客户端记下的历史坐标无法撤回，连锁挖矿插件的预览也会正常显示。网络版无法阻止已知种子推算矿位。

## 构建

需要 Python 3.10+、Git 和 JDK 25。将初始化过的服务端按版本放在 `servers` 下，例如 `servers/1.20.6/versions` 和 `servers/1.20.6/libraries`。旧版用 [build.py](build.py) 中列出的 Paper，26.3 用 Purpur 2655。

```sh
python -X utf8 build.py ./servers
python -X utf8 tests/check_layout.py ./servers/26.3 out/SummerAntiXray.jar
python -X utf8 tests/check_geometry.py
```

产物为 `out/SummerAntiXray.jar`，已有文件不会被覆盖。生成组件使用核心依赖中的 ASM 和 ASM Tree 9.9.1，见 [NOTICE](NOTICE.txt)。
