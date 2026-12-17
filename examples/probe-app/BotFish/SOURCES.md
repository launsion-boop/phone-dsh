<!-- SPDX-License-Identifier: MIT -->

# 小智 BOT 紫色小象（3D 绒毛版）分层素材来源

来源：`小智BOT-多形态头像素材/02-工程分层素材包-BotFish规范/3D绒毛版`
固定版本：`5c7fccb4388020bdb47baa92b4dc3c078419717c`
交付日期：`2026-12-15`（项目所有者交付的小智 BOT 品牌素材）

用户已明确授权在 phoneDSH iOS 与 Android 中使用小智紫色小象形象素材（iOS App、Android `:lib` AAR 与 App APK，以及截图/测试工程）。各平台只读取本目录（构建期复制或打包），不得另存手改副本。随 phoneDSH 公开再分发前，须由权利人确认再分发许可（见 `docs/protocol-changes/PC-20261215-botfish-elephant-3d.md` §4）。本目录供原生分层渲染器使用，文件按交付原样复制；唯一例外是 8 个 `body.png` 的右耳按 `PC-20261216-botfish-ear-symmetry` 对齐左耳（交付原版右耳高出 13 px，显得歪头），其余未修改：

- `base/{body,fixed,face-mask,eyes-open,eyes-white,iris-left,iris-right,blush}.png`：
  经典原版小象（`long` 槽位）512×512 RGBA 图层；`body.png` 为灰度，运行时按颜色 LUT 着色。
- `hair/{twin-tail,bob,side-braid}/{body,fixed,face-mask}.png`：另外 3 套造型（元气蝴蝶结、
  挂颈耳机星芒夹、贝雷帽围巾）；配饰在 `fixed.png` 保持原色，4 种造型共用同一套眼睛、虹膜、腮红和表情 sprite。
- `expressive/eyes.png`、`expressive/mouths.png`：768×512 表情 sprite（3×4，单元 256×128）；
  `expressive/atlas.json` 为单元名称索引（与此前版本逐字节相同）。
- `atlas.json`：各状态周期等参数索引（与此前版本逐字节相同）。
- `crowned/{long,twin-tail,bob,side-braid}/{body,fixed,face-mask}.png` 与
  `overlays/{crown,crown-crystal}.png`：主 Bot 皇冠适配层与金冠/水晶冠；皇冠底缘锚定 `y=404/512`。

「固定版本」是本目录 35 个文件的内容指纹（交付原版为 `7da0ee213afd311abde91b5bb448e1f65328ac87`，`PC-20261216-botfish-ear-symmetry` 修正右耳后为当前值）：按路径排序的 `<相对路径> <SHA-256>` 行以 `\n`
连接后取 SHA-1。交付包的 `SOURCES.md` 与 `验收预览/` 不复制。替换前的大肥鱼素材来自
`launsion-boop/dsh-bot` 固定提交 `bf4075b`，见 git 历史。

## 原生打包与加载

- `examples/probe-app/project.yml` 以 `type: folder` / `buildPhase: resources`
  打包本目录，App 内路径保持 `BotFish/...`。
- `BotFishAssets` 通过 `Bundle.main.url(forResource:withExtension:subdirectory: "BotFish/base")`
  （表情 sprite 用 `"BotFish/expressive"`，其余发型用 `"BotFish/hair/<style>"`，
  带皇冠的 Bot 用 `"BotFish/crowned/long"` / `"BotFish/crowned/<style>"`）加载；
  缺失时回退 `BotAvatar`。每种（发型, crowned）首次访问时懒加载 body/fixed/face-mask
  并缓存；`crown.png` / `crown-crystal.png` 也只在首次冠冕渲染时解码，进程内共享。
- `body.png` 是灰度图，运行时按 `BotFishAppearance.color` 的 hex 构建 LUT 着色；
  着色结果按（发型, crowned, 颜色, 显示尺寸档位）缓存并进程内共享，多个头像/画廊实例不会
  逐帧重复着色。`BotFishView` 的 `appearance` 默认 `.classic`（purple + long），
  `crowned` 默认 false；变化时立即重绘。
- 渲染器按 SwiftUI `displayScale` 把圆形裁切区栅格化到 `size × scale`
  的复用位图/上下文，不再先画 512×512 再缩放；普通头像裁切 416px
  `{x:48,y:30}`，crowned 头像按上游改为 448px `{x:32,y:10}`，皇冠在 flat
  层内、头部变换之后绘制，随后与头部一起参与 8px 切片位移。`BotFish/`
  原始 512 源空间坐标保持不变。
- `BotFishView` 读取 `EnvironmentValues.botFishPaused`（默认 false）；为 true
  时暂停时间线并保留最后一帧。Bot 页在非 Bot tab 上设置它。
- 截图工程 `scripts/ci/bot-ui/capture.sh` 同样把本目录作为 folder 资源打包，
  生成全部状态的静态画廊（`gallery`，顶部含 crowned 行：idle/thinking/
  working/happy 96pt 与 32pt、20pt 各一格）、thinking/working/speaking/
  alerting/celebrate 的 3 帧动态连拍（`dynamic`，间隔约 150ms），以及
  15 色 × 4 发型 idle 静帧的外观网格（`appearanceGrid`，40pt）。

## 皇冠与短手（小象适配）

皇冠盒/基线按显示尺寸档位取 212/206（≤40pt）、208/202（≤64pt）、204/200，贴合小象额顶；
默认 gold，`crown-crystal.png` 保留给 crownStyle 接入。原鱼形的侧鳍改为同色毛绒短手（`paintPaw`），
位置、动作参数（`finL/finR/finWave/finFold`）与此前一致。见 `spec/ui/v1/bot/fish/fish.md` §8.3、§8.4。
