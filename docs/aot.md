# host 層級 AoT

把系統映像裡的 guest 原生程式碼（ARM64 ELF 與 boot image 的 oat）在 Mac 上預先翻譯成 iOS 原生碼，連同 app 一起簽章；執行時遇到這些程式碼就跑翻譯好的版本，其他照舊走 gadget。App Store 版本不能在執行時產生可執行的程式碼，所以這是唯一能讓系統程式碼脫離 gadget 的方法。原本列入 1.0（2026-11-21）；階段 2 量到它在 Mac 上不比 gadget 快，所以 1.0 不帶翻譯包，加速改到 1.1（見階段 2 結果）。2026-11-23 改為：1.0 等單元翻譯器（見「單元翻譯器」），系統映像的程式碼翻成原生碼，只有使用者安裝的 APK 走 gadget。2026-11-27 再改：移除單元翻譯器，改用上游 Andarium 1.1 的 AoT（見「路線決定」）。

## 路線決定（2026-11-27）：改用上游的 AoT

上游 Andarium 1.1 的 AoT 也是從建好的 guest 二進位翻譯，但不經過 C：它把 guest 的 A64 直接改寫成 host 的 A64，guest 暫存器就放在同號的 host 暫存器，NZCV 就是 host 的旗標，算術指令原樣複製，只有記憶體存取、分支與少數指令換成探測與 stub。我們的單元翻譯器把每個基本區塊翻成 C，再交給 clang。

- **同映像比較（r45，交錯開機，前 68 秒的 CPU）**：上游的啟動器開 AoT 比不開少 30%，我們的開單元少 23%。合併後的同一個引擎上，只開上游 AoT 比只開單元少 14%；單元修好間接跳轉的目標快取後仍多 9.5%。兩個一起開，不論誰先，都比只開上游 AoT 慢。同一批熱點函式，每條 guest 指令的翻譯碼，上游約是單元的一半。
- **clang 能不能做到上游的效果（實驗 A）**：把整個 guest 函式翻成一個 C 函式（區塊是 label），體積多 57%、執行的 host 指令少 12%，仍約是上游的 1.8 倍。函式一大，LLVM 就把 guest 暫存器溢出到堆疊；從中間進入要靠跳表。以前多釘住幾個暫存器也只讓程式碼變大。從 C 出發，暫存器的分配由 LLVM 決定，表達不出上游的「同號暫存器、原生旗標、共用 stub」；要做到就得直接產生指定暫存器的機器碼，等於重寫一個上游的改寫器。
- **原始碼直接編成 AoT（實驗 B）**：一個在 `-O3` 最後執行的 LLVM pass，指標保持 guest 位址，只把每次存取的位址查 TLB 轉成 host 位址。差分測試的結果與錯誤位置都與原生相同；不碰記憶體的程式碼與原生逐位元組相同；記憶體迴圈的指令數是原生的 1.5–3 倍（單元 4–60 倍），體積與上游相當。所以「為什麼從建好的二進位翻」一節說的「要改 clang 後端」不對，位址轉換一個 pass 就夠。真正難的是：同一份 IR 同時產生 guest 的 ELF 與 host 碼、橋接處的 Linux ABI（va_list、long double、參數擴展）、TLS、搶佔的回跳檢查；丟穿這種程式碼的 C++ exception、要讀 guest 暫存器的 signal handler 做不到，只能留給翻譯；Java 要 ART 自己的後端。

結論：clang 路線達不到上游的體積與速度，所以單元翻譯器從 Kernarium 移除（合併分支 `idroid/merge-andarium-1.1`），只留上游的 AoT。原始碼 AoT 不依賴單元，1.1 之後可以疊在上游 AoT 上，只用在少數熱點的 C/C++ 函式庫；要不要做，等上游 AoT 在 iOS 上量過再決定。下面單元翻譯器與翻譯包的各節保留為紀錄。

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
| 前提 | 現在的 UML 與 gadget runtime 就能做 | host 頁是 16 KiB：guest 也要 16 KiB 頁（Kernarium 曾有 16 KiB 設定檔，G281 拿掉）；iOS 第三方 app 的位址空間最多 63 GiB，放不下 guest 的 47 位元位址，要改成區段表（見「B 的評估」） |
| 時機 | 1.0 | 不需要自有 kernel，UML 也能做；評估後排在 A 的區塊成本之後（2026-11-24） |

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

## 單元翻譯器（2026-11-23 到 2026-11-27，已移除）

和階段 2 的翻譯包不同：不是預先編好 JIT 的區塊、再由另一個 executor 一次跑一個區塊，而是把 guest 的 A64 轉成 C，用 clang `-O3` 編，執行時留在 gadget executor 裡，不切換。

### 為什麼從建好的二進位翻，不從原始碼編

- 從原始碼編也省不掉位址轉換：上百個 guest 程序共用一個 iOS 程序，同一個位址在不同程序指向不同記憶體，每次存取都要查軟體 TLB；syscall 要進 UML kernel、TLS 要用 guest 的。這些要改 clang 後端才做得到，等於把翻譯器搬進編譯器。kernel 能從原始碼編，是因為它只有一個位址空間。
- boot image、system_server、SystemUI 的原生碼是 dex2oat 產生的，沒有可以重編的原始碼；從原始碼走要改 ART 的編譯器後端，還要讓 GC 掃堆疊、靠 SIGSEGV 的 null check、stack map 照常成立。翻 oat 時這些自動成立。
- 翻出來的每段原生碼都對應 guest 的 PC，guest 看到的暫存器與堆疊在指令邊界和原本一樣，所以能在任何地方交回 gadget（app 的 .so、JNI、callback、C++ exception、unwind）；從原始碼編就沒有這個對應。
- 原始碼的用處：builder 上未 strip 的 ELF 提供函式邊界與 jump table。從原始碼編真正划算的是 B（直接存取記憶體），它的評估見下。

### 翻譯

- 輸入：release 的 ELF 與 oat、覆蓋率記錄（階段 0 的工具）、builder 上未 strip 的符號、oat 的方法表。只翻覆蓋到的程式碼。
- 每個覆蓋到的 guest 基本區塊是一個 C 函式。區塊之間的直接分支是 musttail 呼叫；BL 是一般的 C 呼叫，callee 的 RET 若 x30 等於呼叫端給的返回位址就原生返回，否則一路回報到入口離開；間接分支查模組內的表，查不到就離開。原生呼叫深度有上限，超過就離開（guest 的堆疊在 guest 記憶體裡，狀態完整）。
- guest 暫存器：第一版放在 CpuState，靠 clang 在區塊內與內嵌的後繼保留在 host 暫存器；之後再把常用的暫存器改成在區塊之間以參數傳遞（`preserve_none`）。
- 記憶體存取內嵌 gadget 引擎同一份 TLB 的探測（以最後一個 byte 的頁為 key，跨頁自然 miss），miss 呼叫 `Tlb::translate`；fault 時寫回狀態、PC 指向該指令，回報 memory_fault，和 gadget 相同。exclusive 走 gadget 的 monitor 語意。
- 位置無關：模組基底在進入時由 PC 減去位移算出，ADR、ADRP、literal 與 BL 的返回位址都是基底加常數。
- 同一個 ISA：浮點與 NEON 用 host 的 intrinsic，在 guest 的 FPCR 下執行（gadget 的 native FP 環境），結果和硬體相同。
- 沒做的指令：區塊在它之前結束，交給 gadget。第一版做整數、分支、load／store、常用的浮點與 NEON，其餘照覆蓋率裡的執行次數補。
- 輸出切成多個 framework（每個 `__TEXT` 不超過 500 MB），跟著 release 走，納入 release 的驗收。

### 執行

- 接在 gadget executor 的 `run_block`：找區塊前先查單元表，命中就直接呼叫原生碼，用 gadget 的 TLB、CpuState 與執行脈絡。gadget 連到單元起點的連結保持不連，回到 `run_block`。
- 認模組：程式碼頁第一次執行時，以 host 頁位址為 key 算內容雜湊，對到翻譯結果的頁表；之後跨頁的直接分支查「已驗證的程式碼頁」快取。程式碼被改寫時沿用 gadget 的 code sequence 失效。
- 離開：未翻譯的目標、SVC、fault、沒做的指令、中斷（迴圈回跳與呼叫時檢查執行脈絡的中斷序號）、指令預算、呼叫深度。離開時 CpuState 與 PC 完整，gadget 從那裡接。
- 關掉 guest 的 ART JIT（Twoyi 也關）：JIT 產生的碼只能走 gadget；關掉後熱的 Java 留在翻好的 oat 或 nterp（nterp 在 libart 裡，也會被翻）。使用者安裝的 app：.so 走 gadget，Java 由裝置上的 dex2oat 編（產生的碼走 gadget）或只做 verify 交給原生的 nterp，量過再選。

### U0 結果（Kernarium，Mac，2026-11-23）

- Kernarium `darwin/cpu/arm64/gadgets/units/`：翻譯器 `lift_a64.py`、C 介面 `uml_units.h`、gadget executor 的 runtime；macOS 啟動器以 `UML_ARM64_UNIT_PACK` 連結一個 pack。
- 已涵蓋：整數、分支、通用暫存器與 B/H/S/D/Q 的 load／store（含 pair、literal）、LDAR／STLR、LDXR／STXR（與 gadget 的 monitor 相容）、hint、NZCV，以及 Advanced SIMD／浮點運算（照搬成 host 的同一道指令）；BLR／BR 的目標若有單元就原生呼叫或跳轉（跳表、函式指標、PLT）。
- 正確性：`arm64-units-differential` 把同一份 C++ 編成 guest ELF 翻譯、再和原生版本比對（約 50 個函式），全部一致；gadget 與指令語料等 211 個 arm64 測試不受影響。
- 速度：libcrypto 的 `md5_block_data_order`，在 host 的測試程式 64 MiB 約 84 ms（原生約 85 ms）；在 Android guest 裡 `md5sum` 64 MiB，單元 0.12–0.13 秒、gadget 0.57–0.60 秒（含讀檔與 kernel）。
- 以 r41 開機的取樣加權，翻譯器能處理 95% 以上執行到的指令；開機的覆蓋率是 629 個檔案、27.7 MiB（SystemUI 8.7、boot-framework 2.5、libart 2.2、Launcher 1.6、services 1.4 MiB），另有 59 MiB 是執行期產生的程式碼（多半是 ART JIT），所以要關掉 guest 的 JIT。

### U1 進度（Kernarium，Mac，2026-11-23）

- `pack_from_coverage.py` 把覆蓋率記錄直接翻成拆檔的 pack：libart 的開機覆蓋率約 10.8 萬個區塊，翻譯 28 秒、10 核編譯約 1 分鐘。
- 逐區塊比對檢查器：`DARWIN_UML_UNITS_CHECK=PATH`（guest 用 1 個 vCPU）。每次進入單元，先讓單元在它碰到的頁的拷貝上跑，再讓 gadget 在真正的記憶體上跑同樣的指令數，比對暫存器、旗標、向量、exclusive 記錄與碰過的頁。不一致時，自動縮小到單元兩個停止點（迴圈回跳、呼叫）之間第一段出錯的指令，寫進報告。guest 一律照 gadget 的結果繼續。r41 開機：約 6200 萬次進入，全部一致。
- 開機卡在 odsign 的原因：libart 有 27 個區塊的第一道指令是翻譯器還沒做的 LSE 原子指令（CAS、LDADD、SWP、STEORL…）。這種區塊一道指令都沒執行就在原地離開，executor 又找到同一個區塊，那條 guest 執行緒就永遠卡住。修正：這種區塊不當入口；單元若沒執行任何指令就在原地離開，該指令交給 gadget。修正後 1 個與 6 個 vCPU 都能開機完成。
- 第一個開機數字（6 vCPU，guest 時鐘到 `sys.boot_completed`）：只翻 libart 16.0–17.1 秒，gadget 15.2–15.8 秒，沒有變快。一個函式庫占開機的比例太小，而且約 5 道指令的區塊仍要約 100 道 host 指令（旗標、retired 計數、暫存器都經過記憶體）。下一步：整個系統的 pack、便宜的區塊（暫存器以 `preserve_none` 參數傳遞、旗標存活分析、retired 放暫存器）、補上 LSE 原子指令。

### B 的評估（2026-11-24）

在 UML 上做 B 不需要自有 kernel：guest 改用 16 KiB 頁，guest 的頁直接映射進 host 的視窗，翻譯碼不再查 TLB。查過與量過的：

- **體積**：同一批 18,101 個 libart 區塊（不內聯），查 TLB 的版本 5.50 MB，直接存取（每次存取前把改過的暫存器寫回 CpuState）2.60 MB，少 53%。
- **iOS 的位址空間**：第三方 app 加上 extended-virtual-addressing 後上限是 63 GiB（XNU 的 `MACH_VM_JUMBO_ADDRESS` 0xFC0000000）；完整的 47 位元要 Apple 私有的 `com.apple.kernel.large-file-virtual-addressing`。Kernarium 的 kernel 視窗占 48–62 GiB，給 guest 程序的視窗只剩 48 GiB 以下，而且所有程序、所有 vCPU 共用。Android 程序用到 47 位元的位址，所以不能「視窗基底＋位址」原樣對應，要一張區段表（每次存取多一次查表），區段用完要回收。
- **映射的維護**：r42 開機到 `sys.boot_completed`，guest kernel 改了 146 萬次映射（339 萬個 4 KiB 頁）、解除 79 萬次，主要是 zygote fork 與按需分頁。Mac 上把 guest RAM 的一個 16 KiB 頁映射進視窗約 2.5 µs、第一次觸碰約 1.1 µs（guest RAM 要是 Mach 記憶體物件；用檔案時第一次觸碰約 82 µs，不能用）、解除約 1.4 µs。換算下來每次開機要多花數秒 CPU，而整個開機約 36–44 秒 CPU。
- **精確的缺頁**：host 的例外要換成 guest 的 page fault，翻譯器要產生 host PC 對 guest PC 的表，存取前要把改過的暫存器寫回。
- **app 相容**：Android 16 起，只以 4 KiB 對齊的 APK 在 16 KiB 裝置上以相容模式執行，第一次開啟時會出現警告；官方說是過渡方案。
- **Twoyi 也查軟體 TLB**（見上），它的程式碼精簡是因為 guest 暫存器放在 host 暫存器裡，不是因為直接存取記憶體。

結論：B 做得到，但要區段表、guest RAM 改成 Mach 記憶體物件、16 KiB 設定檔重新加回、缺頁轉換，估計數週；省下的查表成本有一部分會被映射維護吃掉，開機以外（app 穩定執行、映射少變動）才看得到大部分好處。先做 A 的區塊成本（暫存器放 host 暫存器、旗標與 retired 計數、頁面原文改存雜湊、不內聯），做完再量查表在剩下的時間裡占多少，再決定要不要做 B。

### 單元格式 v2（2026-11-24 起）

目標：總體積與速度和 Twoyi 相當；同一份翻譯碼在 UML（現在的 vCPU 模式，以及之後「每個 guest 執行緒一個 iOS 執行緒」的模式）和自有 kernel 上都能跑，kernel 可以抽換，直接對比行為。

**翻譯碼與 kernel 之間的介面**（kernel 抽換點）

| 介面 | UML（vCPU 模式） | UML（每執行緒） | 自有 kernel |
|---|---|---|---|
| TLB 查不到、fault | `Tlb::translate`（Linux 頁表） | 同左 | 自己的區段表 |
| syscall | 離開到 executor、進 kernel | 同一執行緒直接進 kernel | 直接呼叫 |
| 停止 | 預算（每次往回跳、間接跳減 1）用完就離開，executor 處理中斷 | 預算很大，事件時由別的執行緒設成 0 | 同左 |
| 間接跳的目標 | pack 頁表與目標快取 | 同左 | 同左 |

不再逐條計數 retired 指令：迴圈一定有往回跳，所以 app 裡的無窮迴圈最多再跑一圈就停。

**區塊的寫法**

- 每個基本區塊一個函式，區塊之間 musttail。最常用的 guest 暫存器、context、TLB 基底、模組基底與預算是 `preserve_none` 的參數，沿著區塊鏈留在 host 暫存器；其餘 guest 暫存器留在 CpuState，進出區塊時載入／寫回。arm64 的 `preserve_none` 用 24 個暫存器傳參數（x20–x28、x0–x7、x9–x15）。
- 釘住的暫存器不能太多：釘 19 個 guest 暫存器加上 5 個固定參數時，LLVM 沒有暫時暫存器可用，反而大量溢出到堆疊；釘 12 個（x0、x1、x8–x10、x19–x23、x30、SP）時最好。依據 libart 與 boot-framework.oat 的靜態使用次數：C++ 編的碼 x8、x9 最多，ART 編的碼 x0、x30、x1、SP 最多，12 個約涵蓋兩者的七成多。
- BL 是「寫 x30、跳過去」，RET／BR／BLR 查目標快取後 musttail，不用 host 的原生呼叫（釘住的暫存器無法經過 C 的回傳帶回來）。代價是 RET 走間接跳、沒有 host 的返回預測，要量。
- 記憶體：內嵌的 TLB 探測只比對 tag（命中就是位址加 delta，不再檢查 0）；慢速路徑是 `asm goto`：`adr x17` 後跳到 stub，stub 保存所有暫存器、從 x17 返回，fault 時跳到區塊的 fault 出口。區塊因此不必保存 LR、不建 frame。
- 離開（未翻譯的目標、syscall、fault、預算用完）一律 musttail 到共用的出口函式，guest PC 的模組位移放在第 24 個參數，出口把釘住的暫存器寫回 CpuState。

**體積量測**（r44 的 libart 開機覆蓋率前 400 KB、22,196 個區塊，clang `-O3`；guest 碼位元組對 `__text` 的倍數）

| 版本 | 倍數 |
|---|---|
| 現在的格式（每個區塊經過 CpuState） | 21.5 |
| 同上，慢速路徑改 `preserve_all` | 20.3 |
| 大函式（一段 16／64 KiB 的覆蓋碼編成一個函式，暫存器是區域變數） | 24–27（LLVM 大量溢出，編譯也慢） |
| 釘 19 個暫存器、呼叫改跳轉、共用出口 | 20.4 |
| 加上 `asm goto` 慢速路徑 | 14.9 |
| 加上出口位移參數、去掉 TLB 的 0 檢查 | 14.4 |
| 改釘 12 個暫存器 | 14.0 |

之後的步驟改用整個 libart 開機覆蓋率（2.45 MiB guest 碼）量：

| 版本 | 倍數 |
|---|---|
| 上表最後一列（每個檔案只宣告自己呼叫的區塊） | 13.9 |
| 堆疊視窗：同一區塊相對進入時 SP 的存取（256 位元組內）只在進入時查一次 TLB，之後直接存取 | 11.4 |
| 16 位元組存取與間接跳轉的目標快取未命中改走 asm stub，區塊不再建 frame | 10.3 |
| 旗標存活分析：只在後續區塊會先讀旗標時才寫回 NZCV | 9.5 |
| TLB 探測保留位址的 tag（與 gadget 相同），省掉每次存取的遮罩 | 9.3 |

整包（r44 開機覆蓋率，877 個模組、51.2 MiB guest 碼）從 v1 的 23.1 倍降到 10.6 倍，啟動器 `__text` 從 1191 MiB 降到 553 MiB；r45 交錯開機各三次，前 68 秒的 CPU 中位數 52.8 秒對 60.8 秒、cycles 1840 億對 2140 億。

Twoyi 的倍數是可以算的：`__neo_aot` 每個翻譯過的 guest 指令位置有一個對應字（共 762 萬個，約 29 MiB guest 碼），對應到約 377 MiB 的翻譯碼，所以約 13 倍。它同樣每次存取查軟體 TLB（約 10 道指令），但堆疊存取用一組快取的「SP 的 host 位址、本頁剩餘位元組」，每次 4 道指令、不查 TLB。現在整包 10.6 倍已低於 Twoyi；ART 編的碼（odex）仍較高（SystemUI 12.1 倍），主要是 Java 呼叫與返回的間接跳轉區塊。往下的方向：出口與慢速路徑的常數、FP 狀態的 helper 改 stub、間接跳轉的成本。

### 驗證與里程碑

| 里程碑 | 內容 | 過關條件 |
|---|---|---|
| U0 | 翻譯器與 runtime 的骨架；A64 指令語料加 unit lane；toybox md5 | 語料結果與 gadget lane 相同；md5 明顯快過 JIT（gadget 約原生 14%、JIT 25%） |
| U1 | libc、linker、libart（含 nterp）、boot oat、services、SystemUI | Mac 上開機與 Settings 冷啟動、捲動快過 gadget |
| U2 | 依覆蓋率擴大、關掉 guest JIT、App Store bundle 檢查與 release 驗收 | Simulator、實機 |

## 階段

| 階段 | 內容 | 測試 |
|---|---|---|
| 0 覆蓋率 ✅ | gadget 引擎記下翻譯過的區塊，歸到映像的檔案與位移；算出要翻譯多少 | Mac 啟動器 |
| 1 位置無關 ✅ | JIT 編譯器加位置無關模式，在 Mac 的 JIT 引擎上跑，量它比一般 JIT 慢多少 | A64 語料、LTP、Android 量測 |
| 2 翻譯包 ✅ Mac（正確，但不比 gadget 快） | 離線翻譯器、翻譯包格式、Mac 上 gadget＋翻譯包的執行 | 語料編成測試用翻譯包；Settings 捲動、冷啟動 |
| 2b 每個區塊的成本（取消：翻譯包在合併上游時移除，見「路線決定」） | 每個區塊自己的後繼欄位取代雜湊表連結、ART JIT 程式碼與翻譯包之間的切換、切換不重設 gadget 的狀態，直到 gadget＋翻譯包在 Mac 上勝過 gadget（exclusive 留在翻譯包與 hang 已在 1.0 修好） | 同上 |
| 3 iOS 版（1.1；翻譯包改為上游的 AoT，見「路線決定」） | 側載版嵌入翻譯包（打包與嵌入已完成，預設不打包）；App Store runtime 接上翻譯包、bundle 檢查、release 驗收 | Simulator、實機（裝置檢測的 CPU 與畫面繪製） |
| 4 擴大 | 依量測加進 boot oat 與更多函式庫 | 實機 |
| 5 B 的評估 ✅（2026-11-24） | 16 KiB 頁、host 視窗、缺頁處理；結論見「B 的評估」 | XNU 原始碼、Mac 量測 |
