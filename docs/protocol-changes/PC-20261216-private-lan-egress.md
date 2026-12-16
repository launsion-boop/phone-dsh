# 協議變更單：出網白名單放行內網 IP（private-LAN literal）

## 0. 摘要

```yaml
change: PC-20261216-private-lan-egress
contracts: [P05]
status: implemented
breaking: false
version_decision: 放寬既有 host 准入規則，不新增欄位、錯誤碼、標頭或持久化鍵；舊資料與舊版本照常運作
base: 92c281c2c
contract_revision: spec/v1/gateway-security.md §5「Classes」@PC-20261216-private-lan-egress
```

## 1. 識別與角色

- trigger → 現況 → 期望：使用者回報 Bot 在沙箱 `curl http://172.19.5.164:8767/mcp` 得到 `the host allow-list rejected …`，要求「把私有地址也全部放行，不要再擋」。現況：§5 規定無 IP 類別豁免，未列入白名單的內網位址一律 `host_not_allowed`，而使用者白名單項目只能是 DNS 名稱，內網 IP 根本無法加入。期望：內網 IP 字面量不需白名單項目即放行；loopback 與公網照舊。
- 協調者兼 contract owner、iOS／Android implementer、reviewer：同一 agent（三個角色的輸出都在本單與提交中）。
- Owning spec：`spec/v1/gateway-security.md` §5、§9、Android user-owned network settings 段；golden `spec/v1/golden/gateway/egress-003`（說明更新）與新增 `egress-008…013`。

## 2. 契約 delta

| 項目 | Before → After |
| --- | --- |
| 准入 | 只有白名單規則或 MCP 精確路由 → 另加「private-LAN 字面量」：IPv4 `10/8`、`172.16/12`、`192.168/16`、`169.254/16`、`100.64/10`，IPv6 `fc00::/7`、`fe80::/10`，以及 IPv4-mapped 落在上述範圍者 |
| 字面量判定 | 嚴格點分四段十進位（無前導零）或 RFC 4291 IPv6（無 zone id）；其他寫法（十六進位、短格式、`10.0.0.1.example`、`*.local` 名稱）一律視為普通主機名，不解析 DNS |
| 不變 | loopback（`127/8`、`::1`、`localhost`、IPv4-mapped loopback）、`0.0.0.0`、`::`、多播、公網字面量仍需白名單；scheme／verb 閘、§5.1 寫入授權、Task 能力、憑據與 MCP 授權、轉址逐跳重檢都不變；Android 設定檔損壞時仍 fail closed |
| 錯誤 | 不新增；被拒仍是 `host_not_allowed` |
| 向量檢查器 | `gateway_check.py` 的 fixture host 由「僅 `example.invalid`／`127.0.0.1`」擴為另含不可路由的字面量（內網、loopback、RFC 5737／3849 文件範圍）；可路由的真實主機仍被拒，檢查器變異測試照常有效 |

自檢：沒有第二套表達；沒有新欄位；loopback 刻意排除（App 自身的閘道與 Bot MCP 伺服器都在 loopback 上）。

## 3. 相容性

| 情形 | 行為 |
| --- | --- |
| 新 App、舊設定檔 | 設定不變，額外放行內網字面量 |
| 回滾到舊 App | 內網字面量回到需白名單；無資料遷移 |
| iOS ↔ Android | 同一判定，`PrivateNetworkAddress` 兩端逐條對應，邊界清單測試相同 |

## 4. 分工與證據

- iOS：`Sources/PhoneDSHGateway/PrivateNetworkAddress.swift`、`GatewaySessionCoordinator.isAllowed`；測試 `Tests/PhoneDSHGatewayTests/PrivateLANEgressGoldenTests.swift`（共享向量走真實准入點，拒絕案例走完整閘道且零 socket）。
- Android：`android/net/.../PrivateNetworkAddress.kt`、`AllowListEgressPolicy.permits`、`NetworkAccessSettings.permits`；`GatewayVectorConformanceTest` 自動跑 `egress-008…013`，`PrivateNetworkAddressTest` 同一邊界清單。
- 剩餘風險：未在真機上對實際內網設備做端到端驗證；以 DNS 名稱（如 `xxx.local`）指向內網的主機仍需白名單項目（可加 `*.local`）。

## 5. 修訂紀錄

| revision | 由誰 | 原因 | 通知了哪些端 |
| --- | --- | --- | --- |
| r1 | 協調者 | 初版 | iOS、Android |
