# 主機服務通道（host services）

guest 裡的 iDroid 主機服務（`app.iemu.idroid.host`，原始碼在 `overlay/packages/IDroidHost`）和 iOS 端的 app 之間的通道。剪貼簿、系統設定、分享這類要交給 iOS 處理的服務都走這條通道。

## 傳輸

- virtio-vsock stream，guest 監聽 **port 5562**。Kernarium 的 vsock 裝置會拒絕所有由 guest 發起、往 host 的連線；guest 內部的 vsock 只有少數系統 domain 能用（SELinux neverallow，app 一律不行），所以連進來的是 host 或這些系統元件。
- 同時只有一條連線。新的連線取代舊的，舊連線會被關掉。
- 連線斷了就是斷了，host 重新連線後重新打招呼。guest 不保留任何待送的訊息。

已使用的 port：5555 adbd、5556 動作感測器、5557 震動 HAL（上游的觸覺）、5558 遊戲手把、5559 溫度 HAL（以上 5557–5559 是上游 Andarium 1.1 的）、5561 指紋、5562 主機服務、5563 AAC 編解碼器（Kernarium 的 Codec2 store）、5564 composer（host 持有顯示時的圖層清單）。

## 訊框

```
u32 LE  header 長度（1 … 65536）
u32 LE  body 長度（0 … 64 MiB）
header  UTF-8 JSON 物件
body    原始位元組
```

header 一定有 `"t"`（訊息種類）。不認得的種類、不認得的欄位一律忽略，讓兩端可以各自升級。長度超出範圍視為協定錯誤，直接關掉連線。

## 訊息（版本 1）

### `hello`（雙向）

host 連上後先送，guest 回一個自己的。

```json
{"t": "hello", "v": 1, "caps": ["clipboard", "config", "share"]}
```

`caps` 是這一端支援的服務。只送對方也支援的服務。

### `clipboard`（雙向）

body 是 UTF-8 文字。

```json
{"t": "clipboard", "mime": "text/plain", "sensitive": false}
```

- guest → host：Android 的剪貼簿變更時送出（由 host 設定的內容不會回送）。`sensitive` 對應 Android 的 `ClipDescription.EXTRA_IS_SENSITIVE`，host 應該只放在本機、不同步到其他裝置。
- host → guest：guest 直接設成 Android 的剪貼簿內容。只給沒有宣告 `clipboard.offer` 的 guest；iOS 讀別的 app 複製的內容時會先問使用者，所以 host 改用下面的 offer。
- 文字上限 1 MiB。

### `clipboard.offer`、`clipboard.read`（剪貼簿的延後讀取）

guest 在 `hello` 的 `caps` 裡宣告 `clipboard.offer` 時，host 不主動讀 iOS 的剪貼簿，只說它有新的文字；Android 的 app 真的讀剪貼簿時，guest 才向 host 要。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `clipboard.offer` | host → guest | `id` | iOS 的剪貼簿有新的文字（`id` 是 `UIPasteboard.changeCount`）。guest 把 Android 的剪貼簿設成延後的文字，內容等有 app 讀取時才要。 |
| `clipboard.read` | guest → host | `req`、`id` | 要 offer `id` 的文字。host 這時才讀 iOS 的剪貼簿（iOS 可能先問使用者）。 |
| `clipboard.reply` | host → guest | `req` | body 是那段文字；剪貼簿已經換掉、沒有文字或使用者拒絕時，body 為空。 |

guest 端：`ClipboardProvider` 以 `content://app.iemu.idroid.host.clipboard/ID` 提供這段文字，剪貼簿的描述帶 `com.kernarium.clipboard.DEFERRED_TEXT`；Android 的 ClipboardService（Kernarium 的 frameworks/base patch）在前景 app 第一次讀取時解析它，把剪貼簿換成那段文字。

### `config`（host → guest）

```json
{"t": "config", "night": true, "locales": "zh-Hant-TW,en-US", "fontScale": 1.0, "hour24": true}
```

每個欄位都可省略，省略就是不改。guest 只在值不同時才套用，因為每次套用都會讓 Android 重建所有 activity。

- `night`：系統深色模式。
- `locales`：BCP 47 語言標籤，以逗號分隔，依偏好排序。
- `fontScale`：字體大小倍率，guest 會限制在 0.85 … 2.0。
- `hour24`：iOS 的「24 小時制」；guest 寫入 `Settings.System.TIME_12_24` 並送出 `ACTION_TIME_CHANGED`，讓狀態列等時鐘重新格式化。

這些設定與時區（開機時由 kernel command line 帶入）都來自 iOS，所以映像沒有開機設定精靈：AOSP 的 Provision 在第一次解鎖時把裝置標成已設定。

### `share`（guest → host）

使用者在 Android 的分享選單選了「透過 iOS 分享」。

```json
{"t": "share", "text": "…", "subject": "…",
 "files": [{"name": "a.jpg", "mime": "image/jpeg", "size": 12345}]}
```

`text`、`subject`、`files` 都可省略。body 是 `files` 依序串接的內容，每個檔案的長度是它的 `size`。host 把它們交給 iOS 的分享面板。總大小上限 64 MiB。

### 系統分享選單（`sharesheet`，版本 1）

`app.iemu.idroid.host` 的 `ChooserActivity` 是系統分享選單（RRO 覆寫 `config_chooserActivity`）。host 提供 `sharesheet` 時，它把要分享的內容和能接收的 Android activity 一起交給 host，host 在自己的分享面板裡把它們和裝置自己的目標並列。

guest → host：

```json
{"t": "share.sheet", "session": 7, "title": "…", "text": "…", "subject": "…",
 "files": [{"name": "a.jpg", "mime": "image/jpeg", "size": 12345}],
 "targets": [{"id": 0, "label": "Messages", "icon": 2345}]}
```

body 先是 `files` 依序串接的內容，接著是每個 target 的圖示（PNG，長度是它的 `icon`）。檔案放不下時只送文字，Android 目標照樣可選。

host → guest：`{"t": "share.pick", "session": 7, "target": 0}`（選了 Android 目標，guest 以原分享 app 的身分與授權開啟它）或 `{"t": "share.cancel", "session": 7}`（取消，或分享給了裝置自己的目標）。

guest → host：`{"t": "share.dismiss", "session": 7}`，Android 端先結束了這次分享，host 收起面板。

沒有 host，或 host 不提供 `sharesheet` 時，`ChooserActivity` 改以簡單的清單列出同樣的 Android 目標。

### 輸入法（`ime`，版本 1）

guest 的 `HostKeyboard`（Android 輸入法服務）把 Android 的編輯框接到 iOS 的鍵盤。它是映像唯一的輸入法，也是預設的輸入法（`method.xml` 的 `isDefault`）；host 在 `hello` 宣告 `ime` 時，guest 在第一次連線時再確認它已啟用、已選為預設，之後尊重使用者在 Android 裡的選擇。

文字位置一律以 UTF-16 code unit 計算。`seq` 是 host 每次編輯遞增的序號；guest 回報時附上它最後套用的 `seq`，host 收到比自己最後送出的還舊的回報就忽略，因為那時還有編輯在路上。

guest → host：

| `t` | 欄位 | 意義 |
|---|---|---|
| `ime.start` | `inputType`、`imeOptions`、`action`、`actionLabel`、`hint`、`before`、`selected`、`after`、`seq` | 編輯框取得焦點，host 叫出鍵盤。`before`／`after` 是游標前後最多 1000 字。 |
| `ime.selection` | `before`、`selected`、`after`、`composing`（`[start, end]`，相對於 `before` 的開頭，可省略）、`seq` | 選取範圍或內容變了。 |
| `ime.cursor` | `x`、`y`、`w`、`h` | 插入點在 guest 畫面上的位置（像素）。 |
| `ime.hide` | | 編輯結束，host 收起鍵盤。 |

host → guest：

| `t` | 欄位 | 意義 |
|---|---|---|
| `ime.commit` | `text`、`seq` | 輸入文字；`"\n"` 依編輯框設定執行動作（送出、下一個…）或換行。 |
| `ime.compose` | `text`、`seq` | 設定組字中的文字（游標在組字結尾）；空字串清掉組字。 |
| `ime.finish` | `seq` | 確定組字。 |
| `ime.replace` | `before`、`after`、`text`、`seq` | 刪掉游標前 `before`、後 `after` 個字再輸入 `text`（自動修正）。 |
| `ime.delete` | `seq` | 倒退鍵。 |
| `ime.key` | `code`、`meta`、`seq` | Android 按鍵碼（方向鍵、Tab、Esc、Delete…），`meta` 是 Android 的 meta state。 |
| `ime.height` | `px` | iOS 鍵盤蓋住 guest 畫面底部的高度（guest 像素），0 表示沒有螢幕鍵盤。 |
| `ime.dismissed` | | 使用者自己收起了 iOS 鍵盤。 |

### 開啟網址（`open`，版本 1）

映像裡沒有瀏覽器。`app.iemu.idroid.host` 接下 Android 的 http(s) `ACTION_VIEW`（Custom Tabs 在沒有提供者時也會退回這條路），交給 host。

guest → host：

```json
{"t": "open", "url": "https://…", "callback": "com.example.app"}
```

`callback` 只在網址是 OAuth 授權請求、`redirect_uri` 用的是某個 Android app 能接的自訂 scheme 時才有。host 有 `callback` 就用 `ASWebAuthenticationSession` 登入（和 Safari 共用 cookie），否則在 app 裡的 Safari（`SFSafariViewController`）開網址。

host → guest：

```json
{"t": "open.result", "url": "com.example.app:/oauth2redirect?code=…"}
```

登入完成時 host 送回 redirect 網址，guest 用 `ACTION_VIEW` 交給接這個 scheme 的 Android app。使用者取消就什麼都不送。

### 簡訊、電話與郵件（`link`，版本 1）

映像裡沒有簡訊、電話與郵件 app。`app.iemu.idroid.host` 的 `LinkActivity` 接下 sms:、smsto:、mms:、mmsto:、mailto: 的 `ACTION_SENDTO`／`ACTION_VIEW` 與 tel: 的 `ACTION_DIAL`／`ACTION_VIEW`（沒有號碼的 `ACTION_DIAL` 當成 `tel:`），交給 host 後立刻結束。`ACTION_CALL` 不接（映像沒有 `CALL_PHONE`）。

guest → host：

```json
{"t": "link", "url": "smsto:+15551234", "body": "…", "subject": "…",
 "to": ["a@example.org"], "cc": ["…"], "bcc": ["…"]}
```

`url` 是 Android 的 URI 原樣，其他欄位都可省略：`body` 是 `sms_body` 或 `EXTRA_TEXT`，`subject` 是 `EXTRA_SUBJECT`，`to`、`cc`、`bcc` 是 `EXTRA_EMAIL`、`EXTRA_CC`、`EXTRA_BCC`。host 把它們併成 iOS 認得的網址（簡訊 `sms:號碼&body=…`，多個收件人時 `sms:/open?addresses=…&body=…`；郵件 `mailto:收件人?cc=…&bcc=…&subject=…&body=…`；extra 優先於 URI 自己的欄位，收件人合併），在前景時開啟裝置的「訊息」、「電話」或「郵件」，撥號前 iOS 會先問使用者。裝置開不了（例如 Simulator）或 Andarium 不在前景時，host 只記錄下來，不回應。

### 共用儲存空間的變更（`media`，版本 1）

/sdcard 放在 iOS「檔案」app 時，host 在「檔案」app（或其他 app 透過 file coordination）改了裡面的檔案後通知 guest，guest 請 MediaProvider 重新索引那些路徑。

host → guest：

```json
{"t": "media.scan", "paths": ["DCIM/Camera/a.jpg", "Download"]}
```

路徑相對於 /sdcard（`/storage/emulated/0`）。被刪除的路徑也一樣列出，MediaProvider 會把它移出索引。guest 會等 darwinfs 的 revalidate 間隔過了再掃描，確保看得到變更。

### 照片選擇器（`photos.pick`，版本 1）

app 要照片或影片時（照片選擇器的 `ACTION_PICK_IMAGES`，以及要圖片或影片的 `ACTION_PICK`、`ACTION_GET_CONTENT`），`app.iemu.idroid.host` 的 `PickerActivity` 改開裝置自己的照片選擇器。guest 發請求，host 以 `{"t": "photos.reply", "req": N, …}` 回應同一個 `req`；拒絕或失敗時回應只有 `error`。guest 把型別以 `.reply` 結尾的訊息都當成對同一個 `req` 的回應。

| 請求（guest → host） | 回應欄位 |
|---|---|
| `photos.pick`：`max`（最多幾個，0 表示不限）、`filter`（`images`、`videos`、`any`） | `picked`：每筆 `handle`、`size`、`mime`、`name`，依挑選的順序；取消時是空陣列。host 開裝置自己的照片選擇器（不需要照片權限），把挑中的項目以最相容的格式（JPEG、H.264）寫成暫存檔，guest 以 `photos.read`／`photos.close` 取用。host 的 hello 列出 `photos.pick` 時才有 |
| `photos.read`：`handle`、`offset`、`length` | body 是那一段資料 |
| `photos.close`：`handle` | （無回應）host 刪掉暫存檔 |
| `photos.dismiss`：`req` | （無回應）呼叫的 app 先離開了，host 關掉還開著的選擇器 |

host 不讀照片庫，也不要照片庫的權限。檔案只在使用者選中後才傳，guest 以 `photos.read` 一段段拉取，自帶流量控制；相機拍的影片也這樣取（見「相機」）。

### 預覽（`preview`，版本 1）

`app.iemu.idroid.host` 的 `PreviewActivity`（「iOS 預覽」）接 `ACTION_VIEW` 的圖片、影片、音訊、PDF、文字與 Office 文件，交給 iOS 的 Quick Look。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `preview.data` | guest → host | `id`、`offset` | body 是不在共用儲存空間的檔案的一段，依序送完才送 `preview` |
| `preview` | guest → host | `req`、`name`、`mime`，以及 `path` 或 `id`＋`size` | 開啟預覽。`path` 是相對於 /sdcard 的路徑：host 直接開「檔案」資料夾裡的同一個檔案，可以標註並寫回；否則開 `id` 送來的內容（host 的暫存檔，不可編輯） |
| `preview.reply` | host → guest | `req`、`error`（可省略） | 使用者關掉預覽時才回；host 無法預覽時回 `error: "unsupported"` |
| `preview.dismiss` | guest → host | `req` | Android 端先離開（返回鍵）：收起預覽 |

host 只開共用儲存空間之內的 `path`（不跟隨符號連結、不接受 `..`）。

### 定位（`location`，版本 1）

`app.iemu.idroid.host` 是 Android 的 "gps" 與 "network" 定位提供者（沒有 GNSS HAL，Kernarium 的 frameworks/base patch 讓 overlay 單獨提供 "gps"）。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `location.request` | guest → host | `gps`、`network` | 兩個提供者各自想要的定位間隔（毫秒），0 表示不要；兩個都是 0 時 host 停止定位。連線（hello）後重送 |
| `location.fix` | host → guest | `lat`、`lon`、`acc`、`time`（毫秒），以及可省略的 `alt`、`vacc`、`speed`、`sacc`、`course`、`cacc` | 一筆裝置定位，交給有需求的提供者 |

host 第一次需要定位時（而且在前景）才向使用者要「使用 App 期間」的定位權限；被拒絕時不送 `location.fix`。

### 地理編碼（`geocode`，版本 1）

`app.iemu.idroid.host` 是 Android 的地理編碼提供者（`Geocoder`），由裝置的地理編碼回答。guest 一次送一個請求。

| 請求（guest → host） | 回應欄位（`geocode.reply`） |
|---|---|
| `geocode`：反查是 `lat`、`lon`；正查是 `name`，可省略的 `bounds`（`[南, 西, 北, 東]`）；兩者都有 `max`（最多幾筆）、`locale`（BCP 47） | `results`：每筆可省略的 `lat`、`lon`、`name`、`thoroughfare`、`subThoroughfare`、`locality`、`subLocality`、`adminArea`、`subAdminArea`、`postalCode`、`countryCode`（ISO 3166-1）、`countryName`、`lines`（地址的每一行）；查不到時是空陣列 |

失敗（沒有網路、被限流）時回應帶 `error`，Android 的 `Geocoder` 回報 IOException。

### 從裝置分享進 Android（`share.receive`，版本 1）

裝置的 Share Extension（分享面板的「Android」）列出 guest 的分享目標，使用者選一個後，Andarium 把內容送進來。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `share.targets` | guest → host | `targets`：`component`（"package/class"）、`label`、`icon`（body 裡 PNG 的長度）、`types` 與 `multipleTypes`（`ACTION_SEND`、`ACTION_SEND_MULTIPLE` 的 filter 接受的 MIME 樣式，萬用字元寫成 `image/*`、`*/*`） | 接受 `ACTION_SEND` 或 `ACTION_SEND_MULTIPLE` 的 activity；連線時與 app 安裝、移除時送出，host 存到 App Group 給 Share Extension，Share Extension 依 Android 的 MIME 比對規則只列出接受這次分享的 activity（沒有 `types` 時全部列出） |
| `share.data` | host → guest | `id`、`offset` | body 是分享的檔案依序接起來的一段，送完才送 `share.receive` |
| `share.receive` | host → guest | `id`、`files`：`name`、`mime`、`size`；可省略的 `target`、`text`、`subject` | guest 依 `size` 切出檔案（`content://app.iemu.idroid.host.incoming/ID/NAME`），以 `ACTION_SEND`／`ACTION_SEND_MULTIPLE` 啟動 `target`，沒有 `target` 時交給 Android 自己選 |

### 通知（`notifications`，版本 1）

`app.iemu.idroid.host` 的 `NotificationBridge` 是 Android 的通知監聽器（framework 開機時授權）。常駐、前景服務的通知與群組摘要不送。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `notification.post` | guest → host | `key`、`package`、`app`、`title`、`text`、`when`；body 是 app 圖示的 PNG（可省略） | 一則通知，host 以同一個 `key` 發成裝置的通知；同 `key` 再送就是更新。host 連上時 guest 重送所有通知 |
| `notification.remove` | guest → host | `key` | Android 移除了這則通知 |
| `notification.open` | host → guest | `key` | 使用者在裝置上點開：guest 送出它的 content intent |
| `notification.dismiss` | host → guest | `key` | 使用者在裝置上清除：guest 也清除 |

### 正在播放（`nowplaying`，版本 1）

`app.iemu.idroid.host` 的 `NowPlayingBridge` 經通知監聽器取得 Android 的 active media sessions，選第一個在播放（或緩衝）的 session，沒有就選第一個暫停的。它顯示在裝置的「正在播放」（控制中心、鎖定畫面、配件），也是子母畫面顯示與控制的對象。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `nowplaying` | guest → host | `state`（`playing`、`paused`、`buffering`、`stopped`，沒有 session 時 `none`，其他欄位省略）、`package`、`app`、`title`、`artist`、`album`、`duration`（毫秒，0 是不知道）、`position`（送出當下的毫秒數）、`speed`、`actions`（`play`、`pause`、`toggle`、`seek`、`next`、`previous`、`stop`）、`art`（封面 id，0 是沒有）；body 是封面 PNG（最長邊 512） | 選中的 session 換了、狀態或 metadata 變了就送。封面只在 id 改變時放進 body，同一個 id 沿用 host 手上那張。host 連上時重送 |
| `nowplaying.command` | host → guest | `action`（同上，`seek` 另帶 `position` 毫秒） | 使用者在裝置上按的控制，交給 session 的 transport controls |

host 依播放中的速度從 `position` 推算目前位置。

### 保持螢幕開啟（`screen`，版本 1）

Android 的螢幕不會自己逾時（`screen_off_timeout` 是 `INT_MAX`），裝置何時休眠由 host 決定。`app.iemu.idroid.host` 的 `ScreenBridge` 監聽 PowerManager 預設顯示器的螢幕逾時政策（app 視窗的保持螢幕開啟、或保持螢幕開啟的 wake lock；充電時保持開啟不算）。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `screen.keep_on` | guest → host | `on`（bool） | 有東西讓 Android 的螢幕保持開啟時為 `true`。政策改變就送，host 連上時重送 |

host 在 `on` 為 `true` 時讓裝置保持清醒，否則交給裝置自己的自動鎖定。guest 只在 host 提供 `screen` 時送；host 在 guest 的 hello 有 `screen` 時才依它，否則照舊。

### ADB 金鑰（`adb.keys`，版本 1）

Android 信任的電腦以 `/data/misc/adb/adb_keys` 為準（除了 host 自己那把，見 Kernarium 的 adbd topic）：在 Android 的「要允許 USB 偵錯嗎？」選了一律允許的電腦、host 加進去的金鑰，都是這個檔案裡的一行。檔案由 framework 的 adb 服務管理（Kernarium 的 frameworks/base adb topic：`IAdbManager.getUserKeys`、`addUserKey`、`removeUserKey`；有人直接改檔案時，framework 也照檔案更新），一把金鑰在最後一次連線後 `window` 毫秒內沒再連線，Android 就把它從檔案移除。adbd 只在 USB 偵錯開著時信任這些金鑰。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `adb.keys` | host → guest | `req` | 列出金鑰 |
| `adb.keys.add` | host → guest | `req`、`key` | 加入一行 adb 公鑰（`base64 註解`，`adbkey.pub` 的內容），當作剛連線過；已有同一行時重新開始計時 |
| `adb.keys.remove` | host → guest | `req`、`key` | 移除這一行，並結束用它驗證的連線（Android 的「撤銷 USB 偵錯授權」也會；設定 `adb_disconnect_sessions_on_revoke` 為 0 時不結束） |
| `adb.keys.reply` | guest → host | `req`、`keys`：每筆 `key`（那一行）、`last`（最後連線，毫秒）、`expires`（Android 移除它的時間，毫秒；不會過期時 0）；`window`（毫秒，0 表示不會過期）、`debugging`（USB 偵錯開著）；可省略的 `error`（`invalid`：`key` 不是一把 adb 公鑰，沒有加入；`unavailable`：adb 服務沒有回答） | 每個請求都以做完之後的清單回答 |

guest 不主動通知變動：host 在顯示清單時自己定時再問，並在 `expires` 到時把那把金鑰從畫面拿掉。清單也可能有 host 自己那把：USB 偵錯開著時，adbd 會把 host 的連線回報給 framework，framework 就把它寫進檔案。host 自己濾掉它。

### 子母畫面（`pip`，host → guest）

```json
{"t": "pip", "active": true}
```

host 只用子母畫面顯示 guest 的影片、沒有東西顯示其餘畫面時送 `active: true`：guest 的每個程序停止繪圖（`DrawingBridge` 設 `sys.idroid.drawing`，再要所有程序重讀系統屬性，frameworks/base 的 `ActivityThread` 依它開關 hardware renderer），`active: false` 或 host 斷線時恢復並重畫。

### 網路狀態（`network.state`，host → guest）

```json
{"t": "network.state", "metered": true}
```

連線時與裝置網路改變時送出。`metered` 為 true（行動網路、昂貴或「低數據模式」的路徑）時，guest 把它的 Wi-Fi 網路標成按流量計費。

### 相機（`camera`，版本 1）

映像沒有相機。`app.iemu.idroid.host` 的 `CameraActivity` 接下 `MediaStore.ACTION_IMAGE_CAPTURE` 與 `ACTION_VIDEO_CAPTURE`，交給 host 的相機拍攝。

guest → host：`{"t": "camera.capture", "req": 1, "video": false, "seconds": 0}`（`seconds` 是影片長度上限，0 表示不限）。

host → guest：`photos.reply`（同一個 `req`）：

- 照片：`{"kind": "preview"}`，body 是 JPEG；
- 影片：`{"handle": 9, "size": …, "mime": "video/quicktime"}`，guest 以 `photos.read`／`photos.close` 拉取；
- 使用者取消或裝置沒有相機：`{"error": "…"}`。

guest 把結果寫到呼叫者的 `EXTRA_OUTPUT`；照片沒有 `EXTRA_OUTPUT` 時以縮圖回傳（`data`）。

guest → host：`{"t": "camera.dismiss", "req": 1}`，Android 端在 host 回應前先離開了（按返回鍵或呼叫者結束），host 收起相機。

### WebView（`webview`，版本 1）

Android 的 WebView 由裝置的 web view 顯示（`docs/webview.md`）。WebView provider（`app.iemu.idroid.webview`）在每個 app 的程序裡，經 `app.iemu.idroid.host` 的 ContentProvider `app.iemu.idroid.host.webview`（`WebViewRelay`）轉達；`id` 同時是 WebView 的 display-layer 區域 id（從 0x10000 起），只有建立它的 app（uid）能操作它。host 的回報由 `WebViewRelay` 經 app 建立 WebView 時給的 `Messenger` 送回 app 的主執行緒。兩邊都經 binder，一次交易約 1 MiB：超過一段（128 KiB）的字串或位元組值分段過去，呼叫或訊息本身以 `#pieces` 指名它（`IDroidPieces`）：app 給 relay 的值先以 `piece` 呼叫送出；relay 給 app 的值留在 relay，app 以 `take` 呼叫逐段取回（Messenger 是 oneway 交易，排在收方只有約一半大小的 binder 緩衝區裡，一次送多段會塞滿）。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `webview.create` | guest → host | `id`、`uid` | 建立 web view；同一個 `uid` 的 web view 共用一份 cookie 與儲存空間 |
| `webview.destroy` | guest → host | `id` | WebView 銷毀，或 app 的程序結束 |
| `webview.load` | guest → host | `id`、`url`、`headers` | `loadUrl` |
| `webview.post` | guest → host | `id`、`url`；body 是表單資料 | `postUrl`（application/x-www-form-urlencoded；非網路網址由 provider 改用 `loadUrl`） |
| `webview.html` | guest → host | `id`、可省略的 `base`；body 是 UTF-8 的頁面 | `loadData`、`loadDataWithBaseURL` |
| `webview.navigate` | guest → host | `id`、`action`：`back`、`forward`、`reload`、`stop` | |
| `webview.eval` | guest → host | `id`、`req`；body 是腳本 | `evaluateJavascript`，以 `webview.result` 回答 |
| `webview.settings` | guest → host | `id`、`js`、可省略的 `ua`、`windows`、`popups`、`console` | JavaScript 開關與 app 設的 user agent；`windows`、`popups` 是 `supportMultipleWindows`、`javaScriptCanOpenWindowsAutomatically`；`console` 表示 app 的 `WebChromeClient` 讀 console（host 才注入 console 的掛鉤） |
| `webview.decided` | guest → host | `req`、`override` | app 對 `webview.decide` 的回答：`override` 為 true 時 web view 不前往 |
| `webview.state` | host → guest | `id`、`url`、`title`、`progress`（0–100）、`back`、`forward`、`loading`、`history`（`url`、`title`，由舊到新，目前一頁前後各至多 50 頁）、`index`（目前一頁；沒有頁面時為 -1） | 頁面狀態有變時送出，供 getter、`copyBackForwardList` 與 `WebChromeClient` 的標題、進度 |
| `webview.page` | host → guest | `id`、`finished`、`url` | 主框架的新文件生效（commit）或載入完成（`onPageStarted`、`onPageFinished`）；與 Chromium 的 WebView 一樣在 commit 時開始，app 在 `onPageStarted` 用 `evaluateJavascript` 注入的腳本才會進到新文件 |
| `webview.result` | host → guest | `req`、可省略的 `failed`；body 是結果的 JSON | 腳本拋出例外或結果無法以 JSON 表示時是 `null` |
| `webview.error` | host → guest | `id`、`url`、`code`（`WebViewClient.ERROR_*`）、`description` | 主框架載入失敗（`onReceivedError`） |
| `webview.decide` | host → guest | `id`、`req`、`url`、`gesture`、`redirect` | 頁面要前往 `url`（主框架、不是 app 自己載入、不是上一頁／下一頁／重新整理）：app 的 `shouldOverrideUrlLoading`；host 最多等 5 秒，沒有回答就前往 |
| `webview.interfaces` | guest → host | `id`、`interfaces`（物件名 → 方法名陣列） | `addJavascriptInterface` 的物件（API 17 起只列標了 `@JavascriptInterface` 的方法）；host 在每個文件開始時為每個物件建立同名的 JS 物件 |
| `webview.invoke` | host → guest | `id`、`req`、`object`、`method`；body 是參數的 JSON 陣列 | 頁面呼叫了物件的方法：JS 端以帶標記的 `prompt` 同步等待，guest 在 JavaBridge 執行緒上依名稱與參數個數呼叫 |
| `webview.invoked` | guest → host | `req`、可省略的 `undefined`；body 是回傳值的 JSON | 字串、數字、布林原樣，其他為 `null`；`void` 或失敗時是 `undefined`。host 最多等 30 秒 |
| `webview.download` | host → guest | `id`、`url`、`mime`、`length`、可省略的 `disposition` | 任何框架裡 web view 顯示不了、或伺服器標成附件的回應，以及頁面以 `download` 屬性下載的連結（`disposition` 是 `attachment`，沒有 `mime`、`length` 是 -1）：交給 app 的 `DownloadListener` |
| `webview.cookies.watch` | guest → host | `uid` | 之後送來這個 app 的所有 cookie，並在變動時再送 |
| `webview.cookies` | host → guest | `uid`、`cookies`：`name`、`value`、`domain`（開頭有點表示含子網域）、`path`、`secure`、`httpOnly`、`expires`（毫秒，0 表示 session） | guest 保留一份，`CookieManager.getCookie` 同步讀它 |
| `webview.cookie.set` | guest → host | `uid`、`url`、`value`（Set-Cookie 的值） | `CookieManager.setCookie` |
| `webview.cookies.remove` | guest → host | `uid`、`session` | `removeAllCookies`；`session` 為 true 時只移除沒有期限的 |
| `webview.request` | host → guest | `id`、`req`、`url`、`method`、`headers`、`main` | 頁面要 `guest-file:`、`guest-content:`、`guest-http:`、`guest-https:` 的網址（去掉 `guest-` 就是 app 的網址；`guest-file://localhost/p` 是 `file:///p`）：guest 依序問 app 的 `shouldInterceptRequest`、讀 asset／res／檔案／content provider、或替它上網，以下面三種訊息回答 |
| `webview.response` | guest → host | `req`、`status`、`mime`、可省略的 `encoding`、`headers` | 回應的狀態與標頭；`mime` 與 `encoding` 組成 Content-Type |
| `webview.data` | guest → host | `req`；body 是內容的下一段（每段最多 256 KiB） | |
| `webview.end` | guest → host | `req`、`failed` | 回應結束；`failed` 或沒有 `webview.response` 時頁面看到載入失敗 |
| `webview.cancel` | host → guest | `req` | 頁面不要這個回應了 |
| `webview.script.add` | guest → host | `id`、`script`（provider 給的編號）、`rules`；body 是腳本 | AndroidX `addDocumentStartJavaScript`：之後 origin 符合 `rules` 的每個 frame 在文件開始、頁面的腳本之前執行它，依加入的順序。`rules` 由 provider 檢查並正規化成 `*`、`scheme://`（自訂 scheme）或 `scheme://[*.]host:port`（http、https；host 小寫 ASCII、IPv6 壓縮加括號）；比對時 `guest-` scheme 換回原本的 |
| `webview.script.remove` | guest → host | `id`、`script` | `ScriptHandler.remove`：之後的文件不再執行 |
| `webview.listener.add` | guest → host | `id`、`name`、`rules` | AndroidX `addWebMessageListener`：之後 origin 符合的每個 frame 在文件開始時就有 `window[name]`（`postMessage(字串)`、`onmessage`、`addEventListener`／`removeEventListener('message')`），在文件開始腳本之前 |
| `webview.listener.remove` | guest → host | `id`、`name` | 之後的文件沒有這個物件；已有的物件還在，但送的訊息都丟掉 |
| `webview.message` | host → guest | `id`、`name`、`origin`、`main`、`reply`；body 是訊息 | 頁面在物件上 `postMessage`；host 已依 frame 實際的 origin 檢查過規則。`origin` 是 app 的 `sourceOrigin`（opaque、`file:`、`content:` 是 `null`），`main` 表示主框架，`reply` 指名送訊息的物件（每個文件的每個物件一個）。guest 在 app 的主執行緒呼叫 listener；已移除的 listener 不呼叫 |
| `webview.reply` | guest → host | `id`、`reply`；body 是訊息 | `JavaScriptReplyProxy.postMessage`：物件的 `onmessage` 與 listener 收到 `{data, ports: []}`；文件已換掉或 listener 已移除就丟棄 |
| `webview.frame.post` | guest → host | `id`、`origin`（`*` 是任何 origin）、`ports`；body 是訊息 | `postWebMessage`：主框架的 window 收到 origin 為空字串的 `MessageEvent`。`ports` 每個指名 app 留下的那一端；host 在隔離的 world 建 `MessageChannel`，一端交給頁面 |
| `webview.port.post` | guest → host | `id`、`port`、`ports`；body 是訊息 | app 在自己那一端 `postMessage`（`ports` 同上） |
| `webview.port.close` | guest → host | `id`、`port` | app 關掉自己那一端 |
| `webview.port.message` | host → guest | `id`、`port`；body 是訊息 | 頁面在它那一端送的訊息，交給 app 那一端的 `WebMessageCallback`；非字串的資料轉成字串 |
| `webview.console` | host → guest | `id`、`level`（`log`、`debug`、`warn`、`error`）、`source`、`line`；body 是訊息 | console 訊息與未捕捉的例外，只在 `console` 設定開啟時；每秒最多 200 則 |
| `webview.httperror` | host → guest | `id`、`url`、`main`、`status`、`reason`、`mime`、`headers` | 框架的文件回應 400 以上（`onReceivedHttpError`）；WKWebView 看不到子資源的回應，`guest-` scheme 只回報主框架的文件 |
| `webview.scroll` | host → guest | `id`、`x`、`y`、`cw`、`ch`、`w`、`h`、`zoom` | 捲動位置、內容與 view 的大小（point）與縮放，每秒最多約 30 次、有變才送；guest 換成 view 的像素設 `getScrollX/Y` 並呼叫 `onScrollChanged` |
| `webview.scrollto` | guest → host | `id`、`x`、`y`（point） | app 捲動 WebView（`scrollTo`、`pageUp`／`pageDown`） |
| `webview.auth` | host → guest | `id`、`req`、`host`、`realm` | 伺服器要帳密（`onReceivedHttpAuthRequest`）；host 最多等 60 秒 |
| `webview.auth.answer` | guest → host | `req`、可省略的 `user`、`password` | 沒有帳密時頁面顯示伺服器拒絕時送的內容 |
| `webview.ssl` | host → guest | `id`、`req`、`url`、`error`（`SslError` 的代碼）；body 是憑證（DER） | 裝置不信任的憑證（`onReceivedSslError`）；host 最多等 60 秒 |
| `webview.ssl.answer` | guest → host | `req`、`proceed` | 放行的憑證（主機、port 與憑證雜湊）對這個 app 一直有效，直到 `webview.ssl.clear` |
| `webview.ssl.clear` | guest → host | `id` | `clearSslPreferences` |
| `webview.certificate` | host → guest | `id`；body 是主框架的憑證（DER），沒有就是空的 | 換頁時有變才送，給 `getCertificate` |
| `webview.find` | guest → host | `id`；body 是要找的文字 | `findAllAsync`：主框架裡不分大小寫找可見的文字，最多 1000 個，以 CSS Custom Highlight API 標示，捲到目前那一個 |
| `webview.find.next`、`webview.find.clear` | guest → host | `id`、`forward` | `findNext`、`clearMatches` |
| `webview.found` | host → guest | `id`、`active`、`count` | `FindListener.onFindResultReceived`（`active` 從 0 起） |
| `webview.print` | guest → host | `id`、`req`、`width`、`height`（point） | `createPrintDocumentAdapter` 的 `onWrite`：host 以列印格式把頁面排在這個大小的紙上（邊界半吋） |
| `webview.printed` | host → guest | `req`、可省略的 `failed`；body 是 PDF | |
| `webview.window` | host → guest | `id`、`window`、`url`、`gesture`、`dialog` | 頁面開了視窗而 app 支援多視窗：host 先建好它的 web view，app 的 `onCreateWindow` 交出一個 WebView 就以 `webview.window.adopt` 讓它顯示，否則 `webview.window.decline`；host 等 10 秒 |
| `webview.window.adopt` | guest → host | `id`、`window` | WebView `id` 改顯示那個視窗（只限開它的頁面所屬的 app） |
| `webview.window.decline` | guest → host | `window` | |
| `webview.close` | host → guest | `id` | 頁面關閉自己的視窗（`onCloseWindow`） |
| `webview.longpress` | host → guest | `id`、`req`、`type`、`extra`、`href`、`src`、`title` | 長按連結或圖片：guest 設好 `getHitTestResult` 與 `requestFocusNodeHref`／`requestImageRef` 的值後 `performLongClick` |
| `webview.longpress.answer` | guest → host | `req`、`handled` | app 處理了就不顯示裝置的選單；host 最多等 1 秒 |
| `webview.edges` | guest → host | `id`、`left`、`right`（顯示器的像素） | SystemUI 的返回手勢區（雙方的 `caps` 都有 `webview.edges` 時）：x 小於 `left`，或 `right` 不是 0 而 x 大於等於 `right` 的觸控從返回手勢區開始；0 表示那一側沒有。provider 取 WebView 視窗左右的 system gesture inset（SystemUI 只在手勢導覽時給；那一側有 mandatory system gesture inset 的是導覽列，不算），換成顯示器的座標；視窗 attach、layout、取得焦點時有變才送 |

觸控：web view 收下它範圍裡的每個觸控。從 WebView 最後回報的返回手勢區（`webview.edges`）開始的手指，host 另外從開始到結束複製一份給 guest 的觸控螢幕（web view 照樣收到），SystemUI 的返回手勢因此看得到它；WebView 收下這份複本（有 host 的 web view 時 `onTouchEvent` 一律回 true，`ACTION_DOWN` 時要求上層不要攔截），app 不拿它做事。返回成立時頁面已經跟著動了一點。

host 重新連上時，guest 為每個還在的 WebView 再送一次 `webview.create`，provider 重送設定、JS 物件、文件開始腳本、listener 與返回手勢區並重新載入目前的網址，`WebViewRelay` 也重新要求 cookie。

頁面開的視窗在 app 交出 WebView（`webview.window.adopt`）之前要的 `guest-` 網址，等它交出後由那個 WebView 回答；app 不顯示視窗時失敗。AndroidX 的 `CookieManagerCompat.getCookieInfo` 由 `WebViewRelay` 從它保留的 cookie 回答（`getcookieinfo`），每個是 `name=value; domain=…; path=…`，加上有的 `expires=`（GMT）、`secure`、`httponly`。

#### 較新的訊息（`webview.api`）

雙方的 `caps` 都有 `webview.api` 時才用。provider 以 `frame`（關於一個 WebView）與 `appframe`（關於整個 app）呼叫 `WebViewRelay`，relay 把訊息原樣轉給 host：類型以 `webview.` 開頭、不是 relay 自己產生的類型，`id` 由 relay 設成呼叫者自己的 WebView，`uid` 設成呼叫者的 uid，所以 app 只能替自己的 WebView 說話；`appframe` 帶 `wait` 時 relay 等 host 回同一個 `req` 的 `<類型>.reply`（最多 10 秒）再交給 app。host 送來而 relay 不認得、帶 `id` 的 `webview.*` 訊息，原樣交給那個 WebView 的 app（類型、header、body）。host 只接受被問的那個 WebView 的回答，每個問題一次；WebView 消失時它的問題以預設值作答（對話框視同沒有回答、檔案與權限拒絕）。只有一方有 `webview.api` 時照舊：host 自己回答頁面的問題，provider 的新呼叫得到 null，退回原本的做法。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `webview.options` | guest → host | `id`、可省略的 `zoom`、`textZoom`、`background`、`inspectable`、`muted`、`autoplay`、`files` | 沒送的欄位維持原值。`zoom`：使用者能不能雙指縮放（`supportZoom` 且 `builtInZoomControls`）；`textZoom`：百分比，host 套成頁面縮放（`pageZoom`）；`background`：頁面下的顏色（ARGB；不透明度不足時疊在白色上，web view 下面看不到 Android 的畫面）；`inspectable`：Safari 網頁檢閱器（`setWebContentsDebuggingEnabled`）；`muted`：頁面所有的 audio、video 元素靜音（AndroidX `MUTE_AUDIO`；Web Audio 不受影響）；`autoplay`：不需手勢就能播放（`setMediaPlaybackRequiresUserGesture(false)`，還沒有頁面時 host 重建 web view 才生效）；`files`：app 自己選檔（覆寫 `onShowFileChooser`） |
| `webview.pause` | guest → host | `id`、`paused` | `onPause`／`onResume`：暫停頁面的媒體（`setAllMediaPlaybackSuspended`），正在擷取的相機、麥克風改為靜音，恢復時還原 |
| `webview.timers` | guest → host | `id`、`paused` | `pauseTimers`／`resumeTimers`：同一個 app 的每個 web view 都如 `webview.pause`；JavaScript 的計時器照常 |
| `webview.zoom` | guest → host | `id`、可省略的 `by`、`initial` | `by`：`zoomBy`、`zoomIn`（1.25）、`zoomOut`（0.8），縮放乘上它，限制在頁面的上下限內；`initial`：`setInitialScale`，之後每頁載入完成時的縮放（web view 的倍數，0 是頁面自己的） |
| `webview.fling` | guest → host | `id`、`vx`、`vy`（point／秒） | `flingScroll`：以 UIScrollView 一般的減速捲到停下的位置 |
| `webview.cache.clear` | guest → host | `id`、`disk` | `clearCache`：app 頁面的 HTTP 快取，`disk` 時連磁碟上的 |
| `webview.history.clear` | guest → host | `id` | `clearHistory`：目前這頁成為上一頁清單的起點，`webview.state` 的 `history`、`back` 與返回（含頁面自己的 `history.back()`）都不再到它之前 |
| `webview.go` | guest → host | `id`、`steps` | `goBackOrForward` 一次多步，只到清單裡起點之後的頁面 |
| `webview.storage` | guest → host（`appframe`，`wait`） | `uid`、`req`、`op`（`origins`、`delete`、`deleteAll`）、可省略的 `origin` | `WebStorage`：WebKit 依網站（可註冊網域）記錄資料，`origins` 回答有資料的網站（`https://網站`），`delete` 刪掉 `origin` 所屬網站的資料；包含 localStorage、sessionStorage、IndexedDB、WebSQL、service worker、Cache API 與檔案系統，不含 cookie 與 HTTP 快取 |
| `webview.storage.reply` | host → guest | `req`、`origins` | |
| `webview.visited` | host → guest | `id`、`url`、`reload` | `doUpdateVisitedHistory`：主框架 commit 時，以及同一個文件裡網址的變更（`pushState`、`replaceState`、片段） |
| `webview.visible` | host → guest | `id`、`url` | `onPageCommitVisible`：commit 之後頁面畫出一幀（最多等半秒） |
| `webview.icon` | host → guest | `id`、`url`；body 是 PNG | `onReceivedIcon`、`getFavicon`：頁面最後一個 `icon` 連結，沒有時是網頁與 `guest-` 網址的 `/favicon.ico`；`guest-` 網址由頁面自己讀，其他由 host 從網路讀，最長邊 192；每次載入完成都送 |
| `webview.touchicon` | host → guest | `id`、`url`、`precomposed` | `onReceivedTouchIconUrl`：頁面的 `apple-touch-icon`（`-precomposed`）連結 |
| `webview.zoomed` | host → guest | `id`、`zoom`、`min`、`max` | 頁面的縮放（point／CSS pixel）與上下限，有變才送：`onScaleChanged`、`getScale`、`canZoomIn`／`canZoomOut` |
| `webview.dialog` | host → guest | `id`、`req`、`kind`（`alert`、`confirm`、`prompt`）、`url`、`message`、`default` | 頁面的對話框，頁面一直等著：app 的 `onJsAlert`／`onJsConfirm`／`onJsPrompt` 回 true 並以 `JsResult` 回答，回 false 時由裝置顯示自己的對話框。JS interface 的同步呼叫不經過這裡；WKWebView 沒有 `onJsBeforeUnload` 的問題 |
| `webview.dialog.answer` | guest → host | `id`、`req`、`handled`、`ok`、可省略的 `text` | |
| `webview.files` | host → guest | `id`、`req`、`multiple`、`directory`、`accept`（MIME 或副檔名）、`capture` | 只對 `options` 的 `files` 是 true 的 web view（iOS 18.4 起的 open panel）：`onShowFileChooser`。app 選的 `content:`、`file:` 由 provider 讀出，以 `webview.file` 分段送給 host，host 存成暫存檔交給頁面，web view 銷毀時刪除；回 false 時頁面得不到檔案，如 Android。其他 web view 顯示裝置自己的檔案選擇 |
| `webview.file` | guest → host | `id`、`req`、`index`、`name`、`mime`、`last`；body 是那個檔案的下一段（每段最多 256 KiB） | 檔名只取最後一段 |
| `webview.files.answer` | guest → host | `id`、`req`、`handled`、`count` | 之前送完的檔案交給頁面；`handled` 為 false 或沒有檔案時頁面得不到檔案 |
| `webview.permission` | host → guest | `id`、`req`、`origin`、`resources`（`video`、`audio`） | 頁面要相機或麥克風。裝置上 iDroid 的相機或麥克風選擇是「關」時 host 直接拒絕、不問任何人；app 覆寫 `onPermissionRequest` 時由它決定，允許的還要 app 自己有 `CAMERA`／`RECORD_AUDIO`，少一樣就是拒絕；沒覆寫時 app 有權限就由裝置詢問（`prompt`），否則拒絕。host 最多等 60 秒，沒回答就拒絕 |
| `webview.permission.answer` | guest → host | `id`、`req`、`decision`（`grant`、`deny`、`prompt`） | |
| `webview.geolocation` | host → guest | `id`、`req`、`origin` | 頁面要位置（iOS 27 起；之前裝置照舊自己詢問）：位置選擇是「關」時直接拒絕；app 沒有位置權限或 `setGeolocationEnabled(false)` 時拒絕；app 保留的決定（`GeolocationPermissions`，存在 app 自己的資料裡）直接回答；覆寫 `onGeolocationPermissionsShowPrompt` 的 app 回答（`retain` 時保留）；其他由裝置詢問。等待同上 |
| `webview.geolocation.answer` | guest → host | `id`、`req`、`decision` | |
| `webview.fullscreen` | host → guest | `id`、`shown` | 頁面的元素進入或離開全螢幕，WKWebView 自己蓋住整個裝置畫面顯示：`onShowCustomView` 得到一個黑色的佔位 view 與 `CustomViewCallback`，離開時 `onHideCustomView` |
| `webview.fullscreen.exit` | guest → host | `id` | `onCustomViewHidden`：結束全螢幕 |
| `webview.gone` | host → guest | `id`、`req` | 頁面的程序結束：覆寫 `onRenderProcessGone` 的 app 收到（`didCrash` 為 false，即系統結束的），回 false 時 app 的程序結束，如 Chromium；沒覆寫時 host 重新載入頁面 |
| `webview.gone.answer` | guest → host | `id`、`req`、`reload` | host 最多等 5 秒，沒回答就重新載入 |

#### 本機代理（`webview.proxy`）

雙方的 `caps` 都有 `webview.proxy` 時，client 覆寫了 `shouldInterceptRequest` 的 app，它的 web view 經 host 的本機代理載入，每個 http(s) 請求都問 app（`docs/webview.md`）。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `webview.intercept` | guest → host | `id`、`requests`、`resources` | WebView 的 client 有沒有覆寫 `shouldInterceptRequest`（`requests`）與 `onLoadResource`（`resources`）；app 換 client 而有變時送，host 重新連上時再送。`requests` 為 true 時，host 在處理下一則訊息之前讓這個 app（`uid`）的 data store 改經代理，直到 guest 離開 |
| `webview.request` | host → guest | 同上表；`url` 是 http: 或 https: 網址本身 | 經代理的請求：guest 只問 app 的 `shouldInterceptRequest`（`main` 表示主框架的文件，`headers` 不含 `Cookie`），以 `webview.response`、`webview.data`、`webview.end` 回答；沒有 `webview.response` 的 `webview.end` 表示 app 沒有回答，由 host 上網抓。host 等 30 秒，沒有回答就上網抓並送 `webview.cancel` |
| `webview.resource` | host → guest | `id`、`url` | 頁面經代理載入 `url`（`onLoadResource`），只給 `resources` 為 true 的 WebView |

代理連伺服器時 iOS 不信任的憑證也以 `webview.ssl` 問 app（`url` 是請求的網址），放行的照樣記到 `webview.ssl.clear` 為止。provider 對 `WebViewRelay` 的 `intercept` 呼叫：host 有 `webview.proxy` 時 relay 送出 `webview.intercept` 並回答 `proxy: true`，provider 之後的 `loadUrl` 直接載入 http(s) 網址；沒有時回答 null，provider 照舊改用 `guest-https:`。

### 文字轉語音（`speech`，版本 1）

`app.iemu.idroid.host` 的 `HostSpeech`（`TextToSpeechService`）是 Android 唯一的文字轉語音引擎，語音與合成都是裝置的 `AVSpeechSynthesizer`。音訊以 PCM 交給 Android 的 `SynthesisCallback`，所以 `speak()` 經 Android 自己的音訊播放，`synthesizeToFile()` 也寫得出檔案。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `speech.voices` | guest → host | `req` | 要裝置的語音清單，以 `speech.reply` 回應 |
| `speech.reply` | host → guest | `req`、`voices`：`id`（`AVSpeechSynthesisVoice.identifier`，也是 Android `Voice` 的名稱）、`name`、`lang`（BCP 47）、`quality`（Android 的 `Voice.QUALITY_*`：300、400、500） | 不含 novelty 語音與使用者的 Personal Voice。依偏好排序：一個語言或 locale 的第一個語音就是它的預設（裝置為這個語言選的語音在前，其次品質高的） |
| `speech.changed` | host → guest | | 裝置的語音變了（下載或刪除），guest 重新要清單 |
| `speech.speak` | guest → host | `id`、`rate`、`pitch`（Android 的值，100 是正常）、可省略的 `voice`（語音的 `id`）、`lang`（BCP 47）；body 是 UTF-8 的文字 | 合成一段話。host 依序以 `voice`、`lang` 的完整標籤、`lang` 的語言挑語音，都沒有時用裝置的預設語音；`rate` 以對數換成 `AVSpeechUtterance.rate`（0.5 是正常，每加倍加 0.25，限制在 0…1），`pitch` 換成 `pitchMultiplier`（限制在 0.5…2） |
| `speech.data` | host → guest | `id`、`hz`（取樣率，目前一律 24000）；body 是 16-bit little-endian 單聲道 PCM，一段最多 8 KiB | 依序送出的音訊 |
| `speech.ack` | guest → host | `id`、`bytes` | guest 已交給 Android 的位元組總數。host 送出而還沒確認的音訊最多 2 秒，其餘留在 host |
| `speech.done` | host → guest | `id`、可省略的 `error` | 音訊都送完了；有 `error` 是合成失敗 |
| `speech.stop` | guest → host | `id` | Android 停止這段話（`onStop`），或 guest 不再等：host 停止合成，之後不再送這個 `id` 的訊息 |

同時只合成一段話，新的 `speech.speak` 取代還沒合成完的那段。guest 把清單存在 device-protected storage，開機後 host 還沒連上也知道有哪些語言；每次連線與 `speech.changed` 時重新要。沒有提供 `speech` 的 host 或 host 斷線時，合成立刻失敗（`ERROR_SERVICE`）；host 10 秒內沒送來下一段時，guest 送 `speech.stop`，合成失敗（`ERROR_SYNTHESIS`）。

引擎的 activity（`SpeechDataActivity`）：`CHECK_TTS_DATA` 回 `CHECK_VOICE_DATA_PASS` 與清單裡每個 locale（ISO 639-2 加 3166 alpha-3，如 `eng-USA`；一個語音都沒有時回 `CHECK_VOICE_DATA_FAIL`），`GET_SAMPLE_TEXT` 回英文、中文、日文的範例句（其他語言回 `LANG_NOT_SUPPORTED`，呼叫者改用自己的），`INSTALL_TTS_DATA` 直接結束。

### 原生啟動器（`launcher`，版本 1）

Android 的主畫面是 iDroid 的 `app.iemu.idroid.launcher`（`IDroidLauncher`）時，主畫面與多工卡片由裝置原生繪製。App 不能用 vsock：主畫面綁定 `app.iemu.idroid.host` 的 `LauncherRelay`（signature 權限 `app.iemu.idroid.host.permission.LAUNCHER`），以 `Messenger` 往來，relay 把 `launcher.*` 原樣轉到這條通道。guest 的 `caps` 有 `launcher`、`launcher.info`（host 可以送 `launcher.info`）、`launcher.cards`（host 可以送 `launcher.cards`，guest 會送 `launcher.overview` 的 `back`）、`launcher.layout2`（主畫面收版本 2 的 `layout.json`）、`launcher.layout3`（主畫面收版本 3 的 `layout.json`：格子上的位置、Dock 與今天頁面；只跟 `launcher.layout2` 一起才算）、`launcher.library`（`apps.json` 的每個 app 帶 App 資料庫分類用的資料）、`launcher.search`（host 可以送 `launcher.search`）、`launcher.split`（host 可以送 `launcher.split`，guest 的 `launcher.tasks` 有 `split`）、`launcher.split.open`（host 可以送 `launcher.split.open`，guest 的 `launcher.bar` 有 `split`）、`launcher.bar`（guest 會送 `launcher.bar`，host 可以送 `launcher.mode` 與 `launcher.back`）、`launcher.desktop`（host 可以送 `launcher.mode` 的 `pc`、`launcher.panel` 與 `launcher.task` 的 `minimize`）、`launcher.panels`（主畫面已在最前面時，`launcher.cards` 的 `shown` 不再把它帶到前面，host 可以在主畫面的面板打開時送 `launcher.cards`）、`launcher.motion`（host 可以在 `launcher.open`、`launcher.task` 的 `front` 與 `launcher.home.go` 帶 `animate: false`）與 `launcher.slideover`（host 可以送 `launcher.slideover` 與 `launcher.bubble`，guest 會送 `launcher.bubbles`）。host 只在 guest 的 `hello` 列出某個 capability 時才用它：沒有 `launcher.layout2` 時 host 只送版本 1，不做資料夾、小工具與多頁。

- 主畫面 activity 的視窗透明、延伸到系統列與瀏海之下，整個由一個 display-layer 區域（固定 id 0xC000，在 WebView 的 0x10000 之下）填滿，host 在這裡畫原生主畫面；狀態列、通知欄、浮動視窗、對話框、鍵盤畫在它上面。host 開機完成後才連上，在那之前主畫面已經是這個區域；host 的 `hello` 沒有 `launcher`，或 20 秒內沒有 host 連上時，主畫面改顯示 Android 自己的 app 格子，最近使用鍵開 Android 自己的清單，guest 不送任何 `launcher.*`。
- 只有 Android 以它為 HOME 啟動時它才運作；HOME 換成別的 app（ROLE_HOME）時它送 `launcher.role` `false` 後全部停止，只留 SystemUI 為最近使用鍵綁的 `QUICKSTEP_SERVICE`。
- 大螢幕（最小寬度 600 dp 以上，SystemUI `Utilities.isLargeScreen`）上 SystemUI 不畫導覽列，留給最近使用元件的 taskbar（`NavigationBarControllerImpl`、`TaskbarDelegate`），像 Launcher3 那樣。SystemUI 綁定 `QUICKSTEP_SERVICE` 期間，主畫面在大螢幕上加上顯示器的導覽列視窗（`TYPE_NAVIGATION_BAR`，在底部提供 navigationBars、tappableElement、mandatorySystemGestures 與左右的 systemGestures insets）；host 說了模式（`launcher.mode`）之後，視窗透明、不收觸控，導覽列由 host 畫在 guest 畫面之上、收它的觸控（照 Android 設定選的三鍵或手勢橫條）；在那之前、host 斷線或主畫面停止時，視窗自己畫三個鍵。手機（小於 600 dp）的導覽列仍是 SystemUI 的。
- PC 模式（`launcher.mode` 的 `pc`，只有大螢幕）：App 是 WM Shell 的桌面視窗（Android 17 的 desktop windowing，freeform 視窗與 Android 自己的標題列；SystemUI 綁定時交給最近使用元件的 `IDesktopMode`），導覽列視窗的高度是 taskbar 的（`taskbar_frame_height`），由 host 畫成 taskbar。進入時在前景的 App 工作變成桌面視窗（`moveToDesktop`）；host 改說 `tablet` 或 `phone` 時，每個桌面視窗依序回到全螢幕（`moveToFullscreen`，前景的最後）；host 斷線時視窗維持原樣。PC 模式下 `launcher.open` 以桌面視窗開啟（`LauncherApps.getMainActivityLaunchIntent` 交給 `startLaunchIntentTransition`），`launcher.task` 的 `front` 把桌面視窗帶到前面並還原最小化（`showDesktopApp`）、把其他開著的工作變成桌面視窗（`moveToDesktop`），`minimize` 最小化桌面視窗（`minimizeDesktopApp`）；`setTaskListener` 的通知讓 `launcher.tasks` 重送。SystemUI 的狀態列與通知欄維持在上方，不改 SystemUI。
- Slide Over（`launcher.slideover`，只有大螢幕的 `tablet` 模式）：host 送 `launcher.slideover` 的 `enabled: true` 時，主畫面是 WM Shell 的 bubble bar（SystemUI 在 `ILauncherProxy.onInitialize` 交給最近使用元件的 `IBubbles`：`registerBubbleListener`、`setHasBubbleBar(true)`，像 Launcher3 的 taskbar）。App 的 bubble 是畫面左側或右側的面板，浮在全螢幕與分割畫面之上，窄而在直向與橫向都幾乎和畫面一樣高（寬 320 dp，短邊至少 1000 dp 的畫面 375 dp，四周留邊），下緣在導覽列之上留 12 dp 給 host 畫的橫條（`updateBubbleBarTopToScreenBottom`，每次 Shell 有變化、導覽列或畫面改變時都重送）；Shell 說展開時主畫面回 `showExpandedView`。面板展開時下面的 App 照常可用：面板外的觸控給下面的 App，焦點與鍵盤跟著觸控走；點下面的 App、開始拖放、有 App 開到或回到前面都不收起面板（主畫面與最近使用畫面到前面時照樣收起），內容可以在面板與下面的 App 之間拖放（frameworks/base 的 `config_bubbleBarSlideOver`，`IDroidFrameworkOverlay` 開啟）。`enabled: false`、模式不是 `tablet`、host 斷線或主畫面停止時取消（`setHasBubbleBar(false)`），bubble 回到 Shell 自己的浮動 bubble。
- 主畫面的檔案在它自己的 credential-encrypted 資料夾 `/data/data/app.iemu.idroid.launcher/files/launcher/`，host 經 instance 的 data 資料夾讀取（darwinfs）；guest 執行時 host 不寫入 /data，所有修改都是訊息，由主畫面驗證後寫入。檔名只用小寫 ASCII，每個檔案先寫暫存名（加 `.tmp`）、sync，再改名，然後送 `launcher.files`。使用者解鎖後才寫。
  - `apps.json`：`{"version": 1, "generation": …, "apps": [{"component": "pkg/cls", "label": …, "user": 0, "badge": 0, "icon": "…"}]}`，每個 profile 的 launcher activity，依名稱排序。`component` 是 `ComponentName.flattenToString()`；`badge` 是 `IDroidHost` 的通知監聽器照 Launcher3 的算法數的通知數；`icon` 是圖示檔的標記，圖示重畫才會變。
    - 有 `launcher.library` 時每個 app 另有：`version`（套件的 `longVersionCode`，0 到 2^53−1）、`installed`（`firstInstallTime`，毫秒）、可省略的 `category`（manifest 的 `ApplicationInfo.category`：`game`、`audio`、`video`、`image`、`social`、`news`、`maps`、`productivity`、`accessibility`）、可省略的 `handles`（套件的 activity，或媒體瀏覽服務，接得住哪些 intent，排序後的標記，最多 32 個：`browser`、`maps`、`music`、`video`、`camera`、`gallery`、`mail`、`messaging`、`phone`、`contacts`、`calendar`、`calculator`、`files`、`store`、`weather`、`fitness`、`settings`、`documents`、`alarm`），以及主畫面自己的使用者的 app 才有的 `used`（`UsageStatsManager` 的最後使用時間，取到分鐘，毫秒）與 `usage`（最近 14 天在前景的分鐘數）。使用情形在套件變動、與主畫面回到前景且距上次讀取超過 10 分鐘時重讀，有變才改寫 `apps.json`。host 不認得的標記與分類保留不用。
  - `icons/<component 的 UTF-8 SHA-256，小寫十六進位>.png`：LauncherApps 的圖示（adaptive icon 套系統遮罩），192×192，不加工作資料夾的標記。
  - `layout.json`：host 最後送來的 `launcher.layout`。沒有這個檔案就是空的主畫面。
    - 版本 1：`{"version": 1, "items": [{"component", "user"}], "hidden": [...]}`，一頁 app。
    - 版本 2：`{"version": 2, "pages": [[項目…], …], "hidden": [{"component", "user"}]}`。每頁的項目依序由左上一列一列排；項目是 `{"type": "app", "component", "user"}`、`{"type": "folder", "id", "name", "apps": [{"component", "user"}]}` 或 `{"type": "widget", "id", "kind", "span": [欄, 列]}`。`kind` 是 `clock`、`search`、`weather`（由 host 原生繪製）或 `android`（Android 的 AppWidget，加上 `provider` 與 `user`；沒有任何東西 host 它，host 只畫佔位）；不認得的 `kind` 保留不動。`id` 是 1–64 個 `A-Z a-z 0-9 _ -`，資料夾與小工具共用、不重複；`name` 最多 256 個 UTF-16 單位，空字串表示沒有名稱；`span` 每邊 1–12；主畫面最多 4000 個項目（資料夾裡的 app 也算），`hidden` 最多 4000 個。
    - 版本 3：`{"version": 3, "grid": [欄, 列], "pages": [[項目…], …], "dock": [項目…], "today": [小工具…], "hidden": [...]}`。`grid` 每邊 1–12，是寫入時那種螢幕的格子（手機 4×6、平板橫放 6×5）；頁面的項目同版本 2，另有 `at: [欄, 列]`，是項目左上那一格，項目（小工具連 `span`）要在格子裡、同一頁不能蓋到別的項目，空格就是空的；`dock` 最多 12 個 app 或資料夾；`today` 只有小工具，是今天頁面由上而下的順序。`id` 在頁面、Dock 與今天頁面裡都不重複，總共最多 4000 個項目。host 在格子不同的螢幕上依每一格由左上一列一列數的位置換到自己的格子，下次修改時寫回。
    - 頁面沒放也沒 `hidden` 的 app 接在最後一頁的最後（新安裝的 app；版本 3 是最後一頁最後一個項目之後的空格，放不下就是新的一頁）；`hidden` 的 app 不在主畫面上，只在 host 的 App 資料庫裡。
    - guest 有 `launcher.layout3` 而 host 讀到版本 1 或 2 的檔案時，host 照版本 2 在自己格子上的排法換成版本 3（每頁依序由左上排，一頁放不下的接到新的一頁，Dock 與今天頁面是空的），以 `launcher.layout` 送一次，由主畫面寫入。
  - `generation` 每次改寫都變大（毫秒時間，至少加一），開機之間也是。

| `t` | 方向 | 欄位 | 意義 |
|---|---|---|---|
| `launcher.role` | guest → host | `home` | iDroid 的主畫面是不是 HOME。每次 `hello` 後都送（沒有主畫面註冊時由 `IDroidHost` 依 HOME 解析到誰來送）；`false` 時 host 放掉原生啟動器 |
| `launcher.home` | guest → host | `visible`、`region`、`nav`（`buttons`、`gestures`；兩鍵模式算 `buttons`）、`gestureInset` | 主畫面 activity resumed 且顯示區域時 `visible` 為 true；`gestureInset` 是底部 mandatory system gesture inset 的像素（手勢模式是手勢區，按鍵模式是導覽列高度）。有變才送，`hello` 後重送；主畫面的程序死掉時 `IDroidHost` 代送 `visible: false` |
| `launcher.files` | guest → host | `changed`（`apps`、`icons`、`layout`）、`generation` | 檔案改寫了，host 重新讀取 |
| `launcher.tasks` | guest → host | `tasks`：`id`、可省略的 `component`、`label`、`user`、`split`、`running`、`visible`、`freeform`；`foreground` | 最近使用的工作（最新的在前，最多 32 個，不含主畫面），由 task stack listener 在有變時送，`hello` 後重送。`foreground` 是在最前面的工作，HOME 或清單外的工作在前面時是 `null`；Slide Over 面板裡的 App 不算，取面板下面的工作，焦點在兩者之間換手時重送。WM Shell 的分割畫面一起顯示的兩個工作互為對方的 `split`（各取 split screen listener 最後放進主、副兩個 stage 的那個工作；兩個都在清單裡才有）。PC 模式下每個工作都有 `running`（有 activity，開著）、`visible` 與 `freeform`（桌面視窗）；`running` 而 `freeform` 卻不 `visible` 是最小化的視窗 |
| `launcher.bubbles` | guest → host | `bubbles`：`key`、`package`、`user`、`label`、`app`；`selected`、`expanded`、`side`（`left`、`right`）、可省略的 `panel` | Slide Over 的 bubble，依 bubble bar 的順序（最近用的在前，最多 16 個，不含 Shell 暫時藏起的）；`app` 是 App 自己的 bubble（不是對話通知的）；`selected` 是選中的那個（沒有時 `null`）；`expanded` 是面板顯示中；`side` 是面板在哪一側；`panel` 是面板顯示時選中 bubble 的工作的範圍（`[left, top, right, bottom]`，像素），還不知道時省略。有變才送；不再是 bubble bar 時送一次空的 |
| `launcher.overview` | guest → host | `action`（`toggle`、`show`、`hide`、`back`） | 三鍵模式的最近使用鍵、Alt+Tab；手勢模式的卡片完全由 host 處理。卡片或面板開著時，或主畫面已經顯示時，Android 的 HOME（不帶卡片標記的 HOME intent）送 `hide`（全部關上；沒有東西可關時 host 回到第一頁），返回送 `back`（關掉卡片，回到開卡片前在最前面的工作；或關掉最上層的面板）；卡片開著時再按最近使用鍵（`toggle`）切到那個工作 |
| `launcher.bar` | guest → host | `sw`、`kind`（`none`、`buttons`、`gestures`、`taskbar`）、`shown`、`height`、`dark`、`ime`、`split`（`leftright`、`topbottom`） | `sw` 是 guest 的最小寬度（dp，顯示器實際大小除以密度），host 依它決定 `launcher.mode`。`kind` 是 host 要畫的導覽列：手機是 `none`，大螢幕依導覽模式；`shown` 是現在要畫（視窗在、host 說了模式、App 沒有以沉浸模式藏起導覽列）；`height` 是導覽列在底部佔的像素高度（手勢模式是橫條那一段）；`dark` 是在淺色 App 上用深色的鍵（SystemUI 的 `onNavButtonsDarkIntensityChanged`）；`ime` 是鍵盤開著（返回鍵收起鍵盤）；`split` 是 WM Shell 的分割畫面在畫面現在的方向把兩個 App 左右（`leftright`）還是上下（`topbottom`）排，照 `SplitScreenUtils.isLeftRightSplit` 由框架的 `config_leftRightSplitInPortrait`、最小寬度與方向決定（有 `launcher.split.open` 才有）。有變才送，`hello` 後重送 |
| `launcher.open` | host → guest | `component`、`user`、可省略的 `animate` | 開啟這個 launcher activity（只限主畫面 profile 裡的 launcher activity）；使用者解鎖前收到的等解鎖後開。`animate` 為 `false` 時 Android 不播自己的轉場（見下） |
| `launcher.info` | host → guest | `component`、`user` | 開啟 Android 設定裡這個 app 的資訊 |
| `launcher.task` | host → guest | `id`、`action`（`front`、`remove`、`minimize`）、可省略的 `animate` | 把工作帶到最前面，或移除它，PC 模式下最小化它的桌面視窗；只限上一次 `launcher.tasks` 列出的工作。`front` 的 `animate` 為 `false` 時 Android 不播自己的轉場 |
| `launcher.split` | host → guest | `first`、`second` | 以 WM Shell 的分割畫面（SystemUI 在 `ILauncherProxy.onInitialize` 交給最近使用元件的 `ISplitScreen`，`startTasks`）各半顯示兩個不同的工作，`first` 在左（或上）；只限上一次 `launcher.tasks` 列出的工作 |
| `launcher.split.open` | host → guest | `component`、`user`、`position`（`first`、`second`） | 以 WM Shell 的分割畫面（`ISplitScreen.startIntent`，`getMainActivityLaunchIntent` 的 PendingIntent）把這個 launcher activity 開在 `position` 那一側（`first` 是左或上，`second` 是右或下，依 `launcher.bar` 的 `split`）：前面是全螢幕的 App 時那個 App 移到另一側，分割畫面顯示中時換掉那一側的 App；App 已有背景工作時 Shell 用那個工作。SystemUI 沒交出分割畫面、PC 模式、前面不是 App（HOME 或主畫面自己）或沒有 launch intent 時，照 `launcher.open` 全螢幕開啟；`position` 不認得時也是。只限主畫面 profile 裡的 launcher activity；使用者解鎖前收到的等解鎖後做 |
| `launcher.home.go` | host → guest | 可省略的 `animate` | 回到 Android 的 HOME；`animate` 為 `false` 時 Android 不播自己的轉場 |
| `launcher.mode` | host → guest | `mode`（`phone`、`tablet`、`pc`） | host 依 `launcher.bar` 的 `sw` 決定：小於 600 是 `phone`，其他是 `tablet`，使用者在 host 選了 PC 模式而 guest 有 `launcher.desktop` 時是 `pc`；設定改變時立刻重送。大螢幕收到 `tablet` 或 `pc` 後導覽列由 host 畫 |
| `launcher.back` | host → guest | | Android 的返回（`ISystemUiProxy.onBackEvent`，SystemUI 送出返回鍵，或前景視窗的預測返回） |
| `launcher.panel` | host → guest | `panel`（`notifications`、`settings`） | 打開或關上 SystemUI 的通知或快速設定（`ISystemUiProxy.toggleNotificationPanel`、`toggleQuickSettingsPanel`），從畫面上方展開；Dual Shade 開著一邊時換到另一邊（`StatusBarManager.expandNotificationsPanel`、`expandSettingsPanel`） |
| `launcher.cards` | host → guest | `shown` | 卡片，或主畫面上的面板（App 資料庫的清單與資料夾、資料夾、小工具選單；guest 有 `launcher.panels` 時）打開或關上。打開時主畫面若不在最前面，以帶 `app.iemu.idroid.launcher.extra.CARDS` 的 HOME intent 回到最前面（像 Launcher3 的總覽），host 在送出前先擷取前景工作的畫面；之後 HOME 與返回作用在卡片或面板上 |
| `launcher.layout` | host → guest | body 是新的 `layout.json` | 主畫面驗證（最多 256 KiB；版本 1，有 `launcher.layout2` 時的版本 2，有 `launcher.layout3` 時的版本 3，格式如上）後照原樣寫入，再送 `launcher.files`；不合格就丟棄 |
| `launcher.appearance` | host → guest | `darkIcons` | 原生主畫面上狀態列（與導覽列）的圖示用深色 |
| `launcher.slideover` | host → guest | `enabled` | 平板模式是否用 Slide Over；host 在送 `launcher.mode` 之後送（`tablet` 時 `true`），模式改變時立刻重送 |
| `launcher.bubble` | host → guest | `action`（`show`、`collapse`、`drag`、`drop`、`dismiss`、`fullscreen`、`open`），依 action 加 `key`、`side`（`left`、`right`）或 `component` 與 `user` | `show` 顯示 `key` 或換成它（`showBubble`）；`collapse` 收起面板（`collapseBubbles`）；`drag` 拿起 `key` 的面板準備移動（`startBubbleDrag`，面板先收起），`drop` 把它放到 `side` 再顯示（`stopBubbleDrag`）；`dismiss` 關掉 `key` 與它的工作（`dragBubbleToDismiss`）；`fullscreen` 讓 `key` 的 App 全螢幕（`startBubbleDrag` 後 `moveDraggedBubbleToFullscreen`）；`open` 以 App bubble 在 Slide Over 開啟 launcher activity（`showAppBubble`，有 `side` 時在那一側；只限主畫面 profile 裡的 launcher activity，使用者解鎖後）。`key` 只限上一次 `launcher.bubbles` 列出的；主畫面不是 bubble bar 時丟棄 |
| `launcher.search` | host → guest | `query`（最多 1024 個 UTF-16 單位） | 用 Android 的 `ACTION_WEB_SEARCH`（`SearchManager.QUERY`）做網頁搜尋；沒有 app 接就只記 log。使用者解鎖前收到的等解鎖後做 |

手勢導覽時，從底部 `gestureInset` 開始的觸控由 host 先辨識（上滑回主畫面、上滑停住開卡片、橫滑切換工作；大螢幕上短滑先拉出主畫面的 Dock），Android 只收到結果（`launcher.home.go`、`launcher.task`）；返回手勢與三鍵導覽列仍是 SystemUI 的。三鍵導覽時，主畫面顯示期間底部 `gestureInset` 那一條的觸控都交給 guest 的導覽列，即使鍵與鍵之間的畫面是透明的。

App 從圖示放大開啟、縮回圖示關上、橫滑切換工作的動畫由 host 畫（原生），host 先蓋住 guest 的畫面，等 guest 顯示要求的畫面後才淡出。guest 有 `launcher.motion` 時，host 在自己畫動畫的 `launcher.open`、`launcher.task` 的 `front` 與 `launcher.home.go` 帶 `animate: false`：主畫面以沒有資源的自訂工作轉場（`ActivityOptions.makeCustomTaskAnimation(context, 0, 0, …)`）開啟 activity、帶工作到前面或回 HOME，WM Shell 就不播自己的轉場，畫面直接切換。沒有這個欄位或為 `true` 時照舊；PC 模式的桌面視窗不受影響。
