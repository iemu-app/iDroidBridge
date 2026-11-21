# host 層級 AoT

把系統映像裡的 guest 原生程式碼（ARM64 ELF 與 boot image 的 oat）在 Mac 上預先翻譯成 iOS 原生碼，連同 app 一起簽章；執行時遇到這些程式碼就跑翻譯好的版本，其他照舊走 gadget。App Store 版本不能在執行時產生可執行的程式碼，所以這是唯一能讓系統程式碼脫離 gadget 的方法。1.0 範圍（2026-11-21 定案）。

## 現在的成本（已量測）

- Mac 啟動器、gadget、Settings 捲動：每幀 guest 程式碼約 17.7 ms host CPU；忙碌的 CPU 裡 guest user 程式碼（gadget）占 68%、翻譯與 MMU 記帳 9%、guest kernel 7%、host GPU 6%、其他 host 10%。
- RenderThread 每幀（skiavk 之前）：Skia（libhwui）63%、Mesa 16%、libc 8%；Java（nterp、boot oat）很少，所以 dex 的 `speed` 編譯幫助不大。
- 同一個長時間的程序，JIT 比 gadget 快 1.8 倍（md5：gadget 約原生的 14%，JIT 約 25%）。Android UI 上 JIT 反而慢：每個程序都要重新翻譯，快取一直被清掉。
- 推論：用 JIT 的程式碼品質做 AoT，每幀 CPU 最多省約 1.5 倍。上限來自軟體 MMU：每次記憶體存取都要查 TLB。

## 參考：Twoyi 的 iOS 版

官網寫的：iOS 15 以上、Android 13、只能側載；沒有 JIT；系統程式碼在建置 Twoyi 時翻譯成原生 ARM64；沒有 Linux kernel，由自己的 runtime 提供 Android 需要的 kernel 介面；約 3 秒進桌面；支援大部分 64 位元 app，不支援 32 位元。iOS 版不開源。

推論（官網沒寫）：使用者安裝的 app 的原生程式碼只能直譯；zygote 的 fork 不接 exec，代表每個 Android 程序有自己的位址視窗；3 秒開機代表翻譯後的程式碼大概直接存取記憶體，不經軟體 MMU。

## 兩條路

| | A：軟體 MMU 的 AoT 層 | B：直接存取記憶體 |
|---|---|---|
| 記憶體存取 | 和 JIT 一樣查軟體 TLB | 每個位址空間一個 host 視窗，存取是「視窗基底＋位址」一道指令，缺頁由 host 的例外轉成 guest 的 page fault |
| 預期 | 每幀 CPU 約省 1.5 倍 | 接近原生（LFI 式的成本約 6–7%） |
| 前提 | 現在的 UML 與 gadget runtime 就能做 | host 頁是 16 KiB：guest 也要 16 KiB 頁（Kernarium 曾有 16 KiB 設定檔，G281 拿掉），或 4 KiB 對不齊的映射退回軟體 MMU；同時有多個 vCPU 跑不同程序，每個位址空間要有自己的視窗，iOS 的位址空間（extended virtual addressing）放得下幾個要量 |
| 時機 | 1.0 | 和自有 kernel 一起設計 |

兩條路共用：離線翻譯器、翻譯包的格式、執行時的查找、與 gadget 的交接。所以先做 A，B 換掉的是記憶體存取的 lowering 與缺頁處理。

## A 的設計

### 翻譯

- 從 JIT 的編譯器出發（`darwin/cpu/arm64/jit/`）。它的共用翻譯層已經是「以 guest 指令字為身分、可重定位的模板」，但以 guest PC 為 key、程式碼裡有 PC 的常數；guest 的 ASLR 每次開機都會移動映像。AoT 要一個與位置無關的模式：PC 相關的值（分支目標、BL 的返回位址、ADR／ADRP、literal）由區塊入口的 PC 暫存器加上常數算出。
- 輸出組合語言或物件檔，Mac 的 linker 連成翻譯包（framework），一起簽章。呼叫 runtime 的 helper 經由符號重定位；鏈結用資料裡的表（`ldr`＋`br`），程式碼本身不改。
- 範圍：先翻譯熱點，再看覆蓋率決定是否整個 `.text`。熱點清單來自 guest sampler（`DARWIN_UML_GUEST_SAMPLES`）在 Mac 上跑的典型操作：開機、桌面、設定、捲動、WebView、DuckDuckGo。

### 執行

- 查找以內容為準：一個 guest 實體頁第一次被執行時算雜湊，對到翻譯包的頁表就記下來，區塊再以指令字逐一驗證（和共用翻譯層一樣，不會過期）。同一份函式庫在每個程序裡是同一個實體頁，所以每頁只查一次。
- gadget 的 executor 在查區塊時先問 AoT 層；命中就以 CpuState 交接、跑原生區塊，回到 executor 的事件與 JIT 相同；沒命中照舊建 gadget 串流。兩個引擎在區塊邊界交接，語意要與 A64 指令語料一致（現在兩個引擎都已經各自對齊它）。
- 使用者安裝的 app 不在翻譯包裡，照舊走 gadget。

### App Store

- 翻譯包是 app 裡簽好章的程式碼，不在執行時產生或修改可執行記憶體，也沒有 JIT 的 `brk`。`check-app-store-bundle.py` 要分清楚翻譯包和被禁止的 JIT 符號。
- 翻譯包跟著 release 走：系統映像換了就要重新翻譯，納入 release 的驗收（和 kernel、系統映像一樣檢查是否對得上）。

## 階段

| 階段 | 內容 | 測試 |
|---|---|---|
| 0 熱點 | guest sampler 收集典型操作的區塊；算前 N KiB 程式碼占的執行比例；決定要翻譯的函式庫 | Mac 啟動器 |
| 1 位置無關 | JIT 編譯器加位置無關模式，在 Mac 的 JIT 引擎上跑，量它比一般 JIT 慢多少 | A64 語料、LTP、Android 量測 |
| 2 翻譯包 | 離線翻譯器、翻譯包格式、Mac 上 gadget＋翻譯包的執行 | 語料編成測試用翻譯包；Settings 捲動、冷啟動 |
| 3 App Store 版 | App Store runtime 接上翻譯包、bundle 檢查、release 驗收 | Simulator、實機（裝置檢測的 CPU 與畫面繪製） |
| 4 擴大 | 依量測加進 boot oat 與更多函式庫 | 實機 |
| 5 B 的評估 | 16 KiB 頁、每個位址空間的視窗、缺頁處理；和自有 kernel 的設計一起 | Mac 原型 |
