# PC-20261215-botfish-elephant-3d — Bot 头像：大肥鱼 → 小智紫色小象（3D 绒毛版）

## 0. 摘要

```yaml
change: PC-20261215-botfish-elephant-3d
contracts: [P09, P26]
status: implemented
breaking: false
version_decision: no schema/version change; asset manifest + renderer detail (fish.md §8.3, new §8.4) revised; trajectory numbers unchanged
base: 8b81f7b9a
contract_revision: spec/ui/v1/bot/fish/fish.md + golden/{assets,trajectory}.json (working tree, uncommitted)
```

## 1. 识别与角色

- Trigger → 现况 → 期望：用户要求用小智 BOT 品牌交付包的 3D 绒毛版小象替换大肥鱼头像。现况：
  `examples/probe-app/BotFish/` 为上游 `launsion-boop/dsh-bot` bf4075b 的大肥鱼分层素材。期望：同构的 35 个
  小象分层文件替换之，iOS 与 Android 两端共用（Android 构建期复制同一目录）。
- 协调者兼 contract owner、implementer、reviewer：同一代理（三个角色的产出都在本单）。
- Owning spec：`spec/ui/v1/bot/fish/fish.md`（§8.3 皇冠、§8.4 短手、§9.2 来源）、`golden/assets.json`、
  `golden/trajectory.json`（仅源文件哈希与锚点变化）、`tools/{check_fish,generate_trajectory}.py`（来源常量）。
- 端：iOS `BotFishRenderer.swift`（皇冠档位、`paintPaw`）、静态兜底 `BotAvatar.png`；Android
  `BotFishRenderer.kt`（皇冠档位）、`BotFishFacePainter.kt`（`paintPaw`）、`BotFishRasterFramesTest.kt`。

## 2. 契约 delta

| 项目 | Before → After |
| --- | --- |
| 素材 | 大肥鱼 35 文件 → 小象 35 文件（同路径、同尺寸、8-bit RGBA；两个 atlas 逐字节相同） |
| 来源钉 | `launsion-boop/dsh-bot` bf4075b → 交付目录 + 35 文件内容指纹 `7da0ee21…ac87`（算法见 `SOURCES.md`） |
| 皇冠 box/baseline | 250/138、244/134、240/132 → 212/206、208/202、204/200 |
| 侧鳍 | Bézier 鱼鳍 → 圆角毛绒短手；锚点 x 111/401 → 150/362，其余运动参数不变 |
| 静态兜底（iOS） | 大肥鱼 416px 裁切 → 小象蓝色经典版同位置 416px 裁切 |
| 轨迹数值 | 不变（97 cases / 954 frames 逐值相同） |

## 2a. 修订 r2（同日，用户确认）：造型名与默认品牌紫

| 项目 | Before → After |
| --- | --- |
| 造型显示名（`displayName`，两端） | 经典长卷发/高双马尾/短鲍伯/粗侧辫 → 经典原版/元气蝴蝶结/耳机星芒夹/贝雷帽围巾；wire ID（long/twin-tail/bob/side-braid）不变 |
| 无障碍全称（`accessibilityHint`） | 旧发型全称 → 「经典原版・纯色小象」等 |
| 外观选择器标题 | 「发型」→「造型」（`bot-info.md`、`bot-drawer.md`） |
| 默认外观 `classic` | blue + long → purple + long；主 Bot 首次创建、`createBot` 缺省、添加 Bot 对话框、引导页缺省统一取 `classic` |
| iOS 静态兜底 | 蓝色小象 → 紫色小象 |
| 英文（Android 兼容桥） | 造型 Style、Classic、Bow、Headphones、Beret & scarf 及对应无障碍全称 |

兼容：已存储的 `fish_color` 优先，老用户的主 Bot 保持原色；只影响新安装、新建 Bot 的缺省值。自动（未存储）颜色仍按 id 种子，不变。

## 3. 兼容

无持久化、wire、schema 变化；`BotFishAppearance`（颜色/造型 ID）不变，旧 Bot 的外观设置直接映射到小象对应造型。
回滚：恢复 `BotFish/` 目录与两端渲染器即可。

## 4. 风险与未决

- **再分发许可**：本地使用已获项目所有者授权；随 phoneDSH 以 MIT 公开再分发前须由权利人书面确认（`NOTICE` 已改写为待确认）。
- 8px 头部切片在大耳朵上可能出现细横线（celebrate 帧可见），未调查。

## 5. 验证

- `python3 spec/ui/v1/bot/fish/tools/generate_trajectory.py --check` → OK（编译真实 Swift 渲染器）
- `python3 spec/ui/v1/bot/fish/tools/check_fish.py` → OK；`test_check_fish.py` → 24 OK
- Android `:lib:testDebugUnitTest --tests '*Fish*'` → 12/12（含皇冠与短手像素断言）
- r2：Swift `swift test --filter 'BotProfile|BotRoster|BotFishAppearance|BotColor'` → 0 失败；Android `:bot:test` 499/0、`:lib` 全量 1934（唯一失败为默认色断言，已按 bot-drawer.md 更新后 0 失败）、`:app` 910/0（7 跳过）；`spec/bot/v1/tools/validate_vectors.py` PASS
- 未验证：iOS 真机/模拟器画面、Android 真机。
