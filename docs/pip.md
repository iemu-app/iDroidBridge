# 子母畫面與影片圖層（方案 B）

目標：Android app 播的影片交給 iOS 直接顯示。前景時省掉 GPU 合成（像實體手機的 overlay 平面），背景時用 iOS 的子母畫面繼續播放。iOS 在背景一律拒絕 Metal，所以背景時影片這條路完全不能經過 GPU。

只有播影片才觸發：MediaSession 在播放、同一個 app 有硬體解碼串流、影片圖層夠大，而且 app 不是遊戲（`ApplicationInfo.CATEGORY_GAME` 或 `FLAG_IS_GAME`）。網頁影片由 WKWebView 自己的子母畫面處理，只需要背景音訊模式。

## 現在的路徑（已在程式碼確認）

```text
App MediaCodec（surface 模式）→ v4l2_codec2；buffer 來自 Surface 的 BufferQueue
  gralloc NV12/P010，usage VIDEO_DECODER|CPU_WRITE → minigbm virgl：一般 3D resource R（guest 記憶體頁，不是 blob）
→ QBUF(DMABUF) → virtio-video（device 31）→ host VideoToolbox → CVPixelBuffer
  → 複製進 R 的 guest 記憶體頁（runtime API 34 的回呼在複製前拿到 CVPixelBuffer）
← DQBUF → flushToHost：TRANSFER_TO_HOST + VIRTGPU_WAIT → host virglrenderer 上傳（GPU）
App releaseOutputBuffer → SurfaceFlinger latch → drm_hwcomposer：NV12 沒有 KMS framebuffer → CLIENT
→ SurfaceFlinger 用 GPU 取樣 R、合成 → atomic commit → Metal 繪製到 iOS 視窗
```

## 設計

### 認出影片圖層（guest drm_hwcomposer）

- 判斷：buffer usage 有 `VIDEO_DECODER`、格式是 NV12／P010（或解碼到 RGB 的格式），而且 SurfaceFlinger 要 DEVICE 合成。resource id 由 prime fd 經 `DRM_IOCTL_VIRTGPU_RESOURCE_INFO` 取得，依 slot 快取。
- 新合成類型 `kHostVideo`，比照 W1 的 sideband：不進平面規劃、client target 在那裡清成透明，經 `HostLayerChannel` 隨每幀送出。紀錄改為 v2（host 現在拒絕 `flags≠0`，所以要升 capset 版本）：多了 resource id、來源裁切、旋轉、dataspace、預期顯示時間。
- 會退回 GPU 合成的情況：圓角、非安全顯示器上的安全圖層、無效旋轉、顯示器不支援的 dataspace（例如 SDR 上的 HDR）。guest 端仍保留複製的那份畫面，所以退回是安全的。
- 能走這條路：SurfaceView + MediaCodec 硬解（ExoPlayer 預設、VLC 硬解）。不能：TextureView／SurfaceTexture／GL（ExoPlayer 的 texture_view、Flutter、React Native、360 度影片）、軟體解碼（AV1、VLC／ffmpeg 軟解）。

### 對上 host 的解碼畫面

- virtio-video 與 virtio-gpu 在同一個程序裡。GPU 裝置記下每個 resource 的第一個 backing 位址，影片裝置用 plane 0 的第一段位址當 key，建一個 `VideoPictureIndex`：位址 → {保留的 CVPixelBuffer、裁切、色彩、串流序號}。兩邊看到同一個位址是推論（UML 是直接 DMA），第一階段先驗證；不行就由 v4l2_codec2 經私有 control 報告 V4L2 index 對 R 的對應。
- 收到圖層清單時取快照並保留那張 CVPixelBuffer，guest 之後重用 R 也不影響顯示。保留的畫面占 VideoToolbox 的 pool（4K P010 約 25 MB），每個串流只留到最後顯示的序號。
- 複製還是要做：VideoToolbox 用自己的 IOSurface，不能直接解進 guest 記憶體；截圖、最近使用畫面與 GPU 退回都需要 guest 那份。改成延遲複製是最後的優化。
- 時序：host 端的時間戳是 bitstream id，不是顯示時間；API 34 的回呼在解碼時觸發，比顯示早一個佇列深度。所以由 guest 決定何時顯示（ExoPlayer 依音訊時鐘 release → SurfaceFlinger latch → composer commit → host 立刻顯示），影音同步與現在的合成路徑相同。

### 前景

- host：`submitDisplayLayers` v2 經 index 找到畫面；runtime API 35 把 {id、CVPixelBuffer、裁切、旋轉} 交給 app。前景經 `DisplayLayersHub::notify`，與區域同一個 Core Animation transaction；它在 `MetalPresentationState::draw` 裡，背景時不會跑，所以階段 4 要另一條在 GPU 執行緒的路。
- Andarium：`GuestLayer.regionView` 傳回 AVSampleBufferDisplayLayer 的 view（裁切用外框、旋轉用 affine transform）；`GuestMetalView.point(inside:)` 要讓影片區域的觸控留給 guest（WebView 區域則交給 iOS）。
- 影片是底層：控制列、字幕在它上面，照樣由 GPU 合成。release fence 用圖層清單送出時的 fence。
- 省下：SurfaceFlinger 合成影片的 GPU 工作與它取樣前的上傳。待測：只有影片在動時 client target 快取能否命中（命中就連 KMS commit 都省掉）；有區域時每幀 `waitUntilScheduled` 的成本。

### 背景（子母畫面）

- iOS 端：加 `audio` 背景模式；沿用 Kernarium 的 `GuestPictureInPicture.swift`（content source、自動從 inline 進入、anchor view、audio session），來源改成影片區域的 AVSampleBufferDisplayLayer；VideoToolbox 的畫面本來就是 IOSurface，可直接做成 CMSampleBuffer。`PauseController` 加子母畫面分支：寫回儲存、不暫停 guest，在 iOS 收回 GPU 前（最早約 2.7 秒）進入下面的模式。
- guest「只有影片」模式（IDroidHost 設系統屬性，composer `onRefresh`）：composer 把影片回報為 `kHostVideo`、其他圖層一律 `kDeviceOccluded`（丟掉），不用 client target、不做 KMS commit，present fence 是圖層清單的 fence。SurfaceFlinger 就完全不用 GPU。
- 其他用 GPU 的程式（app、SystemUI、桌面的 hwui RenderThread）背景時會卡住，連帶 UI 執行緒在下一次繪製時卡住，SystemUI 每分鐘的時鐘更新可能 ANR，影片 app 主執行緒上的 MediaSession 回呼也會停（ExoPlayer 播放執行緒與 AudioTrack 不受影響）。解法：frameworks/base patch 在每個程序切換 hwui 的全域開關（`HardwareRenderer.setDrawingEnabled`），回前景時強制整個重畫。
- host 的 GPU 閘門加「停泊」狀態：renderer 請求照順序存起來、回前景再執行；圖層清單（只是登記）照常處理；影片的 `TRANSFER_TO_HOST` 直接完成（或 v4l2_codec2 收到 control 就跳過 flush）；圖層 fence 要有自己的 fence context（`CONTEXT_PARAM_NUM_RINGS` + `EXECBUFFER_RING_IDX`），因為同一個 context 的 fence 會一起被 signal。
- 修正先前的方案 A：「GPU 工作直接回報完成、不執行」不可行。Venus 的工作在 ring 裡由 `vkr_ring_thread` 執行，要在 virglrenderer 裡模擬 fence、semaphore 與回饋，Zink 建立 resource 時也可能送出工作。上面「停泊 + 關閉繪圖」才是背景的做法。
- 不預設讓 Android app 進入它自己的子母畫面：圓角會強制 GPU 合成，縮小動畫需要 app 在 iOS 收回 GPU 時重畫，支援的 app 也少。app 維持全螢幕播放、只是不畫。

### MediaSession

- IDroidHost 是 platform 簽章的 privileged app，而 `NotificationBridge` 是開機就被授權的通知監聽者，所以 `getActiveSessions(NotificationBridge)` 可用（或在 privapp 允許清單加 `MEDIA_CONTENT_CONTROL`）。取前景 task 的 app 中正在播放的 session（`getFocusedRootTaskInfo` 需要 `MANAGE_ACTIVITY_TASKS`）。
- 新的 host services 訊息 `media`：狀態、位置、長度、可用動作、標題與封面送給 iOS；播放、暫停、跳轉、上一首／下一首送回來。iOS 端接子母畫面的控制鈕與 Now Playing／鎖定畫面。

## 階段

| 階段 | 內容 | 測試 |
|---|---|---|
| 1 影子辨識 ✅ Mac | composer 依 slot 取 usage 與 resource id，送 v2 紀錄但標成 shadow；host 記 backing 位址、建 `VideoPictureIndex`，記錄命中率 | index 與 v2 解析的單元測試；Mac 啟動器。先確認 Simulator 有沒有 VideoToolbox 硬解（沒有就不會建影片裝置） |
| 2 前景 host 影片圖層 ✅ Mac | `kHostVideo`、release fence、runtime API 35、Andarium 的 AVSampleBufferDisplayLayer 區域、觸控路由 | Mac 與 Simulator 看正確性（CPU 路徑也帶圖層清單）；實機看順暢度與 transaction 成本 |
| 3 Media ✅ Mac | IDroidHost `media` 服務、子母畫面 delegate、Now Playing | Simulator |
| 4 背景子母畫面 ✅ Mac | 背景音訊模式、`PauseController` 分支、guest 只有影片模式（composer、hwui 開關、v4l2 跳過 flush）、host 停泊閘門與 fence context | 閘門邏輯可在 Mac 強制觸發；iOS 收回 GPU 只能在實機測 |
| 5 優化 | 延遲複製（需要時才從 index 補到 guest）、P010 PQ／HLG 直接送顯示層、顯示時間對應 | 實機 |

### 階段 1 guest 送什麼（Kernarium route p0017）

- channel 打開時讀一次 capset 24（`GET_CAPS`，`cap_set_ver` 0，`{version, maximumLayers}`）。version ≥ 2 才送 v2，否則照舊送 v1（只有 sideband 區域）。
- v2：`{0x324c444b "KDL2", scanout, count}`，再 `count` 筆各 14 個 u32：v1 的 8 個字（id、x、y、寬、高、z、alpha 0..65535、flags），接著 resource id、來源裁切（buffer 像素；x、y 取 floor，寬、高四捨五入）、transform（1 水平翻轉、2 垂直翻轉、4 旋轉 90°）。
- flags：bit 0 影片、bit 1 shadow，影片紀錄兩個都設。sideband 區域在前（flags 0、後 6 個字為 0），影片依 z 在後；一次最多 16 筆（host 的 `maximumLayers` 較小時用它），多的丟掉。
- 影片圖層：合成類型不是 sideband／純色、buffer 是 NV12 或 P010、gralloc usage 有 `VIDEO_DECODER`（解碼器配的 buffer）、有 prime fd、顯示框不空。usage 由 mapper 的 metadata 帶進 buffer 資訊。相機的畫面也是 NV12（例如 SurfaceView 裡的預覽），但 usage 沒有 `VIDEO_DECODER`，host 也沒有它的畫面，所以一律留給 guest 合成。id 是 `0x80000000 | (layer id & 0x7fffffff)`。
- resource id：在 channel 自己的 render node 上 `drmPrimeFDToHandle` → `RESOURCE_INFO` → 立刻 `GEM_CLOSE`（不碰 composer 的 KMS fd），依 dma-buf 的 inode 快取（最多 64 筆）；匯入失敗就略過那層。每次匯入與關閉，kernel 也會對 channel 的 context 送 `CTX_ATTACH_RESOURCE`／`CTX_DETACH_RESOURCE`，host 應該當成 no-op（現在回 `errorInvalidContext`，guest kernel 會記限速的錯誤）。
- 顯示方式完全不變。影片播放時 buffer 輪替，清單幾乎每幀都變，「沒變就不送」很少命中。

## 階段 1 結果（r27，Mac 啟動器，2026-11-21）

DeviceChecker 的「影片播放」（H.264 1280x720 到 SurfaceView，6 秒，186／186 幀顯示，31 fps）：host 收到 178 筆影子影片圖層，176 筆以 backing 位址對到解碼器剛寫進的畫面（98.9%），每筆都帶對的串流、序號、尺寸與格式；2 筆未命中都在播放結束那一刻（解碼串流已關、索引已清，但畫面還留著最後一張），階段 2 在這種情況改回 GPU 合成即可。兩個裝置看到同一個 guest 實體位址的推論成立，不需要 v4l2_codec2 的私有 control。

## 階段 2 做法（Kernarium route p0017、runtime API 35）

- guest：host 的 capset 24 是版本 3 時，SurfaceFlinger 要 DEVICE 合成、buffer 是解碼器寫的 NV12／P010（同階段 1 的判斷，看 usage）、有 prime fd、已知 resource id、顯示框不空的圖層成為 `kHostVideo`：比照 sideband 規劃（不占平面、不進 client 合成），client target 在那裡清成透明，回報給 SurfaceFlinger 的仍是 DEVICE；紀錄只設影片 flag。版本 2 的 host 照舊收到影子紀錄，SurfaceFlinger 要 CLIENT 的圖層（圓角、陰影）也留給 guest 合成。
- host：Andarium 開機時設 `host_video_layers`，picture index 就標成「host 顯示」，capset 回報版本 3，解碼器保留每張畫面的 CVPixelBuffer。每個串流只留最近 6 張的 CVPixelBuffer，顯示了某一張就放掉更早的。圖層清單整份驗證過才查 index，所以被拒的清單不會改變任何東西；查不到畫面時沿用該圖層上一張，清單不再列它或裝置重設時才放掉。
- Andarium：每個影片圖層一個 `GuestVideoView`：AVSampleBufferDisplayLayer 放在裁切用的外框裡，用 frame 對準來源裁切（以 buffer 的 clean aperture 為準），先翻轉再旋轉 90°，每張新畫面以「立即顯示」送進去；和區域一起依 z 排在 Metal 畫面下方，觸控仍歸 guest。
- release fence：host 顯示的是解碼器自己的 CVPixelBuffer，不是 guest 的 buffer，所以影片 buffer 下一幀就能交還，不需要等 host。

## 階段 4 做法（route p0007、p0017、p0018，runtime API 36）

- 背景的 GPU 不用「停泊」：iOS 拒絕背景 Metal，host 照舊 hold 所有 GPU 請求，改成讓 guest 在 hold 期間完全不碰 GPU。
- 時序（`PauseController`）：子母畫面可能開始時（有在播放的 host 影片圖層，iOS 說 possible），Andarium 離開前景時先 hold 顯示、300 毫秒後才 hold GPU，讓 composer 與解碼器在 GPU 被 hold 前看到；回前景時先放 GPU 再放顯示。子母畫面沒開（使用者關了自動子母畫面）或在背景被關掉，guest 照舊暫停。
- hold 顯示：runtime 連到 composer 的 vsock 5564（2026-11-27 起；原本是 5560，和上游的簡訊服務撞號）。連線期間 composer 只留 host 顯示的影片，其餘圖層一律 device occluded（SurfaceFlinger 的 CLIENT 要求也一樣，SurfaceFlinger 只記錄、不阻止），不做 KMS commit、present fence 為空，紀錄改從連線送；它設 `vendor.idroid.display_held`，V4L2 解碼器就不 flush 到 GPU。vsync 由 guest kernel 的 vblank 計時器產生，不需要 commit。host 從 picture index 依 GPU 裝置記下的 backing 位址找畫面，交給 Andarium 的影片 view，子母畫面顯示的就是它。
- guest 的程序停止繪圖：host services `pip` → `sys.idroid.drawing` → 每個程序的 `ActivityThread` 呼叫 `HardwareRenderer.setDrawingEnabled`，恢復時重畫每個視窗。直接用 GL 或 Vulkan 的 app（TextureView、遊戲）不在此列，背景時照樣會停。
- 控制：子母畫面的播放、暫停、跳轉交給 `GuestNowPlaying`，也就是 media session 的 transport controls。

## 階段 2 結果（r36，Mac 上的 Andarium，2026-11-22）

DeviceChecker 的「影片播放」：composer 讀到 capset 版本 3，SurfaceView 的影片圖層是 DEVICE 合成且清掉 client target，188／188 幀顯示。Andarium 的影片 view 位置與 guest 的 SurfaceView 一致（1330×748，16:9），讀回它正在顯示的 CVPixelBuffer（1280×720），中央 Y=92，就是範例的藍色。舊的 composer（r35）配新的 host 照樣送影子紀錄，播放不受影響。

## 階段 3 結果（r39，Mac 上的 Andarium，2026-11-22）

測試播放器（`app.iemu.idroid.nowtest`，記下收到的每個控制）播放時，Andarium 的正在播放顯示它的標題、演出者、長度與封面；從 iOS 送的暫停、跳到 42 秒、播放、下一首、停止都經由 media session 回到播放器，再以新狀態回報（`NowPlayingGuestTests`）。IDroidHost 要有通知監聽權限才拿得到 active session：`config_defaultListenerAccessPackages` 只在通知設定第一次建立時套用，所以全新的資料會有，早於 NotificationBridge 的舊資料沒有。r40 起 IDroidHost 連上 host 時自己取得權限（這不算使用者的選擇：使用者自己關掉的權限，framework 不讓它再打開）；r41 起 media session 服務拒絕時（沒有權限，`Missing permission to control media`）會再試，listener 連上時也再試，所以使用者重新打開權限後正在播放就恢復。

## 階段 4 結果（r39，Mac 上的 Andarium，2026-11-22）

Mac 不會收回 GPU，所以測試直接呼叫 `PauseController` 的背景邊（先 hold 顯示、300 毫秒後 hold GPU）與前景邊，DeviceChecker 播範例影片（`HeldDisplayTests`）：

- runtime 連上 composer 的 hold 埠 後約 60–70 毫秒 composer 進入 hold，放開後約 60–80 毫秒恢復；guest 的 app 停止繪圖（`sys.idroid.drawing` 0，放開後 1）。
- hold 期間 DeviceChecker 播完 6 秒，每一幀都顯示，約 24–25 fps（GPU 沒 hold 時 31 fps）；iOS 的影片 view 跟著 composer 的串流更新（3 秒內 15 張不同的畫面）。
- 找到並修好的：r38 的 runtime 包還連到 vibrator 的 5559（埠號改成 5560 之後沒重新打包）；activity manager 把「重讀屬性」轉給每個程序時，system_server 自己的 `ApplicationThread` 在同一個程序裡被呼叫，看到的是 IDroidHost 而拒絕，例外結束了迴圈，排在後面的程序收不到開關（route p0007 改成以 system 身分轉發）；hold 時 composer 立刻歸還 buffer，解碼器跑得更前面，composer 指名的畫面已經放掉影像（每個 stream 最新 16 張保留影像，直到顯示越過它）。
- 已知限制：hold 期間解碼器停止（stop）要釋放 buffer，會等 GPU 放開才完成，所以影片結束或切換時，下一段要等回到前景；`vendor.idroid.display_held` 只有解碼器讀得到，測試看 composer 的 log。
- iOS 實際收回 GPU 之後的行為只能在實機看 DeviceChecker「子母畫面」。

## 風險與不可行的條件

- 停泊／重播的順序：背景時建立、又被允許執行的請求若依賴被停泊的請求，順序會錯。
- `vhost_user_server` 在有延遲中的請求時收到 `SET_VRING_*` 會丟例外，停泊期間的 quiesce／hibernate 要檢查。
- 邊界時刻還醒著的 Venus ring 會繼續執行，風險與現在的 hold 相同。
- 走不了這條路的來源（TextureView、軟解、非 hwui 的 GPU app）背景時照樣會停。
- 保留的 CVPixelBuffer 可能碰到記憶體上限（jetsam）。
- 不可行的情況：若無法阻止 guest 送出 renderer 工作、停泊又證明不安全，背景影片會停（退路：圖層清單改走閘門不擋的通道，例如 composer 的 vsock）。若 SurfaceFlinger 對合成類型的覆寫在某些路徑不生效，前景部分仍然可用。
- 尚未確認：SurfaceFlinger 的 RenderEngine 後端（由 flag 決定）、兩個裝置是否看到同一個位址、client composition 快取是否命中、Simulator 是否有 VideoToolbox 硬解；Andarium 目前還沒有任何程式使用 `set_video_frames_callback`。
