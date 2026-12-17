# 協議變更單：Bot 失敗回合留在消息流並可重試

```yaml
change: PC-20261215-bot-failed-turn-inline-retry
contracts: [P09]
status: frozen
breaking: false
version_decision: none — 只改 Bot 對話頁的呈現規則；不新增 wire 欄位、事件或錯誤碼；重試沿用普通 chat 發送
base: 657ff81ba（本地工作樹）
contract_revision: spec/ui/v1/pages/bot-chat.md @ 本地工作樹
```

- Trigger → 現況 → 期望：失敗回合（`turn/end` reason 非 completed/aborted）的 error notice 依 bot-chat.md 只在頭部狀態行顯示約 6 s 後消失，
  消息流裡只剩用戶自己的消息，看不出哪裡失敗、也沒有重試（模擬器 2026-12-15 復現：連續 3 個失敗回合無任何痕跡）。成熟應用（Grok、ChatGPT）都保留行內錯誤與重試。
  期望：失敗回合在消息流保留一行「回覆失敗 · 原因 · 重試」。
- 受影響端：Android `:lib`（`BotUiStateDerivation.visibleRows` 對 NOTICE 的過濾、Bot 對話頁渲染）先行；iOS `BotChatPage` / 顯示規則**有意後續跟進**，
  跟進前 iOS 保持舊行為（純呈現層差異，兩端數據與 wire 相同，無互通問題）。
- 不變：notice 的投影與 fail-closed 解析；denial 不進消息流；會話紀元 info notice 規則；頭部狀態行的短暫提示。
- 驗證：Android 單元測試（失敗回合行出現、只有最近一個有重試、重試走普通發送、401 提示）＋ 模擬器用本地 stub 模型復現失敗回合。
- 依賴：與 Q2（新 Bot 開場 UI 遷移）改同一頁面文件，Q2 完成後再實作。
