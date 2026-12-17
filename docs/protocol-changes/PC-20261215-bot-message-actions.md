# 協議變更單：Bot 消息操作（分享、重新生成）與「回到最新」

```yaml
change: PC-20261215-bot-message-actions
contracts: [P09]
status: frozen
breaking: false
version_decision: none — 純呈現層；分享走系統分享面板；重新生成沿用普通 chat 發送；不新增 wire 欄位、事件或錯誤碼
base: 657ff81ba（本地工作樹）
contract_revision: spec/ui/v1/pages/bot-chat.md @ 本地工作樹
```

- Trigger：對標 Grok / ChatGPT 類應用。現況兩端長按只有「複製」（Android 另有「查看來源」），沒有分享、重新生成；長對話向上翻後沒有回到最新的入口。
- 期望：長按增加「分享」；最近一條 Agent 回答在無回合進行時增加「重新生成」（重發其前一條用戶消息）；離開底部超過一屏時出現「回到最新」按鈕。
- 受影響端：Android `:lib` Bot 對話頁先行；iOS 有意後續跟進（呈現層差異，無互通問題）。
- 驗證：Android 單元測試 + 模擬器（本地 stub 模型）。

## 已知分歧（有意保留，含退出條件）

- `spec/ui/v1/tokens.json#interaction.contextMenu`（`botMessageRow`）與 `interaction.md` 是 iOS `.contextMenu` 的鏡像，每項都要 iOS `file:line` 來源；
  iOS 還沒有「分享」「重新生成」，所以不能寫進目錄（放寬來源規則屬於放寬檢查，禁止）。
- 因此 Android 暫時由頁面在目錄項（複製、查看來源）之外追加這兩項（`ui/bot/page/chat/BotMessageActions.kt`，用 `PdshMenuAnchor`）。
- 退出條件：iOS 實現這兩項後，把它們加進 `botMessageRow` 目錄（帶 iOS 來源）並同步 golden，Android 頁面改回完全由目錄驅動。
- 另：自動滾動改為「讀者離開尾部時不再被新行拉回」（新行是用戶自己的消息時仍滾到底），與本頁既有規則「用户已离开尾部时以上自动滚动不抢回位置」一致。
