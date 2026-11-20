# iDroid LineageOS

iDroid 的 Android userspace（LineageOS 24 / Android 17）的程式碼倉庫：釘住上游版本，並維護我們自己對各 AOSP / LineageOS 專案的修改。

guest kernel、host runtime（UML on Darwin）和 Android 的建置流程目前在 Kernarium fork（`../kernarium`，`idroid/internal` 分支）。這個倉庫只放 userspace 這一側的東西。

## 內容

| 目錄 | 內容 |
|---|---|
| `pin/` | 上游版本：`lineage.env` 記錄 manifest 的 repository 與 commit，`base-manifest.xml` 把每個 Repo 專案釘在確切的 commit。 |
| `patches/` | 我們對上游專案的修改，一個專案一組 patch series（格式見 `patches/README.md`）。 |
| `overlay/` | 我們自己的 device / product 樹的增補（init 腳本、SELinux policy、設定、RRO、系統服務）。 |
| `docs/` | 深度整合開發計畫（`integration-plan.md`）與設計文件，例如 WebView 改走 WKWebView（`webview.md`）。 |
| `protocol/` | guest 與 iOS app 之間的介面約定，例如主機服務通道（`host-services.md`）。 |
| `tools/` | `apply.sh` 把 patch 與 overlay 套到 Repo workspace；`host-services-client.py` 在 Mac 上測試主機服務。 |

## 與 Kernarium 的關係

目前的建置疊在 Kernarium 之上：建置機先套用 Kernarium 的 `android/lineage-24` patch series 與 overlay，再執行 `tools/apply.sh` 套用這裡的修改（overlay 同步到 `vendor/idroid`，由 Kernarium 的 product 與 board 設定在存在時引入）。日後若我們的修改涵蓋了 Kernarium 的部分，就把那些 series 搬過來，由這個倉庫完整擁有 Android 的產出。`apply.sh` 也把這個倉庫的版本（有未提交的修改時加上 `-dirty`）寫進 `vendor/idroid/config/revision.txt`，映像裡在 `/product/etc/idroid/revision.txt`，對應 release 自己記錄的 Kernarium 與 LineageOS 版本，一起構成 GPL 的對應原始碼。

升級上游版本時，先更新 `pin/`，再把每組 patch series 重新套到新的版本上。

## 規則

- 只修改自己的 patch 與 overlay；上游原始碼不進這個倉庫。
- 簽章金鑰、建置產物、建置機的路徑與位址都不進這個倉庫。
- overlay 與進入 Android 映像的程式碼採 Apache-2.0；工具採 GPL-2.0-or-later，與 Kernarium 一致。
