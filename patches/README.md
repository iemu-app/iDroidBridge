# Patch series

每個被修改的上游專案一個目錄，以它在 Repo workspace 中的路徑命名（`/` 換成 `_`），
例如 `frameworks_base/`。目錄內是 `git format-patch` 產生、依序編號的 patch，
以及一個 `series` 檔列出套用順序。

每組 series 從 `../pin/base-manifest.xml` 釘住的 commit 開始套用。修改時在建置機的
Repo workspace 對該專案建立分支、提交，再重新匯出整組 series；不要直接編輯 patch 檔。
