# host 層級 AoT

把系統映像裡的 guest 原生程式碼（ARM64 ELF 與 boot image 的 oat）在 Mac 上預先翻譯成 iOS 原生碼，連同 app 一起簽章；執行時遇到這些程式碼就跑翻譯好的版本，其他照舊走 gadget。App Store 版本不能在執行時產生可執行的程式碼，所以這是唯一能讓系統程式碼脫離 gadget 的方法。原本列入 1.0（2026-11-21）；階段 2 量到它在 Mac 上不比 gadget 快，所以 1.0 不帶翻譯包，加速改到 1.1（見階段 2 結果）。

## 現在的成本（已量測）

- Mac 啟動器、gadget、Settings 捲動：每幀 guest 程式碼約 17.7 ms host CPU；忙碌的 CPU 裡 guest user 程式碼（gadget）占 68%、翻譯與 MMU 記帳 9%、guest kernel 7%、host GPU 6%、其他 host 10%。
- RenderThread 每幀（skiavk 之前）：Skia（libhwui）63%、Mesa 16%、libc 8%；Java（nterp、boot oat）很少，所以 dex 的 `speed` 編譯幫助不大。
- 同一個長時間的程序，JIT 比 gadget 快 1.8 倍（md5：gadget 約原生的 14%，JIT 約 25%）。Android UI 上 JIT 反而慢：每個程序都要重新翻譯，快取一直被清掉。
- 推論：用 JIT 的程式碼品質做 AoT，每幀 CPU 最多省約 1.5 倍。上限來自軟體 MMU：每次記憶體存取都要查 TLB。

## 參考：Twoyi 的 iOS 版（1.2.0，靜態分析）

官網：iOS 15 以上、Android 13、側載；沒有 JIT；系統程式碼在建置時翻譯成原生 ARM64；沒有 Linux kernel，由自己的 runtime 提供 kernel 介面；約 3 秒進桌面。IPA 不開源，以下是看檔案結構、區段大小、符號名稱與一段反組譯得到的，沒有執行它。

- 一個 469 MB 的 Mach-O：`__text` 401 MB（翻譯後的程式碼加 runtime 與圖形堆疊），`__DATA_CONST,__neo_aot` 61 MB 是翻譯的對照資料；系統映像是 1.1 GB 的 EROFS。沒有 increased-memory-limit 或 extended-virtual-addressing。
- 翻譯 247 個 guest 模組、2866 個單元（以模組內的位移分段；單元之間有大段空白，例如 surfaceflinger 有一段 3.3 MiB 沒有任何單元，所以只翻譯實際會執行到的區段，不是整個 `.text`）：除了 libart、libhwui、linker、libc、surfaceflinger、ANGLE、它自己的 guest Vulkan 驅動，還有 ART 預先編譯的 oat：boot image（`boot`、`boot_framework` 是最大的兩塊）、system_server（`services`）、SystemUI。dex2oat 本身也翻譯了。
- 程式碼品質：guest 暫存器直接放在 host 暫存器；**每次記憶體存取仍查軟體 TLB**，內嵌約 9 道指令（頁號低 12 位元索引 4096 筆、4 KiB 頁、去掉 top byte、比對後加上 host 偏移，沒中跳到慢速路徑）；位置無關：PC 相關的值是堆疊上存的模組基底加常數；一個暫存器累計執行的指令數。
- 沒翻譯到的程式碼（使用者安裝的 app、裝置上 dex2oat 產生的 oat）由直譯器執行（`neo::isa` 解碼、逐字執行）。
- runtime `neo` 自己實作 Linux 介面：程序、訊號、futex、epoll、inotify、unix／inet socket、EROFS、檔案鎖；記憶體全在軟體頁表裡，fork 是複製頁表加 copy-on-write，所以 zygote 不需要 host 的位址視窗。模組靠檔案對應的映射認出來，再比對程式碼內容。
- 圖形：guest 的 ANGLE（GLES 轉 Vulkan）加 gfxstream 協定的 Vulkan 驅動，host 端是 gfxstream 的 renderer（只有 Vulkan）轉 MoltenVK。rootfs 不帶 SELinux 標籤。

結論：它走的是下面的 A，快在「系統實際會跑到的程式碼（含 oat）都翻譯」與「沒有 guest kernel」，不是直接存取記憶體。

## 兩條路

| | A：軟體 MMU 的 AoT 層 | B：直接存取記憶體 |
|---|---|---|
| 記憶體存取 | 和 JIT 一樣查軟體 TLB | 每個位址空間一個 host 視窗，存取是「視窗基底＋位址」一道指令，缺頁由 host 的例外轉成 guest 的 page fault |
| 預期 | 每幀 CPU 約省 1.5 倍 | 接近原生（LFI 式的成本約 6–7%） |
| 前提 | 現在的 UML 與 gadget runtime 就能做 | host 頁是 16 KiB：guest 也要 16 KiB 頁（Kernarium 曾有 16 KiB 設定檔，G281 拿掉），或 4 KiB 對不齊的映射退回軟體 MMU；同時有多個 vCPU 跑不同程序，每個位址空間要有自己的視窗，iOS 的位址空間（extended virtual addressing）放得下幾個要量 |
| 時機 | 1.0 | 和自有 kernel 一起設計 |

兩條路共用：離線翻譯器、翻譯包的格式、執行時的查找、與 gadget 的交接。所以先做 A，B 換掉的是記憶體存取的 lowering 與缺頁處理。Twoyi 證明 A 加上整個系統的翻譯就夠讓 Android 流暢，B 只在量測顯示 TLB 是瓶頸時才值得做。

## A 的設計

### 翻譯

- 從 JIT 的編譯器出發（`darwin/cpu/arm64/jit/`）。它的共用翻譯層已經是「以 guest 指令字為身分、可重定位的模板」，但以 guest PC 為 key、程式碼裡有 PC 的常數；guest 的 ASLR 每次開機都會移動映像。AoT 要一個與位置無關的模式：PC 相關的值（分支目標、BL 的返回位址、ADR／ADRP、literal）由區塊入口的 PC 暫存器加上常數算出。
- 輸出組合語言或物件檔，Mac 的 linker 連成翻譯包（framework），一起簽章。呼叫 runtime 的 helper 經由符號重定位；鏈結用資料裡的表（`ldr`＋`br`），程式碼本身不改。
- 範圍：系統映像裡實際會執行到的程式碼，ELF 與 ART 的 oat（boot image、system_server、SystemUI 與預載 app 的編譯結果）都算，以覆蓋率決定，像 Twoyi 一樣；沒翻譯到的照舊走 gadget。覆蓋率來自 gadget 引擎記下的每個區塊（模組與位移），在 Mac 上跑開機、桌面、設定、捲動、WebView、預載 app 與裝置檢測，取聯集。
- 不翻譯整個 `.text`：r33 的映像有 631 MiB 的 ARM64 程式碼（函式庫 298、執行檔 70、oat 263，其中 microG、DuckDuckGo、SystemUI 的 `speed` 編譯就占 187），大部分從不執行；翻譯後約放大 4–7 倍（每次記憶體存取內嵌約 9 道指令，加上慢速路徑），全部翻譯會超過 App Store 整個 app 4 GB 的上限。
- 尺寸：App Store 限制每個 Mach-O 的 `__TEXT` 500 MB、整個 app 解壓後 4 GB（系統映像已占約 1.3 GB），翻譯包超過 500 MB 就拆成數個 framework。共用慢速路徑可以把放大倍數往 4 壓。大型預載 app 改用 `speed-profile` 編譯，沒編到的方法由 nterp 執行（nterp 本身會被翻譯）。

### 執行

- 查找以內容為準：一個 guest 實體頁第一次被執行時算雜湊，對到翻譯包的頁表就記下來，區塊再以指令字逐一驗證（和共用翻譯層一樣，不會過期）。同一份函式庫在每個程序裡是同一個實體頁，所以每頁只查一次。若 guest kernel 能告訴 host 一段映射對應哪個檔案（自有 kernel 一定能），改用模組身分加位移，就不用雜湊。
- gadget 的 executor 在查區塊時先問 AoT 層；命中就以 CpuState 交接、跑原生區塊，回到 executor 的事件與 JIT 相同；沒命中照舊建 gadget 串流。兩個引擎在區塊邊界交接，語意要與 A64 指令語料一致（現在兩個引擎都已經各自對齊它）。
- 使用者安裝的 app 不在翻譯包裡，照舊走 gadget。

### App Store

- 翻譯包是 app 裡簽好章的程式碼，不在執行時產生或修改可執行記憶體，也沒有 JIT 的 `brk`。`check-app-store-bundle.py` 要分清楚翻譯包和被禁止的 JIT 符號。
- 翻譯包跟著 release 走：系統映像換了就要重新翻譯，納入 release 的驗收（和 kernel、系統映像一樣檢查是否對得上）。

## 階段 0 結果（r33，Mac 啟動器，2026-11-21）

覆蓋率記錄（Kernarium `DARWIN_UML_GUEST_COVERAGE`，`tests/perf/locate_guest_coverage.py`），約 10 分鐘的典型操作：開機、桌面與 app 清單、通知欄、設定與 11 個子頁、檔案、DuckDuckGo 首次執行與開網頁、microG、裝置檢測的自動項目、最近使用、旋轉、安裝 APK、分享選單。

- 123 萬個不同的區塊、754 萬個位置；93% 歸到映像裡的檔案。其餘 18.5 MiB 是執行期產生的程式碼（多半是 ART 的 JIT），不能預先翻譯。
- 實際執行到 799 個檔案、**48.1 MiB**（映像程式碼的 7.6%）：oat 26.1 MiB（SystemUI 9.2、DuckDuckGo 6.3、boot-framework 2.9、Launcher 2.2、system_server 1.5、boot 1.0、Wi-Fi 服務 1.0、microG 0.8），函式庫 17.0 MiB（libart 2.6、libhwui 1.8、Mesa 0.8…），執行檔 5.1 MiB（surfaceflinger 1.2…）。
- 依 4–7 倍估算翻譯後 190–340 MiB，一個執行檔放得下（上限 500 MB）；更多操作的聯集會再長，要留餘裕。
- 預載 app 的 oat 占覆蓋的一半以上，大小取決於 dex2oat 的編譯模式（現在是 `speed`）；改 `speed-profile` 會變小，但更多方法改由 nterp 執行，兩者要量過再決定。ART 的 JIT 是否在 App Store 版關掉（關掉就全走翻譯過的 nterp 與 oat）也一起決定。

## 階段 1 結果（Kernarium，Mac 上的 JIT，2026-11-22）

- JIT 的 A64 編譯器有了位置無關模式：區塊的第一個 PC 放在 x22（callee-saved，extended frame 保存），外部 prologue 從 CpuState 載入，direct link 在跳轉前加上到目標的距離，indirect link 把目標放進去；ADR、ADRP、BL／BLR 的返回位址、literal 位址與每個出口存回的 PC 都是 x22 加常數。guest 的 ASLR 以頁為單位移動映像，所以連 ADRP 也成立。
- 驗證：在一個 PC 編譯、移動 0x12_3450_0000 後執行，ADR、ADRP、BL、分支出口與 CBZ 的兩個出口都依實際位置計算；同一段程式碼在兩個位置編譯出的指令逐字相同，一般模式則不同。`UML_JIT_POSITION_INDEPENDENT=1` 下 A64 指令語料與所有 JIT runtime 測試都過。
- 成本：Android guest（JIT）裡的 scalar-mix、link、indirect link、PC 相關位址四個 probe 迴圈，兩種模式的時間在量測雜訊內，看不出差距。
- LTP 沒跑：這台 Mac 沒有 Linux guest 的 rootfs，要經 `tools/rootfs/provision.py` 下載。
- 第 2 階段要處理的：翻譯包裡區塊之間的連結不能改程式碼，改走資料表；indirect link 的 site key 目前仍是編譯時的 PC，翻譯包要換成模組與位移。

## 階段 2 結果（Kernarium，Mac 啟動器，2026-11-22）

- 翻譯器 `uml-aot-translate` 讀 r36 的覆蓋率記錄，依 JIT 的切法（遇到條件分支就結束，每個起點都算一個區塊）把記錄到的區塊編成位置無關、走表格連結、會記下自己直接寫入的翻譯；exclusive 能融合成一段原生區間的就用 host 的 monitor 執行（和 gadget 相容），其他的留給 gadget。結果約 200 萬個區塊、1.2 GB 程式碼，連同 guest 指令字與查找表共 1.4 GB；查找以 guest 指令字與 PC 的低 12 位元為準，命中率 99.3–99.6%。
- 翻譯包記下它的虛擬 CPU，預設 `ios`（gadget 引擎的 profile 與 A14 共有的部分）；host 具備時 runtime 就向 guest 呈現這個 profile，所以同一份翻譯包可以在每台支援的裝置上跑。
- 正確性：A64 指令語料的 JIT lane 與 gadget lane 都能配語料的翻譯包跑過；Android（6 vCPU）在 JIT＋翻譯包、gadget＋翻譯包下都能開機。途中修掉的：兩個 executor 同時佔著 MMU 閘門，遇到 shootdown 會死結；兩個 executor 共用同一份 guest memory，各自只在自己記錄的位址空間變了才 prepare，所以 gadget 會拿另一個程序的位址空間去 fetch，vCPU 卡在 fault 迴圈裡，大約每兩次開機就有一次停住（之前量到的「多半約 80 秒」就是這個）；JIT 的軟體 reservation 和 gadget 的 store 不相容；直接連結表滿了不回收，96% 的區塊跑起來沒有連結；從不寫記憶體的區塊進入的 chain，一碰到會寫的區塊就停。
- 效能（Mac，r36，6 vCPU、4 GB，開機、Settings 冷啟動、Settings 捲動 20 次）：

| 模式 | 開機 | 冷啟動 | 捲動的 jank |
|---|---|---|---|
| gadget | 17–19 秒 | 0.9–1.2 秒 | 0.5–1.3% |
| JIT | 49–56 秒 | 2.3–4.5 秒 | 6–13% |
| JIT＋翻譯包 | 38–43 秒 | 2.1–3.5 秒 | 12–20% |
| gadget＋翻譯包 | 20–31 秒 | 1.3–2.1 秒 | 8–11% |

- 結論：翻譯包是對的，97% 的 guest 指令在翻譯包裡執行，但在 Mac 上仍然不比 gadget 快。對 Android UI，每次進入翻譯包的 executor 要約 0.5 µs，平均只跑約 100 道指令就回到 C++；約 85% 的 chain 停在連結表沒有的目標，或翻譯包根本沒有的目標（ART 在執行期 JIT 出來的程式碼）。gadget 的後繼連結是直接存在程式裡的指標，翻譯包的連結要查雜湊表，所以每個區塊都比較貴。連結表從 2^14 放大到 2^17、每次進入都先準備好浮點狀態，都量不出差別。「JIT 的程式碼品質省 1.5 倍」的推論只在長時間的單一迴圈成立（md5），UI 的工作量不成立。
- 1.0 因此不帶翻譯包：Andarium 只在打包了 `TranslationPack.xcframework` 時才嵌入（Kernarium `package-ios-translation-pack.sh`），預設不打包；翻譯器、格式、runtime 的查找與 gadget 的交接都留著。要讓翻譯包值得帶，1.1 要先做：每個翻譯包區塊有自己的後繼欄位（資料，不改程式碼），chain 不必查表；ART JIT 出來的程式碼和翻譯包之間的切換變便宜，或讓預載 app 少用 JIT；切換時不重設 gadget 的 return stack。

## 階段

| 階段 | 內容 | 測試 |
|---|---|---|
| 0 覆蓋率 ✅ | gadget 引擎記下翻譯過的區塊，歸到映像的檔案與位移；算出要翻譯多少 | Mac 啟動器 |
| 1 位置無關 ✅ | JIT 編譯器加位置無關模式，在 Mac 的 JIT 引擎上跑，量它比一般 JIT 慢多少 | A64 語料、LTP、Android 量測 |
| 2 翻譯包 ✅ Mac（正確，但不比 gadget 快） | 離線翻譯器、翻譯包格式、Mac 上 gadget＋翻譯包的執行 | 語料編成測試用翻譯包；Settings 捲動、冷啟動 |
| 2b 每個區塊的成本（1.1） | 每個區塊自己的後繼欄位取代雜湊表連結、ART JIT 程式碼與翻譯包之間的切換、切換不重設 gadget 的狀態，直到 gadget＋翻譯包在 Mac 上勝過 gadget（exclusive 留在翻譯包與 hang 已在 1.0 修好） | 同上 |
| 3 iOS 版（1.1） | 側載版嵌入翻譯包（打包與嵌入已完成，預設不打包）；App Store runtime 接上翻譯包、bundle 檢查、release 驗收 | Simulator、實機（裝置檢測的 CPU 與畫面繪製） |
| 4 擴大 | 依量測加進 boot oat 與更多函式庫 | 實機 |
| 5 B 的評估 | 16 KiB 頁、每個位址空間的視窗、缺頁處理；和自有 kernel 的設計一起 | Mac 原型 |
