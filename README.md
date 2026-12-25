# LANFS

LAN File Server：在手機上跑檔案伺服器，電腦用瀏覽器就能管理手機檔案。

類似 X-plore 的 WiFi 分享，但介面與功能自己掌控。

## 目前進度

**第 1 步**：伺服器 + 瀏覽 + 下載
- 手機 App：啟動/停止、顯示連線網址、授權檔案存取
- 手機端 QR Code 快速連線；顯示目前連線數、累計流量與即時傳輸速率
- 前景服務（螢幕關掉也持續運作）、WakeLock / WifiLock
- 電腦端網頁面板：資料夾導覽、篩選、排序、批次下載（資料夾打包 ZIP；單檔支援 Range，可拖影片）
- 裝置連線核准、單次連線限時與權限控制、路徑穿越防護

**第 2 步**：縮圖、預覽、搜尋
- 圖片與影片縮圖（手機端解碼並快取，列表與縮圖兩種檢視，記住上次選擇）
- 點圖片 / 影片 / 音樂直接預覽，← → 切換，Esc 關閉；PDF 與文字檔在新分頁開啟
- 搜尋：輸入關鍵字即時篩選目前資料夾，按 Enter 搜尋所有子資料夾
- 排序：名稱 / 時間 / 大小

**第 3 步（本版）**：上傳、新增資料夾、改名、刪除
- 每台裝置連線前由手機核准，可分別勾選修改權限並設定 1～30 分鐘的單次連線時間（預設 10 分鐘）
- 上傳：按鈕或拖曳檔案／整個資料夾（包含多層子資料夾與空資料夾）進頁面；同名檔案可選「覆蓋 / 自動改名 / 略過」；有進度與取消；保留檔案原本的修改時間
- 改名、刪除（單一或勾選多個，Delete / F2 快捷鍵）；刪除前一定會確認，資料夾會連內容一起刪，**無法復原**
- 上傳、改名、刪除後會通知系統媒體庫，相簿與檔案 App 會跟著更新
- 防護：寫入只接受 cookie / 標頭中的連線碼、必須帶自訂標頭且 Origin 要相符（防 CSRF）、檔名不可含 `/`、符號連結不會被跟隨
## 架構

```
www/index.html            手機 App 畫面（Capacitor WebView）
www/panel/index.html      電腦瀏覽器看到的面板（由手機伺服器提供）
android/.../server/       純 Java：HttpServer、FileApi、NetUtil（不依賴 Android，可在電腦上測）
android/.../FileServerService.java   前景服務
android/.../FileServerPlugin.java    Capacitor 外掛（JS ⇄ 原生）
```

HTTP API（需經手機核准）：`GET /api/info`、`/api/status`、`/api/list?path=`、`/api/download?path=[&inline=1]`、`POST /api/archive`（表單欄位 `base`、重複的 `path`）、`/api/thumb?path=`、`/api/search?path=&q=`
寫入（需開啟修改，並帶 `X-PFS: 1`）：`PUT /api/upload?path=&name=[&conflict=fail|rename|overwrite][&mtime=]`、`POST /api/mkdir?path=&name=`、`POST /api/rename?path=&to=`、`DELETE /api/delete?path=[&recursive=1]`

## 用 GitHub Actions 出 APK

1. 把整個資料夾推到 GitHub（`main` 分支）
2. Actions 頁籤 → Build APK → 跑完後下載 artifact `LANFS-apk`
3. 解壓後把 `LANFS.apk` 裝到手機（需允許安裝未知來源 App）

專案內含固定的 `android/app/debug.keystore`，讓每次建置的簽章一致，新版可直接覆蓋安裝。這把金鑰是公開的，只適合自己側載使用。

## 使用

1. 手機開熱點，電腦連上
2. 開 App → 授權（會跳到系統設定，開啟「允許存取所有檔案」）→ 啟動伺服器
3. 在電腦瀏覽器開啟畫面上的網址；手機收到連線申請後核准，並可選擇修改權限與 1～30 分鐘期限（預設 10 分鐘）

網址有多個時，熱點通常是 `ap0` / `swlan0` 之類的介面（App 只能依名稱猜測，標示為「可能是熱點」）。

## 本機開發

```
npm ci
npx cap sync android     # 改了 www/ 之後要同步
npx cap open android     # 用 Android Studio 開啟
```
