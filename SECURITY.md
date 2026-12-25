# 安全政策

## 支援範圍

本 fork 由維護者 `jeffma` 維護，來源 repository 為 `https://scm.ma7.in/jeffma/openScale-sync`。此政策僅適用本 fork；上游 `oliexdev/openScale-sync` 及其他 fork 的弱點請依各自專案的安全政策通報。

目前維護的分支為 `feature/health-data-categories-and-device-sync`。Release、tag、APK 與分支狀態以 repository 公告為準；不要假定自行編譯或第三方散布的 APK 與來源相同。

## 私密通報

若發現可能造成健康資料、帳號憑證、藍牙通訊或其他敏感資訊外洩，請先透過 repository 的私密回報／聯絡維護者機制通知 `jeffma`，不要建立公開 issue、Pull Request 或 Discussion。

通報時請提供：

- 受影響的 commit、branch 或 debug APK 版本
- 影響範圍與可重現步驟
- Android 版本、裝置/AVD、已啟用的 connector
- 風險評估及可能的修補方向
- 僅包含必要、去識別化的 log 或最小測試資料

請勿提供真實健康紀錄、存取 token、密碼、OAuth 資訊、keystore、資料庫、adb dumps、SAF URI 或其他 secrets。若公開 issue 已意外包含敏感內容，立即關閉並聯絡維護者協助處理，不要以繼續留言補救。

維護者會儘量確認回報、協調修補與後續揭露時機；本 fork 不保證特定回應或修復 SLA。除非事件本身允許，請在修補與使用者有可行緩解措施前勿公開漏洞細節。

## Fork、分支與 Pull Request

沒有直接寫入權限的貢獻者請：

1. fork 本 repository；
2. 從 `feature/health-data-categories-and-device-sync` 建立名稱清楚的 feature/fix branch；
3. 在不包含 secrets、個人健康資料或本機路徑的情況下提交可重現測試；
4. 對本 fork 建立 Pull Request，並描述影響範圍與驗證方式。

安全修補若不適合公開討論，先私密聯絡維護者確認流程。由 fork 建立的公開 PR 仍不可包含 exploit token、真實憑證或未經去識別化的資料。

## 禁止提交的內容

不得提交 API key、token、cookie、密碼、keystore、簽章檔、個人憑證、真實使用者健康資料、雲端帳號、私有 endpoint、adb 擷取資料，或可用來還原上述資訊的備份檔。測試請使用 fixture 或合成資料。
