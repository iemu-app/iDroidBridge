# Patch series

每個被修改的上游專案一個目錄，名稱自取（例如 `frameworks_base/`）。目錄內有：

- `project`：該專案在 Repo workspace 中的路徑，例如 `frameworks/base`；
- `series`：依套用順序列出 patch 檔名（`#` 開頭為註解）；
- `git format-patch` 產生的 patch 檔。

`tools/apply.sh` 在 Kernarium 的 patch 之後用 `git am` 套用每組 series；某組 series 的最後一個 patch 已經在專案的歷史裡，就跳過整組。

修改時在建置機的 Repo workspace 對該專案提交，再重新匯出整組 series；不要直接編輯 patch 檔。

限制：Kernarium 的建置會驗證 Repo workspace 裡每個專案都停在 Kernarium 釘選的版本，或正好是它自己那組 series 的結果，所以疊在 Kernarium 上時，這裡的 series 一套上去建置就會失敗。在 Kernarium 的 patch 搬到這個倉庫之前，對上游的修改要放在 Kernarium 端，或改用 overlay 達成。
