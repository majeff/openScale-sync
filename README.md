# openScale-sync（個人 fork）

繁體中文（主要維護版本）｜[English](README.en.md)

本專案 fork 自 [oliexdev/openScale-sync](https://github.com/oliexdev/openScale-sync)，感謝上游開發者與貢獻者。本 fork 的功能、發行版本及問題回報與上游分開。

> [!IMPORTANT]
> 本 fork 規劃只提供 Android **debug APK**，不會上架 Google Play 或 Apple App Store。上游的商店版本與發行檔不是本 fork 的版本。
>
> Debug 版套件名稱為 `com.health.openscale.sync.debug`，與上游正式版分開安裝，**不會自動共用設定**。只在可信任的電腦啟用 USB 偵錯，測試後請關閉；請先備份 openScale 量測資料。

## 簡介

openScale-sync 將 openScale 的量測資料同步至外部服務。既有體重單位為 kg；體脂、肌肉及體水分以百分比同步，其他單位轉換由接收端處理。

既有功能包括：

- 支援 Health Connect、Wger、Endurain、SparkyFitness、InfluxDB、Webhook、MQTT 3.1／5.0 與資料夾備份（Android 系統目錄選取器），MQTT 包含 Home Assistant 自動探索。
- 即時同步新增、修改、刪除及清除操作；可在總覽調整服務順序，排列較上方的服務會先同步。
- Health Connect 匯入會將完全相同時間的重複紀錄合併成單筆，避免 openScale 產生重複量測。
- 資料夾備份使用格式 v2，每位使用者每年最多產生 body／vitals／activity／sleep 四個 gzip 檔；內容未變時不覆寫，只有資料實際異動才更新歷史檔。
- 從 Health Connect、Wger 或 MQTT 匯入資料；可依服務選擇匯入、匯出或雙向同步。
- 可選背景同步、手動完整同步、失敗重試與待同步紀錄顯示。
- MQTT、InfluxDB、Webhook 支援多使用者；其他服務同步所選使用者。

## MQTT 相容格式

- 單筆量測維持既有欄位，新增可選 `endDate`（epoch millis）與 `recordKind`（`INSTANT`／`INTERVAL`／`SESSION`）。既有數值欄位不變。
- history 保留既有 `fields`／`units`／`rows` 結構與欄位順序；另加對齊 rows 的可選 `timing` 陣列，每項為 `end_date_ms` 與 `record_kind`。既有消費者可以忽略 `timing`。
- `values` 使用 stable builtin identity；步數、距離、活動熱量、睡眠、運動及生命徵象可透過此 generic payload 傳輸，不改變既有 canonical 欄位。
- 可個別啟用服務，並視需要啟動前景服務。

## 血壓、血糖與尿酸開發狀態

無體重紀錄的通用匯入需要 openScale provider API v5 以上。Health Connect 已支援血壓與血糖雙向同步；血糖值及餐別會連同量測時間與外部來源識別保存。尿酸沒有對應的一般 Health Connect 健康資料類型，先保留在 openScale。

通用後端資料中，四個新內建生命徵象欄位保留 `builtin.` 前綴，避免與舊版同名自訂欄位混淆。既有體重欄位名稱不變。

Health Connect 是裝置上的資料交換層，不等於雲端備份。
資料夾備份由 Android 系統目錄選取器授權，只能讀寫使用者選取的資料夾；該位置可為本機儲存空間或已安裝雲端 App 提供的 provider。備份以 gzip 壓縮，並依使用者、類別及年份分割檔案，不需要 Google OAuth。

## 實機驗證備註

目前維護者的主要實機驗證環境包含 Google Health Connect、資料夾備份、BDR208，以及雲康寶實機韌體 `V49.0`。該協定確認可回傳含時間的 0xB4 儲存歷史，但 openScale 目前只確認接收後的資料完整性並回覆，避免跨使用者誤匯入；尚未將 QN 歷史匯入 openScale。各版本的實測項目與版本號以 Release 說明及裝置日誌為準；其他裝置或前端版本仍需獨立驗證。

## 隱私、問題與貢獻

應用程式沒有廣告。一般資訊可參閱上游 [隱私權政策](https://github.com/oliexdev/openScale-sync/wiki/Privacy-Policy)與 [Wiki](https://github.com/oliexdev/openScale-sync/wiki)。本 fork 特有的問題請回報給本 fork 維護者，不要直接向上游回報。

若希望支持上游開發者，可使用上游 [PayPal 贊助頁面](https://www.paypal.com/cgi-bin/webscr?cmd=_s-xclick&hosted_button_id=H5KSTQA6TKTE4&source=url)或 [GitHub Sponsors](https://github.com/sponsors/oliexdev)。

## 畫面截圖

以下為專案現有截圖，新功能的畫面可能不同：

![服務總覽](fastlane/metadata/android/en-US/images/phoneScreenshots/1_en-GB.png)
![服務設定](fastlane/metadata/android/en-US/images/phoneScreenshots/2_en-GB.png)
![同步設定](fastlane/metadata/android/en-US/images/phoneScreenshots/3_en-GB.png)
![其他設定](fastlane/metadata/android/en-US/images/phoneScreenshots/4_en-GB.png)

## 授權

本專案依 GNU GPL v3 授權，完整條款與上游版權聲明請參閱 [LICENSE](LICENSE) 和 [英文文件](README.en.md)。
