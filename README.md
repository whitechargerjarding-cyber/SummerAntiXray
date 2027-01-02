# SummerAntiXray

给 Paper 系服务端用的反矿透插件。矿石被挡住时，客户端收到的是周围常见的石材。挖开墙能看见矿，绕到墙后又会隐藏。没有假矿，也不需要玩家装 Mod。

[4.0.0-lab5 预览版](https://github.com/whitechargerjarding-cyber/SummerAntiXray/releases/tag/v4.0.0-lab5) · [3.2.0-rc3 多版本下载](https://github.com/whitechargerjarding-cyber/SummerAntiXray/releases/download/v3.2.0-rc3/SummerAntiXray.jar) · [稳定版 3.1.0](https://github.com/whitechargerjarding-cyber/SummerAntiXray/releases/tag/v3.1.0)

## 选哪个版本

想试[采矿回放](#采矿回放)和洞穴遮蔽，用 **4.0.0-lab5**。这个包只适用于 Minecraft 26.3、Java 25，建议先放测试服。下文介绍的是这版的功能和[默认配置](v/resources/config.yml)。

其他版本请用 [3.2.0-rc3](https://github.com/whitechargerjarding-cyber/SummerAntiXray/tree/v3.2.0-rc3)。下表是它的适配范围，按服务端版本自动选择，使用 ViaVersion 也不用另选客户端版本。

| 服务端 Minecraft 版本 | Java |
| --- | --- |
| 1.20.6、1.21、1.21.1、1.21.3 至 1.21.11 | 21 |
| 26.1.1、26.1.2、26.2、26.3 | 25 |

## 安装

1. 停服备份，把 `SummerAntiXray.jar` 放进 `plugins`。升级时移走旧版，只留一个。无需 PacketEvents 或 ProtocolLib。
2. 关闭目标世界的 Paper Anti-Xray，移走其他反矿透插件，正常启动。
3. 有玩家进服后，执行 `/sax status` 看实际接入人数、世界和矿种。修改配置后重启。

默认保护所有世界的 19 种矿石，包括玩家放置的矿石和亮起的红石矿。网络隐藏可以用于已有地图，不重写区块或改变矿物生成。

新图如果还想改变钻石和远古残骸的分布，请看[私有生成](GENERATION.md)。这项功能只适用于 26.3 的指定核心，需要额外的启动参数。已有联合世界请保留原来的整套组件和凭据。

## 采矿回放

在游戏里输入 `/sax replay Alex`，面向空旷处。聊天框里可以播放、暂停、逐步查看、旋转视角，也可以直接跳到下一次转向、采矿或矿物显示变化。只有查看者能看到粒子。

白点是挖过的方块，橙点是拐弯处，绿点是采到的矿。蓝点标出挖掘时的眼位和朝向。青色表示插件发出了真实矿物，紫色表示重新隐藏。回放记录的是挖掘事件和附近矿物的显示变化，无法判断玩家当时在看哪里。

- `/sax trail Alex` 查看文字记录。遇到队友开路、连锁预览或 TNT 爆破，先核对矿物是怎么露出来的。
- `/sax replay jump 10` 跳到第 10 帧，`/sax replay detail` 查看详情，`/sax replay stop` 退出。
- 最多回看 128 次挖掘。玩家下线后可以按名字查最近片段，缓存最多保留 64 个退出账号，重启后清空。

### 人工复核

插件不会自动封禁。回放和案件管理需要同时拥有 `summerantixray.admin` 和 `summerantixray.review`，默认只有 OP。复核权限也能限制登录和确认回收，请只授予可信管理员。

| 命令 | 用途 |
| --- | --- |
| `/sax case hold Alex` | 限制在线玩家在本服登录 24 小时，保存当时的记录和背包矿产清单 |
| `/sax case`、`/sax case show 案号` | 列出活动案件、查看明细 |
| `/sax replay 案号` | 回看临封时保存的片段，重启后仍可按活动案号查看 |
| `/sax case release 案号` | 提前解除限制，取消尚未执行的回收 |
| `/sax case confirm 案号` | 确认违规，不延长限制 |

**矿产回收默认关闭。** 仅限独立本地背包。开启 `reclaim-minerals` 并人工确认后，玩家到期首次登录时会核对背包，匹配后扣除临封时主背包、快捷栏和副手里的全部普通矿产，**包括合法所得**。不处理容器内部和自定义物品。未确认不会扣除，执行后不会自动退还。

每人只保留最近一份案卷。停服备份时请将 `plugins/SummerAntiXray/cases` 与玩家存档一起保存。关闭网络保护不会解除现有案件，回退到旧版前先处理完活动案件。

## 可选保护

可选隐藏粗铁块、粗铜块。将配置里的目标改为 `targets: [all, raw_iron_block, raw_copper_block]` 并重启。可以只选其中一种，玩家放置的同类方块也会受影响。默认范围不变。

### 洞穴遮蔽

仅在测试服把 `cave-mask` 设为 `true` 并重启，默认关闭。主世界 Y < 16，服务器会把玩家附近、整组被岩壁挡住的部分无光空气发成石材。从玩家所在区块向外两圈内新增遮蔽。走到第三圈时，只复核原来遮住的格子。开墙后恢复空气，矿物仍按各自通视情况显示。可用 `/sax status` 查看是否启用。

有光的洞室、薄墙、观察范围外的空间可能仍会显示。不会清除客户端记下的地形。实验包只含 26.3 适配，构建命令为 `python -X utf8 build.py --lab-26 ./servers/26.3`。

## 看玩家身边的矿层

游戏内管理员输入 `/sax lens` 查看自己，或用 `/sax lens Alex` 看 Alex 附近的矿层。指定高度可以用 `/sax lens Alex -32`。不填高度时，从眼位上下两格内选出保护目标最多的一层。

聊天框左图是矿位快照，右图是 Summer 给这名玩家的投影。两图均为北朝上的 13 × 7 格，中心下划线标记玩家所在列。橙色矿位在右图被隐藏，青色矿位已公开，紫色表示缺少区块数据。普通格只区分全遮挡和非全遮挡。

鼠标悬停在矿位上能看到坐标和替换材料，点击可填入单点检查命令。点下方按钮切层，开墙或关墙后点刷新。每次都按目标当前的位置取样。图中包含隐藏矿位，请只把管理权限授予可信人员。插件记录的投影无法确认客户端已经收包。

## 排查

| 命令 | 权限 | 用途 |
| --- | --- | --- |
| `/sax status` | `summerantixray.admin` | 核对接入状态和冲突 |
| `/sax doctor` | `summerantixray.admin` | 查看接入状态，检查当前矿种的隐藏、恢复和普通方块编码 |
| `/sax lens [玩家] [Y]` | `summerantixray.admin` | 游戏内对照矿位和该玩家的投影 |
| `/sax why <玩家> <x> <y> <z>` | `summerantixray.admin` | 检查该玩家在指定位置的通视情况 |
| `/sax inspect`（3.2） | `summerantixray.admin` | 对准六格内的方块，复现后在 30 秒内再查一次，对照输入和出站状态 |
| `/saxstats` | `summerantixray.stats` | 查看区块、射线和更新计数 |

默认只有 OP 可以使用。`/sax doctor` 用内存里的样本自检，不改地图，也不向玩家发包。

遇到裸露矿物显示成石头，先在玩家原地运行 `/sax why`。若准星被草丛挡住，用 `/sax inspect <玩家> <x> <y> <z>` 指定矿位。让玩家走到墙后再回来，30 秒内重复查询。可以看到最近一次切换前后的状态。这里记录的是插件发出的结果，客户端最终收到的方块还可能受下游插件影响。

## 使用限制

插件直接处理区块数据包，换核心或升级 Minecraft 前建议先在测试服确认矿石显示正常。

判断从玩家眼位向所有方向进行，身后通视的矿物也可能显示。快速移动时会有短暂过渡。客户端记下的历史坐标无法撤回，连锁挖矿插件的预览也会正常显示。网络版无法阻止已知种子推算矿位。

## 构建

构建 4.0.0-lab5 需要 Python 3.10+、Git 和 JDK 25。把启动过一次的 Purpur 2655 服务端目录放在 `servers/26.3`，保留 `versions` 和 `libraries`。

```sh
python -X utf8 build.py --lab-26 ./servers/26.3
python -X utf8 tests/check_layout.py ./servers/26.3 out/SummerAntiXray.jar --lab-26
python -X utf8 tests/check_geometry.py
python -X utf8 tests/check_cave.py
```

产物为 `out/SummerAntiXray.jar`，已有文件不会被覆盖。生成组件使用核心依赖中的 ASM 和 ASM Tree 9.9.1，见 [NOTICE](NOTICE.txt)。
