# CreateCMPOR

**中文** | [English](README_EN.md)

> Create（机械动力）× CompactMachines 平行房间评估系统
> Minecraft 1.21.1 · NeoForge 21.1.x · Create 6.0.10-281 · CompactMachines 7.0.81
> 当前版本：**0.5.20**

## 近期更新（0.5.20）

- 工厂默认使用玻璃框与安山底座；手持黄铜机壳右键只替换底座材质。
- 边框玻璃切换为全透明形态，初始没有底座或应力接口；用扳手点击底面或四侧底部 3 像素范围（含边界），一起开关安山底座和底部接口。
- 新套安山机壳时六面全闭，扳手逐面独立开关，上口与下口互不联动；开口采用十字齿轮箱式浅凹口。
- 工厂与 IO 拓展的凹口增加内壁，消除贯通观感。
- 已保存的端口状态继续保留；旧透明工厂若底口已开启，会显示可选底座，可用扳手关闭。

用户实机验收通过。离线构建和 **34 项 GameTest 全部通过**，另完成 44 个模型、512 种工厂状态与隔离客户端形态检查。透明态仍使用完整方块选择轮廓；紧凑选择盒与微缩结构动态碰撞留待后续研究。

## 0.5.18–0.5.19 仪表与 IO 外观

- 应力输出增加独立应力占用 / RPM 仪表，护目镜按 Create 原生格式显示精确读数。
- 重做输入、并行输入、输出和 IO 拓展的外观；并行输入使用黄铜材质，各类接口保持可辨识。

## 0.5.16–0.5.17 应力输入与交互修复

- 修复应力输入方块邻接传动轴时朝向反转的问题；普通放置与潜行操作沿用 Create 创造马达的规则。
- 佩戴工程师护目镜、距离不超过 16 格时，应力输入持续显示旋转方向粒子。未激活时预览设定方向且不供能，运行时显示实际转向；摘镜后已有粒子自然消退。
- 修正应力输入与应力输出的碰撞和选中范围，使其匹配现有外形，改善从侧面、顶面斜向操作输入转速控件的命中。
- 水平应力输入的顶部高度与创造马达一致，为 `13/16` 格；UI 布局、模型与贴图保持不变。

自动检查及隔离服务端 **21 项 GameTest 全部通过**，覆盖六朝向、激活/待机状态及 40 条输入控件斜向射线。客户端粒子观感与实际鼠标拖动仍待实机验证。

## 0.5.15 清理恢复

- 每个清理目标累计最多三次可重试失败，前两次等待 20/40 tick，达到上限后持久阻塞并保留房间责任；不会超时强删活动区块。
- 等待区块 idle 或未完成 IO 不消耗失败预算；一个 lane 失败不会阻断其他正常 lane。
- 修好原因后，权限等级 2 的管理员可执行 `/ccmpor evaluation resume <会话UUID>`；恢复整批提交，持久化失败时保留原预算。
- 两个独立隔离 GameTest 进程各通过 15 项 required tests，验证重启保留 BLOCKED 与真实命令恢复。完整 CM 克隆、真实玩家票据和跨 tick 物流仍需后续验收。
- 本版同时包含 0.5.13 房间边界修复与 0.5.14 致命异常传播修复。

## 0.5.12 修复

- 评估副本的外部传送观察者现在绑定到唯一活动 session/lane；无法安全绑定时送回安全位置。
- 串行分支切换、固化、回滚和异常清理会按 session footprint 退出观察者；清理期间也会拦截新进入者和确实可能保载目标区块的无主玩家。
- 固定维度内其他有效 session 的邻近观察者会保留；只有占入本次正在清理、且不由其他 session 所有的 manifest 目标 chunk 时才为释放票据退出。
- 自动规则验证覆盖 session/lane 唯一解析、歧义 fail-closed、legacy/跨 session 归属、票据距离和 spectator gamerule。真实玩家票据仍需隔离专服回归。

## 简介

CreateCMPOR 是一个附属模组，把 [Create（机械动力）](https://github.com/Creators-of-Create/Create) 的**应力系统**与 [CompactMachines](https://www.curseforge.com/minecraft/mc-mods/compact-machines) 的**压缩房间**整合成一套「**平行房间评估 → 工厂复刻**」系统：对压缩房间内的整条机器产线做一次自动化评估，把它的输入/输出模式固化成一个可独立运转的**工厂方块**，在压缩空间之外复刻同样的产能。

本模组**基于 [CompactMachinesPOR](https://www.curseforge.com/minecraft/mc-mods/compactmachinespor) 重构而来**（平行房间评估 + 工厂方块），以 Create 附属模组的形式在 Minecraft 1.21.1 上重新实现。

作者：**yansunsky**（LGPL-3.0）

每个方块都附带 **Ponder 思索**（悬停按思索键触发，中英双语）；工厂方块额外演示外观切换与完整生命周期。0.5.20 的外观操作见下方说明。

## 玩法流程

1. 在压缩房间里搭好产线，放置**应力输入/输出方块**（供评估期测量应力）和**输入/输出方块**（作为物品/流体进出口）。
2. 手持**平行评估启动棒**右键房间的 CompactMachines 机器 → 房间冻结，内容克隆到 `eval_world` 副本。
3. 评估期自动激活 IO 方块，按真实流量记录：
   - 预热（不计入结果）→ 基线扫描（S1）→ 采样 → 终态扫描（S2），配合 **S0 三扫描审计**防刷。
4. 判定产出模式：**RATE**（稳定速率连续流）或 **REPLAY**（脉冲录制回放）。
5. 评估方块固化为**工厂方块**：按录得模式持续吞吐，可通过漏斗等物流接入。
6. 手持启动棒右键工厂，可还原为原 CompactMachines 机器。

### 净化启动棒（0.5.2+）

房间里难免有上次调试留下的残渣。三扫描早就有一条「房间初始全空 → 只按实测流量结算」的简化路径，但只要有遗留物就永远走不到。

**净化启动棒**（红色，5 根木棍摆成倒置启动棒形状）在评估开始前清空**副本**里的容器残留物——原房间完全不动，只动那个用完即弃的副本。清完之后评估稳定落入「全空简化路径」。

- 清理范围由 `[purification]` 段控制：`purificationClearMode` = `WHITELIST`（默认，只清 Create 物流/处理缓冲）/ `ALL`（所有容器）/ `BLACKLIST`（除名单外全清）。掉落物始终清理。
- 过滤器物品不受影响——它们存在物品组件里，不在容器库存里。
- 房间里若有移动装置（Create contraption）或某个容器清不掉，会自动退回普通评估并在聊天栏说明，不会假装成功。
- `/ccmpor clean <房号> [execute]`：默认**只报告不动手**（列出会清什么），加 `execute` 才真清。作用于源房间，即冷冻克隆之前。
- 用完退还**同种**棒子（0.5.2 之前会降级退成普通启动棒）。**0.5.9 起改为耐久制**：棒子不再被消耗/退还，一次评估扣 1 点耐久（启动棒 64、净化棒 32），耗尽即消失。
- `enablePurification = false` 整体关闭。

> **已知限制**：烈焰人燃烧室的**余热不清**。房间里有烧过的燃烧室时 S0 仍非空，净化无法生效，会自动退回完整评估并在聊天栏说明。评估前把燃烧室烧空即可。

### 并行空间输入方块（多工厂评估）

在房间里放置**并行空间输入方块**（`parallel_input_block`），与普通输入方块一样用物品右键配置白名单。一次评估会**按白名单物品逐个分支评估**（每个分支只暴露该物品采样），评估完成后在机器位置**垂直向上固化 N 个工厂方块**（N = 白名单物品数）。重叠方块会被破坏掉落——但**不可破坏方块（如基岩）会在评估开始前就被预检测拦截**（生存模式无法移动它们）。组内每个工厂的护目镜 tooltip 都显示**房间号**与**同类工厂数量**，右键任一个成员会**整组还原**（其余成员消失不掉落）。

### 单一固化工厂 + 互斥模式表（0.5.0+）

一次评估现在只固化**一个**工厂方块，它内部带一张**互斥模式表**：同一时刻至多有一个模式在产出，按输入/燃料/输出的实际情况自动切换。这样既保住了多种产物的复刻，又堵住了「廉价垃圾 + 并行方块复制产线」这类刷取漏洞。

护目镜会显示当前生效的是哪个模式；模式切换有 1 包/秒的限流同步，机器交替投料也不会刷包。

## 工厂微缩预览（0.4.0+）

固化后的**工厂方块会把整条产线以微缩形态画在自己肚子里**，而且是活的：

外观切换不消耗材料：

| 外观 / 切换方式 | 显示与接口 |
|---|---|
| **默认展示形态** | 3px 安山底座、玻璃框与玻璃面；只开放底部应力接口。 |
| 手持 **Create 黄铜机壳**右键 | 保留默认玻璃框，只将底座换为黄铜；只开放底口。 |
| 手持 **Create 安山机壳**右键 | 六面机壳，新套壳时全口关闭；扳手点击哪个面就切换哪个面，上下独立，开口为普通浅凹口。 |
| 手持 **Create 边框玻璃**右键 | 隐藏框架与底座，初始无应力接口；内部微缩继续显示。 |

透明态下，用扳手点击底面或任一水平侧面的底部 **3px（含边界）**，可一起开关安山底座与底部接口，玻璃框始终隐藏。透明态没有实体碰撞，但保留完整方块选择轮廓；启用底座也不会改变这一点。

**潜行 + 扳手**将机壳、黄铜或透明形态直接恢复为默认展示形态；默认形态再潜行扳手才会**拆下工厂**，掉落物携带完整方块实体数据，可异地重建。旧存档的已保存端口不自动清除；旧透明工厂若底口开启，会显示可选底座，可用上述扳手操作关闭。

- **微缩内容**：产线方块按真实方块状态渲染；会转的机械部件（轴、齿轮、装箱齿轮、粉碎轮、磨石、
  变速箱、离合、创造马达、水车、飞轮、转盘、动力轴、装箱风扇、机械泵、机械钻……）**在微缩里真的转**；
  机械轴承、风车轴承这类**旋转型装置**会带着它托起的整块结构一起转；房间里的**生物、掉落物、展示框**
  也会一起出现在微缩里。
- **物品预览**：工厂物品拿在手上、放在物品栏 / GUI / JEI 里，同样显示自带微缩。
- **流量**：快照默认**按需同步**——客户端真要渲染时才向服务端索取一次，之后按版本号命中本地缓存，
  不再随每次方块实体更新下发（`FULL` 模式仍可在配置里切回）。
- **体积护栏**：单件工厂物品的方块实体 NBT 超过 `previewItemMaxKb` 时，掉落瞬间逐级瘦身
  （先丢微缩里的生物/装置段，再丢整份预览），避免撞上客户端读包内 NBT 的 2 MB 硬配额而让对方断线。
- 诊断：服务端 `/ccmpor preview info | entities | bumprev`，客户端 `/ccmporc preview sync`。

## 方块

| 方块 | 说明 |
|------|------|
| **平行评估启动棒**（`launcher_stick`） | 右键房间机器开始评估；右键工厂可还原为原机器。 |
| **净化启动棒**（`purification_stick`） | 右键房间机器开始评估，但**先把副本里的容器残留物清空**，让评估稳定落入「全空简化路径」。原房间不受影响。见上文。 |
| **工厂方块**（`factory_block`） | 评估结果落点。默认「展示形态」：方块内渲染正在运转的**微缩产线**（见上节）。手持黄铜机壳右键只换底座；安山机壳切为六面独立接口形态，边框玻璃切为透明形态（扳手可开关底座与底口）。按 RATE/REPLAY 模式复刻产线，自带输入/输出缓存，内部带互斥模式表。 |
| **IO 拓展方块**（`io_extension`） | 像普通传动轴一样接入 Create 应力网络。**轴向两端**为应力接口面（贴工厂开口面/接传动杆/轴向相连其他拓展方块）；**非轴向四面**把链上触达的工厂的物品/流体/能量缓存（输入+输出）拓展到此处（直接指向工厂自身缓存，不复制物品）。若轴向两端同时连到两个工厂缓存，自动破坏自身防止物品复制漏洞。 |
| **并行空间输入方块**（`parallel_input_block`） | 与输入方块类似，但白名单里每个物品成为一个评估分支，每个分支固化一个工厂（垂直堆叠）。 |
| **应力输入方块**（`stress_input`） | 房间内，评估期激活作为应力源，驱动内部机器以测得真实应力消耗。右键拖拽注记框可调转速/转向（-256~+256 RPM，默认 16）。 |
| **应力输出方块**（`stress_output`） | 房间内，评估期激活作为被动观察者，记录网络可提供的剩余应力；独立仪表显示应力占用和 RPM，护目镜显示精确读数。 |
| **输入方块**（`input_block`） | 房间进出口：用物品/流体容器右键设置白名单，评估期激活后按白名单供料。 |
| **输出方块**（`output_block`） | 房间进出口：用物品/流体容器右键设置白名单，评估期激活后收集白名单产物送出。 |
| **评估方块**（`evaluator_block`） | 评估过程中的中间状态（冻结/评估/固化），结束后固化为工厂。 |

## 配置（`config/createcmpor-common.toml`）

| 配置项 | 默认 | 说明 |
|--------|------|------|
| `enableStressOutput` | `true` | 是否允许应力 IO 方块向外提供应力 |
| `devManualActivation` | `false` | 开发期是否允许空手右键手动切换应力 IO 方块（生产默认关闭） |
| `stressLossFactor` | `0.1` | 应力输出损耗系数（0~1） |
| `enableInventoryAudit` | `true` | 是否启用评估前后库存守恒审计 |
| `suspiciousMods` | `[]` | 不可审计存储方块的模组 ID（**默认空**，需要时自行加入） |
| `suspiciousBlocks` | `[]` | 明确禁止进入评估的方块 ID |
| `suspiciousItems` | `[]` | 明确禁止进入评估的物品 ID |
| `maxConcurrentEvaluations` | `4` | 同时克隆副本的评估会话上限 |
| `evaluateSeconds` | `60` | 评估时长（秒） |
| `recordStart` | `60` | 评估开始时的预热秒数（不计入结果） |
| `evaluationMode` | `["AUTO"]` | 评估模式：AUTO / FORCE_RATE / FORCE_REPLAY |
| `lossRate` | `0.95` | 产出损耗护栏（0-1，默认扣 5%） |
| `intermediateRatio` | `0.25` | 中间产物过滤比例（**0.5.1 起 RATE 与 REPLAY 统一口径**） |
| `ioErrorRatio` | `0.001` | 动态噪声阈值比例 |
| `catalystItems` | `[]` | 催化剂保留清单（量小也保留为输入） |
| `dedupBlocks` | Storage Drawers 压缩抽屉等 | 库存扫描去重方块 ID |
| `energyStabilityRelaxation` | `2.0` | 能量条目稳定性容差放宽倍数 |
| `stressStabilityRelaxation` | `2.0` | 应力条目稳定性容差放宽倍数 |
| `continueOnSourceReloaded` | `false` | 源房间区块被卸载/重载后是否继续评估 |
| `enableEvaluationObservation` | `true` | 是否启用评估维度的观察者监管（越界自动退出） |
| `observationPermissionLevel` | `0` | 可自由进入评估副本观察的权限等级 |
| `enableFactoryRevert` | `true` | 是否允许启动棒把工厂还原为原机器 |

> **0.4.28 变更**：`unloadStuckPendingTicks` 已被**移除**。它当年的「等 N tick 后放行」计时豁免正是冻结期失败的主要来源——放宽了等待卸载的计时，却没放宽严格复检，放行后必然被否决。现在冻结门控统一按「逐区块内容是否真的卸载干净」判定，不再有 tick 豁免。

### 净化启动棒（0.5.2+）

| 配置项 | 默认 | 说明 |
|--------|------|------|
| `enablePurification` | `true` | 是否启用净化功能（关掉后净化棒等同普通启动棒） |
| `purificationClearMode` | `WHITELIST` | 清理范围：`WHITELIST` / `ALL` / `BLACKLIST` |
| `purificationWhitelist` | Create 物流/处理缓冲 | WHITELIST 模式下会被清理的方块 ID |
| `purificationBlacklist` | `[]` | BLACKLIST 模式下豁免不清的方块 ID |
| `purificationFallbackOnContraption` | `true` | 房间里检测到移动装置时是否退回普通评估 |

### 微缩预览（0.4.0+，单位 KB 的都是 NBT 体积）

| 配置项 | 默认 | 说明 |
|--------|------|------|
| `enableFactoryPreview` | `true` | 是否采集并在方块内渲染微缩预览 |
| `enableFactoryItemPreview` | `true` | 手持/物品栏/GUI 是否显示微缩 |
| `previewMaxVolume` | `8192` | 允许采集的房间体积上限（方块数） |
| `factoryPreviewAnimationSeconds` | `4` | 旋转部件一圈的动画周期（秒，0=静止） |
| `previewMaxEntities` / `previewMaxContraptions` | `48` / `8` | 快照里普通实体 / 装置实体的条数上限 |
| `previewEntityMaxKb` / `previewContraptionMaxKb` | `8` / `192` | 单条实体 / 装置 NBT 预算（逐键裁剪，不整只丢弃） |
| `previewEntityTableMaxKb` | `1024` | 整张实体表总体积上限 |
| `previewItemMaxKb` | `1024` | 物品侧体积护栏（超限掉落时逐级瘦身） |
| `previewSyncMode` | `ON_DEMAND` | 快照下发方式：`FULL` 随方块实体包发 / `ON_DEMAND` 客户端索取 |
| `previewRequestMode` | `ON_DEMAND` | 客户端是否主动索取（服务端不支持时一次都不发） |
| `previewSyncMaxKb` | `1024` | 单个同步响应包体积上限 |
| `previewCacheMaxKb` | `16384` | 客户端快照缓存软上限（按 LRU 淘汰） |

## 开发指令（OP 权限 2）

所有指令都挂在根命令 `/ccmpor` 下（仅 OP 可用）：

| 指令 | 说明 |
|------|------|
| `/ccmpor room code` | 显示当前房间号（可点击复制） |
| `/ccmpor room enter original <room>` | 传送进入原房间 |
| `/ccmpor room enter eval <room>` | 传送进入 eval_world 副本同坐标位置 |
| `/ccmpor room diff <room>` | 对比原房间与副本的持久化区块差异 |
| `/ccmpor evaluation list` | 列出进行中的评估会话 |
| `/ccmpor evaluation max` | 查看当前并发评估上限 |
| `/ccmpor evaluation max <value>` | 设置并发评估上限（1-16，本次运行生效） |
| `/ccmpor clean <room> [execute]` | 净化：默认**只报告**副本/源房间里会被清掉什么，加 `execute` 才真清 |
| `/ccmpor factory legacy list` | 列出旧版（`compactmachinespor:factory_block`）遗留工厂 |
| `/ccmpor factory legacy remove <pos>` | 移除指定的遗留工厂 |
| `/ccmpor factory legacy revert <pos>` | 把遗留工厂还原为原机器 |
| `/ccmpor preview info` | 查看附近工厂的预览状态（体积、版本号、实体数） |
| `/ccmpor preview entities` | 列出快照里每只实体的体积与前几大 NBT 键（排查裁剪用） |
| `/ccmpor preview bumprev` | 把最近工厂的快照版本顶一格并强制走一遍按需同步链路（调试） |
| `/ccmporc preview sync` | **客户端**：查看本地快照缓存条数/占用/命中与请求状态 |

## 构建与运行

需要 **Java 21**。

```bash
# 构建
./gradlew build

# 运行客户端
./gradlew runClient

# 运行服务端
./gradlew runServer
```

依赖通过 Maven 在线拉取：
- Create / Ponder / Flywheel：`https://maven.createmod.net`
- Registrate：`https://maven.ithundxr.dev/snapshots`
- CompactMachines：CurseForge（`https://cursemaven.com`）

## 参考来源与许可

本模组**基于 [CompactMachinesPOR](https://www.curseforge.com/minecraft/mc-mods/compactmachinespor) 重构而来**，并参考了以下项目（仅学习其设计思路并在自身结构下重新实现，未直接复制代码）：

- **CompactMachinesPOR** — 前身模组；平行房间评估与工厂方块机制均由此重构。
- **Create（机械动力）** — 应力系统、传动杆渲染、安山传动箱与创造马达的实现；模型/纹理通过 `create:` 命名空间引用而非复制。
- **CompactMachines** — 压缩房间、机器方块与房间模板机制。

许可证：
- **代码**：LGPL-3.0
- **资源文件**：本模组的模型仅通过引用复用 Create 命名空间资源，未包含他人纹理 PNG。新增的本模组原创资源默认 ARR（All Rights Reserved）。
