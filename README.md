# SummerAntiXray

给 Paper 系服务端用的反矿透插件。矿石被挡住时，客户端收到的是周围常见的石材。挖开墙能看见矿，绕到墙后又会隐藏。没有假矿，也不需要玩家装 Mod。

[试用 3.2.0-rc2](https://github.com/whitechargerjarding-cyber/SummerAntiXray/releases/tag/v3.2.0-rc2) · [稳定版 3.1.0](https://github.com/whitechargerjarding-cyber/SummerAntiXray/releases/tag/v3.1.0) · [默认配置](v/resources/config.yml) · [新世界生成保护](GENERATION.md)

## 安装

下表是 **3.1.0 稳定版**。按**服务端**的 Minecraft 版本选包。使用 ViaVersion 时也一样。

| 服务端 | Java | 下载 |
| --- | --- | --- |
| 26.3 | 25 | [SummerAntiXray.jar](https://github.com/whitechargerjarding-cyber/SummerAntiXray/releases/download/v3.1.0/SummerAntiXray.jar) |
| 26.2、26.1.2、26.1.1 | 25 | [多版本压缩包](https://github.com/whitechargerjarding-cyber/SummerAntiXray/releases/download/v3.1.0/SummerAntiXray-3.1.0-legacy.zip) |
| 1.21.3 至 1.21.11、1.21.1、1.21、1.20.6 | 21 | 同上 |

1. 停服备份，把对应版本的 `SummerAntiXray.jar` 放进 `plugins`。压缩包里只取一个版本。无需 PacketEvents 或 ProtocolLib。
2. 关闭目标世界的 Paper Anti-Xray，移走其他反矿透插件，正常启动。
3. 有玩家进服后，执行 `/sax status` 看实际接入人数、世界和矿种。修改配置后重启。

默认保护所有世界的 19 种矿石，包括玩家放置的矿石和亮起的红石矿。普通安装可以用于已有地图，不改存档和矿物生成。

## 3.2.0-rc2 预发布

[下载 26.3 候选版](https://github.com/whitechargerjarding-cyber/SummerAntiXray/releases/download/v3.2.0-rc2/SummerAntiXray.jar)。网络模式沿用上面的安装步骤。升级前停服备份原 JAR 和插件配置，回退时一并还原。已经使用私有生成的世界请继续使用原组件。

可选隐藏粗铁块、粗铜块。将配置里的目标改为 `targets: [all, raw_iron_block, raw_copper_block]` 并重启。可以只选其中一种，玩家放置的同类方块也会受影响。默认范围不变。

## 排查

| 命令 | 权限 | 用途 |
| --- | --- | --- |
| `/sax status` | `summerantixray.admin` | 核对接入状态和冲突 |
| `/sax why <玩家> <x> <y> <z>` | `summerantixray.admin` | 检查该玩家在指定位置的通视情况 |
| `/sax inspect`（3.2） | `summerantixray.admin` | 对准六格内的方块，复现后在 30 秒内再查一次，对照输入和出站状态 |
| `/saxstats` | `summerantixray.stats` | 查看区块、射线和更新计数 |

默认只有 OP 可以使用。遇到裸露矿物没显示，先记下观察位置和矿物坐标，在玩家还站在原地时运行 `/sax why`。

## 适用范围

3.2.0-rc2 发布包在 Purpur 2655 上检查了重连、跨区块开关墙、普通方块和准星诊断。Canvas 1014 本轮因内存不足未完成复测。旧版本适配通过分组编译，未逐版实机验收。使用内部区块接口，升级核心前请先在副本试跑。

判断从玩家眼位向所有方向进行，身后通视的矿物也可能显示。快速移动时会有短暂过渡。客户端记下的历史坐标无法撤回，连锁挖矿插件的预览也会正常显示。网络版无法阻止已知种子推算矿位。

## 构建

准备 Python 3.10+、Git 和 JDK 25。用目标核心在独立目录启动一次并正常关服，保留生成的 `versions` 和 `libraries`。下面以 Purpur 26.3 为例。

```sh
python -X utf8 build.py ./server 26.3
python -X utf8 tests/check_layout.py ./server out/26.3/SummerAntiXray.jar
python -X utf8 tests/check_geometry.py
```

产物在 `out/<版本>/`，已有目录不会被覆盖。26.3 构建还用到核心依赖中的 ASM 和 ASM Tree 9.9.1，见 [NOTICE](NOTICE.txt)。旧版使用相应的 Paper 服务端目录和版本号，只构建网络插件。
