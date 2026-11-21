# 建置設定（menuconfig）

映像裡放什麼在建置時選：root、Play 服務、預載 app。介面是 Linux kernel 的 menuconfig。

```bash
tools/menuconfig.sh
```

| 檔案 | 內容 |
|---|---|
| `Kconfig` | 選單：每個選項、預設值、說明 |
| `config/idroid.config` | 目前的選擇，提交進倉庫，建置讀它 |
| `config/options.toml` | 每個選項放進映像的東西 |
| `tools/menuconfig.sh` | 從 Linux 原始碼樹建出 kconfig 的 `mconf`／`conf`（放在 `.build/kconfig`），打開選單；`--olddefconfig` 不問問題，只把 Kconfig 新增的選項補成預設值 |
| `tools/idroid-config.py` | 檢查三者一致；`tools/apply.sh` 用它產生 `vendor/idroid/config/options.mk` |

建 kconfig 工具需要 GNU make 4 以上、C 編譯器、flex、bison 與 ncurses（macOS：`brew install make ncurses`）。Linux 原始碼樹依序取 `--linux`、`IDROID_LINUX_SOURCE`，或旁邊 Kernarium checkout 的 `kernel/mainline-6.18/source-location.conf`。

## 選項

| 選單 | 規則 | 目前的選項 |
|---|---|---|
| Root | 不選或擇一 | KernelSU（ReSukiSU 的 manual hooks）；再擇一：只有 kernel，或 kernel 加預載的 manager |
| Google Play services | 不選或擇一 | microG |
| Preloaded applications | 可複選 | DuckDuckGo、DeviceChecker |

「不選」在選單裡是明確的「None」選項（新版 kconfig 不支援可以不選的 choice）。

## 選項放進映像的東西

`config/options.toml` 每個選項一張表，欄位都可省略：

| 欄位 | 意思 |
|---|---|
| `overlay` | 只有選了才放進 `vendor/idroid` 的 `overlay/` 目錄；沒選時它們（和它們的 prebuilt）不進樹，所以 prebuilt 可以不存在 |
| `priv_apps` | 預載的 privileged app（Android.bp 要有 `privileged: true`），例如 Play 服務 |
| `apps` | 預載的一般 app（Android.bp 不能是 privileged），例如 KernelSU manager、DuckDuckGo、DeviceChecker |
| `packages` | 其他放進 `PRODUCT_PACKAGES` 的 module |
| `repositories` | 本倉庫旁邊的獨立 git repo（例如 `devicechecker`）：建置時照 `pin/repositories.toml` 釘的 commit 用 `git archive` 匯出到 `vendor/idroid/repositories/<名稱>`，裡面的 Android.bp 照常被 Soong 讀到；app 的 privileged／一般檢查也看那個 commit 的 Android.bp |
| `kernel` | kernel 設定必須有的行；沒選這個選項時，其中設為 `y` 的 symbol 在 kernel 裡必須是關的 |

產生的 `options.mk` 把 `priv_apps`、`apps`、`packages` 加進 `PRODUCT_PACKAGES`，並把所有預載 app（privileged 與一般）加進 `PRODUCT_DEXPREOPT_SPEED_APPS`：guest 沒有 JIT，預載 app 在建置時以 `speed` 完整 AoT 編譯。映像的 `/product/etc/idroid/build-config.txt` 是建置時的 `config/idroid.config`，`revision.txt` 第一行是本倉庫的 commit，之後每行是一個匯入的 repo 與它的 commit，給報告與除錯用。

## 獨立 repo 的選項

DeviceChecker 這類自己有 git repo 的 app 放在本倉庫旁邊（`../devicechecker`；建置機上也一樣，或用 `IDROID_REPOSITORIES` 指定上層目錄）。更新流程：

```bash
tools/idroid-config.py pin devicechecker
```

它把那個 repo 目前的 HEAD 寫進 `pin/repositories.toml`（repo 有未提交的修改時拒絕），然後提交本倉庫。建置只用釘住的 commit，不看 repo 的工作目錄。

kernel 的部分（例如 KernelSU 的 `CONFIG_KSU`）由 kernel 自己的 `#ifdef CONFIG_...` 決定，建在 kernel artifact 裡。`tools/apply.sh --kernel-artifact PATH` 拿 artifact 的 `kernel/config` 檢查：選了 KernelSU 卻用沒有它的 kernel，或沒選 root 卻用有 KernelSU 的 kernel，建置都會停。建 kernel 用的設定片段：

```bash
tools/idroid-config.py kernel-fragment
```

## 加一個選項

1. 在 `Kconfig` 對的選單加一個 `config`：Root、Play 服務放在它們的 `choice` 裡，預載 app 是一般的 `bool`。寫上 `help`。
2. 放進映像的東西放在 `overlay/` 的一個目錄（通常是 `overlay/packages/<名稱>/`，prebuilt APK 用 `prebuilts.lock` 指定 SHA-256，見 `tools/apply.sh`；發行者只用 v2／v3 簽章、函式庫又是壓縮的 APK 不能改動，在那一行加 `libs=<分割區>/<app 目錄>`，建置會把 arm64 函式庫取出放到 app 的 `lib/arm64`，DuckDuckGo 就是這樣），或是旁邊的獨立 repo（`repositories`，再用 `pin` 釘住）。
3. 在 `config/options.toml` 加 `[option.<SYMBOL>]`。
4. `tools/menuconfig.sh --olddefconfig`（或在選單裡選它），提交 `config/idroid.config`。
5. `python3 -m unittest discover -s tools -p 'test_*.py'`。

`tools/idroid-config.py` 讀的 Kconfig 是 menu、choice、`bool`、`default`、`depends on`（以 `&&` 連接的 symbol，可加 `!`）與 `help`；用到別的語法會直接報錯，避免選單與檢查看法不同。
