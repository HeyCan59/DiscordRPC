<div align="center">

# DiscordRPC v1.0

**自訂你的 Discord Rich Presence 活動狀態**

![Version](https://img.shields.io/badge/Version-v1.0-5865F2?style=flat-square)
![Java](https://img.shields.io/badge/Java-17%2B-ED8B00?style=flat-square)
![GUI](https://img.shields.io/badge/GUI-Swing-344054?style=flat-square)
[![Discord](https://img.shields.io/badge/Discord-加入社群-5865F2?style=flat-square&logo=discord&logoColor=white)](https://discord.gg/CHtjGwpfak)

透過本機 IPC 自由設定 Discord 活動、圖片、按鈕與隊伍人數。<br>
無需 Bot、Bot Token、自架伺服器或第三方 Java 函式庫。

[快速開始](#快速開始) · [功能特色](#功能特色) · [配置管理](#配置管理) · [原始碼編譯](#原始碼編譯) · [常見問題](#常見問題)

</div>

## 介面預覽

<div align="center">
  <img src="assets/screenshot.png" alt="DiscordRPC v1.0 Rich Presence 控制台" width="560">
  <p><sub>DiscordRPC v1.0 — 深色主題控制台</sub></p>
</div>

## 功能特色

| 功能 | 說明 |
| --- | --- |
| 活動類型 | Playing、Listening、Watching、Competing |
| 自訂狀態 | 自由設定 Details 與 State |
| 圖片資產 | 支援大圖、小圖及滑鼠提示文字 |
| RPC 按鈕 | 最多兩組自訂名稱與 HTTP(S) 網址 |
| 隊伍人數 | 選擇是否顯示目前及最大人數 |
| 配置管理 | 儲存、載入及恢復上次配置 |
| 即時操作 | 啟動 RPC、更新狀態、停止 RPC |
| 本機連線 | Windows 命名管道及 Linux/macOS Unix domain socket 實作 |

## 系統需求

- Java 17 或更新版本；編譯需 JDK 17+。
- 已登入的 Discord 桌面版（網頁版及手機版無法提供本機 IPC）。
- 主要使用教學以 Windows 10/11 為例；其他平台提供 IPC 實作，但實際相容性仍待驗證。

## 快速開始

1. 開啟 Discord 桌面版並登入。
2. 前往 [Discord Developer Portal](https://discord.com/developers/applications)，建立應用程式。
3. 在 General Information 複製 Application ID。如需圖片，於 Rich Presence / Art Assets 上傳圖片並記下 Asset Key。
4. 雙擊 `DiscordRPC v1.0.jar`，或執行：

   ```sh
   java -jar "DiscordRPC v1.0.jar"
   ```

5. 填寫 Application ID 及所需欄位，按下 **啟動 RPC**。
6. 修改內容後按 **更新狀態**（至少間隔五秒）。
7. 按 **停止 RPC** 或關閉程式，程式會嘗試清除已發布的活動。

## 欄位設定

| 欄位 | 用途／範例 |
| --- | --- |
| Application ID | Developer Portal 的 Application ID（不是 Token） |
| Type | Playing（正在遊玩）、Listening（正在聆聽）、Watching（正在觀看）、Competing（正在競賽） |
| Details | 正在撰寫 Java 程式 |
| State | 開發 DiscordRPC |
| Large Image / Large Text | `logo` / 我的專案 |
| Small Image / Small Text | `java` / Java 17+ |
| Button 1 / Button 2 | 官方網站 / `https://example.com/` |
| Party Size | 勾選後輸入 `2 / 4` |

> [!NOTE]
> 活動名稱取自 Developer Portal 的應用程式名稱，而非 Details。圖片可留空；若填寫提示文字，需同時填寫對應的 Asset Key。按鈕每組可留空，啟用時需同時填寫名稱（最多 32 字元）與 HTTP(S) 網址（最多 512 字元）。

## 配置管理

使用 **儲存配置** 將表單保存為 UTF-8 `.properties` 檔案，也可儲存未完成的草稿。使用 **載入配置** 恢復設定；若已連線，請先停止 RPC。

程式下次啟動時會恢復最後一次成功儲存或載入的配置，但不會自動發布活動。未儲存的修改不會自動保留。

| 平台 | 最後一次配置的位置 |
| --- | --- |
| Windows | `%APPDATA%\DiscordRPCStudio\last-config.properties` |
| macOS / Linux（或 Windows 無 APPDATA） | `~/.discord-rpc-studio/last-config.properties` |

配置僅存於本機，不包含 Discord Token 或帳號密碼。若網址包含私人資訊，請勿分享配置檔。

## 原始碼編譯

不需要 Maven 或 Gradle。Windows 可直接執行 `build.bat`，它會編譯、打包並執行自我測試。

macOS / Linux：

```sh
mkdir -p dist
javac --release 17 -encoding UTF-8 -d dist src/DiscordRPC.java
jar --create --file "DiscordRPC v1.0.jar" --main-class DiscordRPC -C dist .
java -jar "DiscordRPC v1.0.jar"
```

### 專案結構

```text
.
├── assets/                    # 品牌圖示及介面截圖
│   └── screenshot.png
├── dist/                      # 編譯後的 class 檔案
├── src/
│   └── DiscordRPC.java         # Java 原始碼
├── build.bat                  # Windows 建置腳本
├── DiscordRPC v1.0.jar        # 可執行程式
└── README.md
```

### 技術架構

| 元件 | 職責 |
| --- | --- |
| Window | Swing UI、背景 IPC 工作 |
| Settings | 欄位驗證及 SET_ACTIVITY 資料組合 |
| Rpc | 握手、封包收發、PING/PONG、nonce 比對與逾時 |
| Pipe / Unix | Windows 命名管道及 Unix domain socket |
| Json | JSON 編碼與回應解析 |
| ConfigStore | 本機配置儲存與載入 |

### 測試

```sh
java -jar "DiscordRPC v1.0.jar" --self-test
java -jar "DiscordRPC v1.0.jar" --socket-test
```

第二項為 Linux/macOS 本機 Socket 模擬測試，需要允許建立 Unix Socket 的環境。原專案紀錄顯示已通過記憶體模擬及配置測試；實際 Discord 連線、Windows GUI 與管道相容性仍待驗證。

## 常見問題

**為什麼無法連線？** 確認 Discord 桌面版已登入，必要時完全結束 Discord 並以一般使用者重新啟動。Windows 可使用 PowerShell 檢查 IPC 管道：

```powershell
[System.IO.Directory]::GetFiles('\\.\pipe\') | Where-Object { $_ -match 'discord-ipc' }
```

**為什麼其他人看不到活動？** 檢查 Discord 活動隱私設定；Discord 也可能優先顯示其他應用程式或限制更新頻率。

**為什麼自己看不到 RPC 按鈕？** 請好友或另一個帳號確認顯示結果。清空按鈕欄位後更新即可移除按鈕。

**為什麼沒有 Streaming 或 Custom？** 本專案的本機 RPC SET_ACTIVITY 不提供這兩種活動類型。

## 開發更新紀錄

目前發行檔及介面標示為 v1.0；以下保留原 README 的歷史開發版本標記，不代表目前發行版本。

<details>
<summary>展開歷史開發紀錄（v1.1–v1.6）</summary>

### v1.1：Windows IPC 相容性修正
優先嘗試 Win32 裝置命名空間 `\\.\pipe\discord-ipc-0` 至 9，必要時依序改用 `\\?\pipe\discord-ipc-0` 至 9。
連線全部失敗時，會顯示 Windows 實際回傳的錯誤原因，不再一律顯示找不到 Discord。
Windows 路徑選擇及錯誤回報已透過模擬測試驗證，仍需要實際 Windows Discord 驗證。

如果仍然失敗，開啟 PowerShell 並執行：
```powershell
[System.IO.Directory]::GetFiles('\\.\pipe\') | Where-Object { $_ -match 'discord-ipc' }
```
若有輸出，請截圖新的錯誤視窗；若沒有輸出，請完全結束 Discord 並以一般使用者重新啟動，也確認不是使用 Discord 網頁版。

### 固定介面、版權及 RPC Buttons
- 保留 v1.1 的 Windows IPC 路徑相容性與錯誤顯示。
- 視窗依表單所需大小配置後鎖定，不可拖曳邊緣調整大小。
- Java Swing 自訂標題列：最小化與最大化按鈕停用、關閉按鈕可用、標題列仍可拖曳移動。作業系統的工作列或快捷鍵功能不由本程式鎖定。
- 底部只顯示「版權所有 © 2021 - 2025 · Red night moon Team」，不再顯示上方獨立的團隊名稱。
- Button 1、Button 2：左側是名稱，右側是完整網址，例如「官方網站」/ https://example.com/ 及「Discord」/ https://discord.com/。
- 每組均可留空；啟用需同時填寫名稱（最多 32 字元）及 HTTP(S) 網址（最多 512 字元）。
- 按鈕隨啟動及更新一起送出。清空後更新可移除；Discord 目前不會向活動發布者本人顯示自己的 Rich Presence 按鈕，請好友或另一個帳號檢查。
- 本版已編譯，通過 JSON、IPC 模擬、按鈕驗證與封包測試。實際 Windows GUI 及真實 Discord 按鈕顯示仍待驗證。


### v1.3：Activity Type
- Type 下拉選單位於 Application ID 下方，預設 Playing。
- Playing = 0；Listening = 2；Watching = 3；Competing = 5。
- 本機 RPC SET_ACTIVITY 不支援 Streaming (1)、Custom (4)，因此不提供這兩個選項。
- 修改 Type 後，按「更新狀態」即可送出新類型。
- 已移除 Timestamp 勾選框與時間戳記封包資料。Discord 本身仍可能顯示平台自行記錄的活動時間。
- 模擬測試已驗證四種數值與更新類型，並確認沒有 Timestamp。實際 Windows GUI 及 Discord 顯示仍待驗證。


### v1.4：配置儲存與載入
- 填好欄位後按「儲存配置」，選擇檔案名稱和儲存位置（例如 開發模式.properties）。同名檔案覆蓋前會詢問。
- 可建立多份 UTF-8 .properties 配置，包含 Application ID、Type、Details、State、圖片與提示文字、Button 1 / Button 2 名稱和網址、隊伍人數開關及數值。即使尚未完成欄位也可保存草稿。
- 按「載入配置」選擇檔案，即可替換介面欄位；如果目前已連線，請先按停止 RPC。
- 下次開啟程式會自動恢復最後一次成功儲存或載入的配置，但不會自動連線或發布活動。修改後請再次儲存，未儲存的修改不會自動保留。
- 供下次自動載入的配置副本：Windows 為 %APPDATA%\DiscordRPCStudio\last-config.properties；其他平台為 ~/.discord-rpc-studio/last-config.properties（Windows 無 APPDATA 時也使用此路徑）。
- 配置只存於本機，不包含 Discord Token 或帳號密碼。檔案為可讀純文字，若網址包含私人資訊，請勿分享該配置。
- 通過實際配置檔寫入、讀取、Unicode 往返測試、覆蓋測試、未完成草稿及錯誤格式拒絕測試；保留此前 RPC 模擬測試。尚未實際驗證 Windows GUI 檔案選擇對話框。


### v1.5：原生檔案對話框與窄版介面
- 將 JFileChooser 改為 Java AWT FileDialog（Windows 直接使用系統 Explorer 式另存新檔/開啟對話框）。
- 儲存預設檔名 discord-rpc.properties，首次預設桌面（若存在）；同一次執行後續會沿用上次操作的檔案位置。
- 若漏填副檔名則補上 .properties；Windows 原生對話框針對已存在的選擇檔案會詢問是否覆蓋。若補副檔名導致目標不同，程式也會確認覆蓋。
- Windows/JDK 可能不將自訂檔名篩選器呈現為指定的檔案類型，下方的類型清單及深色/淺色由作業系統和 Java 原生視窗決定；載入時仍會驗證副檔名及內容。
- 主視窗左右間距、主要文字欄位（29 → 21 欄）、按鈕欄位、Party Size 欄位皆縮窄，維持固定大小與清楚字體。原生對話框尺寸由 Windows 控制，可像一般檔案總管視窗一樣調整。
- v1.4 的配置格式及最後一次配置路徑不變。
- 已通過副檔名、配置檔讀寫與 RPC 模擬測試。尚未在實際 Windows 桌面環境確認原生開啟/儲存畫面及主畫面實際像素寬度。


### v1.6：還原寬度與社群圖示
- 將主視窗文字欄位、間距及隊伍人數欄位恢復為 v1.4 未縮窄前的配置，保留 v1.5 原生檔案對話框。
- 在右上角標題列、視窗控制按鈕左方加入 GitHub 及 Discord 圖示。
- GitHub：https://github.com/
- Discord：https://discord.gg/CHtjGwpfak
- 點擊圖示使用 Java Desktop.browse 在系統預設瀏覽器開啟，若系統不支援則顯示網址，不會自動開網頁。
- 圖示來自 Simple Icons v16：https://simpleicons.org/ ；原始 SVG 及轉色 PNG 放於 assets/，PNG 於建置時打包至 JAR，並透過 Java 資源路徑載入。品牌商標屬原品牌權利人；僅用於表示連結目的地。
- 已測試圖示解碼及繪製、兩個網址及既有配置、RPC 模擬功能。實際 Windows 畫面及點擊開啟瀏覽器尚待驗證。

</details>

## 參考與社群

- [DiscordRPC 文件](https://github.com/discord/discord-api-docs/blob/main/developers/topics/rpc.mdx)
- [Discord Rich Presence 文件](https://docs.discord.com/developers/discord-social-sdk/development-guides/setting-rich-presence)
- [Discord 社群](https://discord.gg/CHtjGwpfak)
- [Simple Icons](https://simpleicons.org/) — 品牌圖示來源，商標屬原權利人。

---

<div align="center">
  <strong>Red night moon Team</strong><br>
  <sub>版權所有 © 2021 - 2026 · Red night moon Team</sub>
</div>
