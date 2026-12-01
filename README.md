# ReX

> **UTAMYLOVE 分支**：在原版 ReX 0.6.5 上加了監控主畫面（三種風格可切換）、懸浮小儀表、油圖跳動警示、騎完自動引擎健檢與趨勢、AI 解讀（Claude／DeepSeek）、六色櫻色主題。套件名稱 `io.github.utamylove.rex`，可以和官方 ReX 同時安裝。只讀監控的原則不變：調校寫入全部擋下。

繁體中文 | [English](README.en.md)

aRacer RC X 系列 ECU 的 Android／iOS 即時儀表、資料記錄與即時調校 App。

**非官方**第三方工具，與 aRacer 無關。平常只讀（連線時會設定 ECU 要廣播哪些資料）；只有按儀表控制鈕、自己按下「開始調校」，或自己確認改調校密碼、QB 整顆燒錄（實驗功能）之後才會寫入 ECU。

<img src="docs/screenshots/landscape.webp" alt="橫向進階儀表" width="960">

| 進階 | 巡航 | 監控 |
| :---: | :---: | :---: |
| <img src="docs/screenshots/advanced.webp" alt="進階" width="250"> | <img src="docs/screenshots/cruise.webp" alt="巡航" width="250"> | <img src="docs/screenshots/monitor.webp" alt="監控" width="250"> |

<details>
<summary>更多畫面</summary>

| 多通道示波 | 通道列表 |
| :---: | :---: |
| <img src="docs/screenshots/scope.webp" alt="多通道示波" width="300"> | <img src="docs/screenshots/channels.webp" alt="通道列表" width="300"> |

| 暗色主題 | 淺色主題 |
| :---: | :---: |
| <img src="docs/screenshots/red.webp" alt="暗色主題" width="300"> | <img src="docs/screenshots/light.webp" alt="淺色主題" width="300"> |

| 錄製紀錄 | 設定 |
| :---: | :---: |
| <img src="docs/screenshots/recordings.webp" alt="錄製紀錄" width="300"> | <img src="docs/screenshots/settings.webp" alt="設定" width="300"> |

| 即時調校 | 選表 |
| :---: | :---: |
| <img src="docs/screenshots/tune.webp" alt="即時調校" width="300"> | <img src="docs/screenshots/tables.webp" alt="選表" width="300"> |

</details>

## 功能

- 三種儀表版面、最多 6 通道示波、通道列表與故障碼
- 錄製 `.loga`（與 XTune 相容），可離線重播
- 儀表控制 MAP／AT／Pit／LC／TC／EB（依 ECU 型號與授權）
- 即時調校：油圖、單值與開關，改完停手約 1.2 秒寫入並讀回確認；油圖上顯示引擎目前的位置
- 功能專頁：怠速、TPS 學習、快排、eBoost、回火、自動暖車、自動調校等（依 ECU 型號）
- 調校包（表的定義）有兩種來源：匯入自己的 XTune 安裝檔，手機自己做（拿得到跟 ECU 同一版的官方原廠檔就用它，否則用 XTune 版型加上 ECU 讀到的 IO 設定）；或跟電腦版 [XenoBrex](https://github.com/xeno-hf/XenoBrex) 配對同步（加密連線，也能上傳錄製；同步目前只有 Android 版）
- 還原原廠調校（調校包是用官方原廠檔做的才有）、改調校密碼、把 ECU 上讀到的內容存成調校檔（每次存一個新檔；IO 設定來自調校包的範本，不是存檔時重讀的）
- QB 整顆燒錄（實驗功能）：把 aRacer 官方的韌體、IO 設定與原廠調校燒進 ECU
- 自動尋找 ECU、斷線重連、手機 GPS 車速
- 介面：English、繁體中文、简体中文、日本語

## 開始使用

1. 從 [Releases](https://github.com/xeno-hf/ReX/releases/latest) 下載 Android APK 或 iOS 未簽章 IPA。iOS 請先用 AltStore、Sideloadly 等工具，以自己的 Apple ID 簽署安裝；不需要自行編譯，IPA 不能直接點開安裝。
2. 連上 ECU 的 Wi-Fi，開啟 ReX 按連線。也可以匯入 `.loga` 離線重播。

ReX 內建各型號常用的監控通道，連線時會依 ECU 自動切換，不需要匯入任何檔案。想看完整通道的話，可以在設定裡另外匯入自己的 ControlFile XML。

即時調校需要調校包（表的定義）。兩種做法：在調校頁匯入自己的 XTune 安裝檔（Android 手機版的 `.xapk`／`.apks`），手機自己做；或在電腦裝 XenoBrex，匯入自己的定義檔後，用「更多 → 同步到電腦」跟 ReX 配對同步。ReX 不附定義檔與金鑰。

需求：Android 10+／iOS 15+（iPhone／iPad）。跟 XenoBrex 配對同步目前只有 Android 版。監控與儀表控制目前只有 Android 版搭配 Mini X 實車驗證過；iOS 實車連線、其他型號，以及**所有會寫進 ECU 的調校功能（即時調校、還原、還原原廠調校、改調校密碼、QB 燒錄）都未經實車實測，風險自負**。

## 使用教學

[安裝、連線、儀表、錄製、調校](docs/guides/getting-started.md)。問題與想法歡迎到 [Discussions](https://github.com/xeno-hf/ReX/discussions)。

## 建置

需要 JDK 17+ 與 Android SDK（Platform 37.2）。

```sh
./gradlew :app:assembleRelease
```

未設定自己的簽章時，release 版會用 debug key 簽。

iOS 需要 macOS 與 Xcode，產出未簽章 IPA，請用自己的 Apple ID 簽章：

```sh
./rx-ios/app/build.sh device
```

## 安全

- 每一個送出的幀都先過寫入閘門（`rx-session/src/commonMain/kotlin/rx/session/WriteGate.kt`）：平常只放行讀取與儀表控制；按下「開始調校」後才放行調校包裡的表與功能專頁的命令。改調校密碼只放行使用者確認的那一幀，一次；QB 燒錄只放行確認過的那一份計畫裡的幀，照順序、各一次。其他韌體或整包寫入一律擋下。
- 開始調校時先整份讀回 ECU，備份存好並讀回確認之後才放行寫入；備份存不起來就不開始。
- 調校包的平台、版本（V／C）與車種代號（Table ID）都要跟 ECU 一致才寫；斷線、重連或換了 ECU 會立刻收回寫入權限，要重新開始調校。
- ECU 拒絕的表不再送出。「還原」先關掉 ECU 的自動學習（自動調校、超級自動調校、寬域閉迴路）並確認已關，重讀開始時備份的每一張表，不同或不確定的逐列重寫並讀回確認，最後把自動學習恢復成備份時的設定。途中有一步沒做成（自動學習關不掉、有表讀不到、被拒絕、寫不進去或讀回不同）就停下來、不再寫，並顯示沒能還原的表數與前幾張；這時可能已經寫回一部分，自動學習可能留在關閉。還原原廠調校也是同一套做法。
- 改表會直接改變引擎的行為。請在安全的地方、停車狀態下調校，改過的設定自己負責。
- QB 燒錄會抹除 ECU 再寫入官方韌體與原廠調校，調校密碼回到出廠的 888888；中斷或失敗的話，ECU 可能要再燒一次才能開機。計畫綁定準備時的那條連線：之後斷過線或換了 ECU 就不開始，燒錄中途連線換了就停（韌體燒完 ECU 自己重開機之後，不會另外重新確認 ECU 的身分）。燒錄中 ReX 自己不會中斷連線，但系統把 App 關掉、手機沒電或離開 Wi-Fi 範圍仍會中斷；計畫與進度只在記憶體裡，App 被關掉之後不能接續，要重新準備、從頭再燒。
- 改調校密碼只送到開確認框時的那條連線；送出後沒收到 ECU 回覆時，ReX 會說「不確定有沒有改成功」、手機仍存著舊密碼，不會重送。
- 連線時會設定 ECU 的廣播通道；XTune 下次連線會自行寫回。
- 風險自負。騎車時請專心看路。

## 授權

GPL-3.0，見 [LICENSE](LICENSE)。字型 Oxanium 採 SIL Open Font License。商標聲明見 [NOTICE.md](NOTICE.md)。
