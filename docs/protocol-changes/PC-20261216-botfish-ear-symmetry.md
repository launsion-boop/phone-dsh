# PC-20261216-botfish-ear-symmetry — 小象右耳对齐左耳

## 0. 摘要

```yaml
change: PC-20261216-botfish-ear-symmetry
contracts: [P09]
status: implemented (shared asset folder; iOS and Android read the same files)
breaking: false
version_decision: asset content + pin only; no schema, layer or renderer change
base: 7587a97ba
asset_pin: 7da0ee213afd311abde91b5bb448e1f65328ac87 (delivered) → 5c7fccb4388020bdb47baa92b4dc3c078419717c
```

Protocol impact: P09 — BotFish asset pin (`SOURCES.md` 固定版本, `fish.md` upstream_pin,
`golden/assets.json`, `check_fish.py` ASSET_REVISION) changes.
P26: none — no Bot surface behaviour change.

## 1. Trigger → 现况 → 期望

- Trigger：用户反馈 header 胶囊里的头像「还是歪的」，并指出「一只耳朵大一只耳朵小」。
- 现况：交付的 `body.png`（8 个文件，7 个逐字节相同 + `hair/side-braid`）右耳顶边 `y=153`，左耳 `y=166`，
  右耳高出 13 px（512 px 图）；左右外缘对称（58 / 455，中线 256.5）。姿态 roll 已为 0 时仍显得歪头。
  `face-mask`、`fixed`、眼睛等其它图层左右对称。
- 期望：右耳与左耳等高；其余像素不变。

## 2. 修改

用户在 2026-12-16 明确选择「本地修正素材」（而不是等设计方重新导出）。

- 右耳区域用左耳以 `x' = 513 − x` 镜像替换：接缝 x=276（y≤236）→ x=338（y≥262）线性过渡，
  水平 18 px smoothstep 羽化；y 330–356 竖向淡出，不动手臂和 Z 形鼻子。
- `hair/side-braid/body.png`：在修正后的基础 body 上贴回贝雷帽像素（与基础 body 差值 > 24 且 x ≤ 298），
  修正未触及的像素一律保留原文件值。
- 结果：两耳顶边均为 y=166；与原文件的差异只在 x 279–456、y 152–347 内。
- 工具为一次性本地脚本（未入库）；可复现参数如上。

## 3. 兼容

纯素材；图层尺寸、格式（RGBA 8-bit sRGB）、文件名、数量不变。回滚：还原 8 个 `body.png` 与四处 pin。

## 4. 验证

- `python3 spec/ui/v1/bot/fish/tools/check_fish.py` → OK（97 cases, 954 frames, 35 assets）。
- `python3 spec/ui/v1/bot/fish/tools/test_check_fish.py` → 24 OK。
- `generate_trajectory.py --write` 重新生成：trajectory 仅源引用（行号 / sha）变化，无帧数据变化；
  同时修复了 9e53b2560 / 7587a97ba 留下的 16 个过期锚点。
