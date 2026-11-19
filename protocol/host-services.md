# 主機服務通道（host services）

guest 裡的 iDroid 主機服務（`org.idroid.host`，原始碼在 `overlay/packages/IDroidHost`）和 iOS 端的 app 之間的通道。剪貼簿、系統設定、分享這類要交給 iOS 處理的服務都走這條通道。

## 傳輸

- virtio-vsock stream，guest 監聽 **port 5557**。只有 host（CID 2）能連進來，Kernarium 的 vsock 裝置會拒絕所有由 guest 發起的連線，guest 端也會檢查對方的 CID。
- 同時只有一條連線。新的連線取代舊的，舊連線會被關掉。
- 連線斷了就是斷了，host 重新連線後重新打招呼。guest 不保留任何待送的訊息。

已使用的 port：5555 adbd、5556 動作感測器、5557 主機服務。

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
- host → guest：guest 直接設成 Android 的剪貼簿內容。什麼時候讀 iOS 的剪貼簿（以及因此跳出的貼上許可提示）由 host 決定。
- 文字上限 1 MiB。

### `config`（host → guest）

```json
{"t": "config", "night": true, "locales": "zh-Hant-TW,en-US", "fontScale": 1.0}
```

每個欄位都可省略，省略就是不改。guest 只在值不同時才套用，因為每次套用都會讓 Android 重建所有 activity。

- `night`：系統深色模式。
- `locales`：BCP 47 語言標籤，以逗號分隔，依偏好排序。
- `fontScale`：字體大小倍率，guest 會限制在 0.85 … 2.0。

### `share`（guest → host）

使用者在 Android 的分享選單選了「透過 iOS 分享」。

```json
{"t": "share", "text": "…", "subject": "…",
 "files": [{"name": "a.jpg", "mime": "image/jpeg", "size": 12345}]}
```

`text`、`subject`、`files` 都可省略。body 是 `files` 依序串接的內容，每個檔案的長度是它的 `size`。host 把它們交給 iOS 的分享面板。總大小上限 64 MiB。
