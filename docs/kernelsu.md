# KernelSU

iDroid 的 root 方案。1.0 功能完成後、自有 kernel 之前做（`integration-plan.md`）。

## 選擇：ReSukiSU 的 manual hook 模式

| 候選 | 狀況 |
|---|---|
| 官方 KernelSU | 1.0 起不支援非 GKI kernel |
| KernelSU-Next | `KSU` 依賴 `KPROBES`；UML 沒有 kprobes（不選 `HAVE_KPROBES`） |
| ReSukiSU | 有 `KSU_MANUAL_HOOK`：在 kernel 原始碼的固定位置直接呼叫 KernelSU，不需要 kprobes、不改 syscall 表、不寫 kernel 文字段 |

原始碼：ReSukiSU 的本機 checkout（評估時為 7b65bde0，2026-11-16），對照用的 KernelSU-Next 放在同一個上層目錄。kernel、ksud、manager 三者要用同一個 commit 建置：GitHub 上只有 v4.2.0-rc 預先發布，rc3 的 uapi 版本是 4，HEAD 是 6，混用時 ksud 會拒絕。

## 我們的 kernel 的條件

UML 6.18、arm64 子架構（`codex/linux-6.18-darwin`）：

- 沒有 `MODULES`、`KPROBES`、`KALLSYMS_ALL`，沒有 `ARCH_HAS_SYSCALL_WRAPPER`（只讀 `arch/arm64/um/Kconfig`）。
- 有 `DEBUG_INFO_BTF`、`STRICT_KERNEL_RWX`、`SECCOMP`、`SECURITY_SELINUX`、`OVERLAY_FS`、`EROFS_FS`。
- 編譯時是 `--target=aarch64-linux-gnu`，`CONFIG_ARM64` 也有設，所以 KernelSU 的 arm64 程式碼路徑都會進來。
- syscall 由 `arch/um/kernel/skas/syscall.c:handle_syscall()` 查 `const` 的 `sys_call_table`／`compat_sys_call_table`，表裡是一般的 `sys_*`，沒有 `__arm64_sys_*` 包裝；`pt_regs` 是 `struct uml_pt_regs`，暫存器在 `regs.gp[]`。

## Kernel 端要做的事

### Topic A：放入 driver 並修 UML 相容

`drivers/kernelsu` 放 ReSukiSU 的 `kernel/`（約 160 個檔、2.2 萬行），只在 Android 的設定開啟。要修：

| 位置 | 問題 | 做法 |
|---|---|---|
| `include/arch.h` | `__aarch64__` 分支用 `->regs[n]`、`->sp`、`->pc`，並重新定義 UML 的 `PT_REGS_SP` 等 | 加 `CONFIG_UML` 分支，保留 UML 的巨集，參數巨集對到 `UPT_X` |
| `compat/kernel_compat.h` 的 `__ksyscall` | 組 `pt_regs` 呼叫 `__arm64_sys_*` | UML 走既有的直接呼叫 `sys_##name` 分支 |
| `hook/arm64/patch_memory.c` | 用 `init_mm`、`FIX_TEXT_POKE0`、arm64 的 cache 維護，UML 沒有，連結失敗 | 加 `hook/um/patch_memory.c` 空實作 |
| `feature/selinux_hide.c` | 唯一在執行期寫唯讀記憶體的功能，還需要 `KALLSYMS_ALL` 與把幾個 SELinux 符號改成非 static | UML 上不編（反偵測功能，非必要） |
| `Kbuild` | 沒有 `../.git` 就停止；版本取自 `git rev-list` | 版本改成常數（7b65bde0 是 35262）；`include/uapi` 的 symlink 改為複製 |
| Kconfig 預設 | `KSU` 預設 y、hook 方式預設 tracepoint（會往 `const` 表寫） | 預設 n；Android 設定選 manual |
| `syscall_no.mk` | 只有 `ARCH=arm64` 才帶 `--arm64-compat`，compat 的 `reboot` 編號錯 | 加上 `ARCH=um` 的情況 |
| preinit runner | 另外編一個靜態 ELF | 先關掉（`KSU_NO_PREINIT`） |
| manager 金鑰 | BakaSU 的金鑰永遠被信任 | 小 patch 只信任我們自己簽的 manager |

### Topic B：hook 呼叫點（6.18）

建置時 `tools/manual_hook_check.mk` 會 grep 這些檔，少一個就停。`AUTO_SETUID_HOOK`、`AUTO_INITRC_HOOK` 在 6.8 以上必須關掉；`AUTO_INPUT_HOOK` 可以開。

| 位置 | 呼叫 | 用途 |
|---|---|---|
| `fs/exec.c` `do_execveat_common`，`IS_ERR(filename)` 之前 | `ksu_handle_execveat` | `su`、偵測 init 第二階段與 zygote |
| 同函式 `out_ret:` | `ksu_handle_post_execveat` | su session 的 fd（可省） |
| `fs/open.c` `do_faccessat` | `ksu_handle_faccessat` | 讓 `su` 看得到；放在 `do_faccessat` 才涵蓋 `faccessat2` 與 AArch32 的 `access` |
| `fs/stat.c` `newfstatat`、`fstatat64` | `ksu_handle_stat` | 讓 `su` 看得到 |
| `fs/stat.c` `newfstat`、`fstat64` | `ksu_handle_newfstat_ret`、`ksu_handle_fstat64_ret` | init.rc 的大小 |
| `fs/read_write.c` `read` | `ksu_handle_sys_read` | 把 KernelSU 的段落接到 init.rc |
| `kernel/sys.c` `__sys_setresuid` 開頭 | `ksu_handle_setresuid` | manager 與 app 取得 root |
| `kernel/reboot.c` `reboot`，`CAP_SYS_BOOT` 檢查之前 | `ksu_handle_sys_reboot` | 所有 supercall |

約 70 行，都在 `#ifdef CONFIG_KSU_MANUAL_HOOK` 裡。`android.fragment` 加 `KSU=y`、`KSU_MANUAL_HOOK=y`、`AUTO_SETUID=n`、`AUTO_INITRC=n`、`AUTO_INPUT=y`；Linux 產品的 `.config` 不變。

## Userspace

- **ksud**：Rust（nightly、`rust-src`、cargo-ndk、NDK API 26），`cargo ndk -t arm64-v8a b -r`。由 manager 執行 `ksud install` 放到 `/data/adb/ksud`（標籤 `u:object_r:ksu_file:s0`）。
- **注入的 init.rc**：`post-fs-data` 時 `exec u:r:ksu:s0 root -- /data/adb/ksud post-fs-data`；`on nonencrypted` 與 `vold.decrypt=trigger_restart_framework` 時 `ksud services`；`sys.boot_completed=1` 時 `ksud boot-completed`。
- **模組掛載**：ksud 本身不掛，交給另外安裝的 metamodule（overlayfs 或 magic mount）。EROFS 可當 overlayfs 的下層。
- **Manager**：JDK 21、compileSdk 37，`assembleRelease` 後用 `repack_apk_multi.py` 放入 ksud 並以我們的金鑰簽章；kernel 內建這張憑證的大小與 SHA-256（`KSU_EXPECTED_SIZE`／`_HASH`），可再固定套件名稱（`KSU_MANAGER_PACKAGE`）。
- 授權：kernel 部分 GPL-2.0-only，其餘 GPL-3.0，圖示另有授權。

## 順序

1. 固定 ReSukiSU 的 commit（kernel、ksud、manager 共用）。
2. Topic A、Topic B 放進 Kernarium 的 darwin overlay，只在 Android 設定開啟；`build-kernel.sh --product android`。
3. 建 ksud 與 manager、簽章，把憑證寫進 kernel。
4. Mac 上測（先 ext4 的 `/data`，再 darwinfs 的 `/data`）：dmesg、manager 顯示運作中、shell 與 app 的 `su`、ksud 各階段的記錄、metamodule 加一個測試模組、非 root app 看不到模組掛載、SELinux 仍為 enforcing、開機時間差。
5. Simulator 與實機。

## 風險與只能實驗回答的問題

- 照上表修完後 UML 能否乾淨地編譯、連結。
- LineageOS 24 的 SELinux policy 上 `apply_kernelsu_rules` 是否成功；失敗會開機被拒或開機迴圈。
- `on nonencrypted` 在我們的 fstab（`/data` 是 `latemount`）下會不會觸發；不觸發會靜悄悄少了 services 階段。
- manager 的 `reboot()` supercall 能否通過 seccomp 快取。
- darwinfs 的 `/data`：`ksu_file` 標籤、從 `/data` 執行、loop 掛載的 ext4 映像、overlay 層。
- ksud 各階段在 gadget 直譯下增加多少開機時間。
- manager 與模組的 WebUI 在 iDroid 的 WebView 上能否用。
- UML 的軟體 MMU 下，`strncpy_from_user_nofault` 遇到還沒 fault 進來的頁面時偵測 `su` 是否可靠。
- 上游變動快（rc3 之後 91 個 commit），建置時的 hook 檢查一有出入就失敗：固定 commit，升級時整批重測。
