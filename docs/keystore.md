# 安全基礎設施：Android KeyStore 接上 iPhone 的安全能力

狀態：設計（2026-11-27），排在 1.1。

## 目標

- 模擬器裡的 app 用標準的 Android API（Keystore2／KeyMint、Gatekeeper、BiometricPrompt、KeyChain、金鑰認證）得到的保護，以 iPhone 的硬體與 app sandbox 為根，而不是 guest 自己。
- Android 端就算有 root（KernelSU），也讀不到金鑰與密碼驗證的狀態，也偽造不了認證權杖（HardwareAuthToken）。
- 使用者可以匯入自己的金鑰與憑證，把金鑰認證接到自己的 PKI。
- 不做：外流 keybox、冒充認證過的裝置、通過 Play Integrity 的 device／strong integrity。

## 現況

| 元件 | 映像裡的實作 | 問題 |
|---|---|---|
| KeyMint | AOSP 的 Rust 參考實作 `com.android.hardware.keymint.rust_nonsecure`，在 guest 的 vendor 裡 | 自稱 `TrustedEnvironment`，但金鑰 blob 的加密根是 AOSP 原始碼裡的常數：讀得到 guest `/data` 的人就解得開 |
| Gatekeeper | `com.android.hardware.gatekeeper.nonsecure` | 同上；密碼驗證的節流與狀態都在 guest |
| 認證權杖（HAT） | 指紋 HAL（Kernarium `overlay/fingerprint`）與 Gatekeeper、KeyMint 共用 shared secret | shared secret 由公開常數導出，guest root 能偽造 HAT，綁生物辨識的金鑰形同虛設 |
| 金鑰認證 | Google 公開的「Android Keystore Software Attestation Root」測試金鑰 | 伺服器看得出是軟體實作；沒有屬於這台裝置的身分 |
| RKP | 關閉（沒有佈建過的金鑰） | — |

## 架構

照 Cuttlefish 的做法：`device/google/cuttlefish/host/commands/secure_env` 是 host 端代替 TEE 的程序，跑 KeyMint、Gatekeeper 與 ConfirmationUI 的後端；guest 的 HAL（`guest/hals/keymint/remote`，含 `IRemotelyProvisionedComponent`、`ISecureClock`、`ISharedSecret`）只負責轉送。

- **guest**：拿掉 nonsecure 的 KeyMint 與 Gatekeeper，換成轉送 HAL，傳輸從 virtio-console 改成 vsock（新埠 5565，接在 5564 之後；只有 host CID 2 能連）。Keystore2 與 framework 不動。
- **host（iDroid 的安全環境）**：KeyMint TA、Gatekeeper TA、SharedSecret、SecureClock，在 iOS app 裡、guest RAM 之外執行。指紋 HAL 改由 host 在 Face ID／Touch ID 通過後簽發 HAT。
- **TA 的實作**：AOSP 的 Rust KeyMint TA（`kmr`，Cuttlefish 的 `secure_env/rust` 用的，跟得上最新的 KeyMint 版本），需要 Rust 的 iOS 工具鏈與 BoringSSL；或 C++ 的 `system/keymaster`（Cuttlefish 原本用的，KeyMint 版本可能落後）。S0 先驗證再選。
- **開機資訊**：Cuttlefish 由 u-boot 把作業系統版本寫進 KeyMint 通道；這裡由 host 直接提供（host 知道開的是哪個 release）。

## iOS 能力的對應

| Android 的要求 | iOS 的能力 | 做法 |
|---|---|---|
| 金鑰 blob 的加密根（KEK） | Secure Enclave（只有 P-256）＋鑰匙圈 | KEK 隨機產生，以 Secure Enclave 金鑰用 ECIES 包住，存在鑰匙圈（`ThisDeviceOnly`）：blob 離開這台裝置就解不開 |
| EC P-256 的簽章與 ECDH | Secure Enclave 原生支援 | 這類金鑰直接在 Secure Enclave 產生，連 host 程序也拿不到私鑰 |
| RSA、AES、HMAC、3DES、其他曲線 | Secure Enclave 不支援 | 在 TA 內運算，金鑰以 KEK 保護 |
| 使用者密碼驗證 | — | Gatekeeper TA 在 host，含錯誤次數節流；密碼雜湊以 KEK 保護 |
| 生物辨識 | LocalAuthentication | host 驗證通過才簽發 HAT，guest 偽造不了 |
| 安全時鐘 | 單調時鐘 | SecureClock 在 host |
| 金鑰認證 | Secure Enclave（App Attest 只證明 app，不能證明任意金鑰） | 認證金鑰（P-256，RKP 也只用 P-256）放在 Secure Enclave，見下節 |
| 開機狀態（RootOfTrust） | host 知道 release 與是否開了 root | `verifiedBootKey` 是 fork 簽章金鑰的摘要，開 root 時回報 `UNVERIFIED` |
| StrongBox | 不提供 | Secure Enclave 做不到 StrongBox 要求的 RSA、AES、HMAC |
| 備份與換機 | 鑰匙圈的 `ThisDeviceOnly` 不同步 | 金鑰不跟著備份走，與 Android 的語意相同 |

## 使用者功能

- **匯入自己的金鑰與憑證**：Android 原有的匯入 API（`KeyStore.setEntry`、KeyChain 安裝 PKCS#12）照常可用，金鑰改由 host 保護。iOS 端可以從「檔案」選 PKCS#12，直接交給 Android 的 KeyChain。
- **接自己的認證 PKI**：設定頁「裝置認證」：
  - 預設：每次安裝自己產生一個根，誠實表明是 iDroid。
  - 匯出認證金鑰的 CSR，交給使用者自己的 CA 簽，再匯入憑證鏈：之後的金鑰認證都串到使用者的根，使用者的伺服器只信任自己的根。
  - 重設：換一把新的認證金鑰。
- **自架 RKP（選用）**：rkpd 讀 `remote_provisioning.hostname`，host 實作 `IRemotelyProvisionedComponent`，使用者的伺服器發認證憑證。

## 隔離等級

| 攻擊者 | 結果 |
|---|---|
| guest 使用者空間的 root（KernelSU） | 碰不到：TA 不在 guest RAM，HAT 金鑰在 host，guest 沒有能讀 host 記憶體的介面 |
| 攻破 guest kernel | UML kernel 是 host 程序裡的原生碼，等於攻破 host 程序：同一程序裡的 TA 記憶體讀得到，但 Secure Enclave 裡的金鑰拿不走，只能在被攻破的期間使用。要擋這一層，TA 必須在獨立的程序 |
| 裝置遺失、備份外流 | 鑰匙圈的 `ThisDeviceOnly` 加上 Secure Enclave：拿不走 |

獨立程序：iOS 第三方 app 能開的只有 app extension。ExtensionKit 的 app 自訂擴充點在 iOS 26 上能不能用、能不能常駐並以 XPC 提供服務，S0 要先查證；不行就維持同一程序。

## 升級

舊 guest 的金鑰 blob 是用公開常數加密的，host TA 讀得進來：第一次以新 KeyMint 開機時一次性遷移，用 KEK 重新包好，app 的金鑰不會失效。Gatekeeper 的密碼註冊同樣遷移。

## 階段

| 階段 | 內容 | 驗證 |
|---|---|---|
| S0 | TA 選型（Rust 與 BoringSSL 的 iOS 建置，或 C++ keymaster）、ExtensionKit 查證 | 原型在 Mac 上跑 KeyMint VTS 的子集 |
| S1 | host TA、轉送 HAL、Secure Enclave 包 KEK、host 簽發 HAT、舊 blob 遷移 | `VtsAidlKeyMintTargetTest`、Gatekeeper VTS、BiometricPrompt 回歸；guest root 偽造 HAT 失敗 |
| S2 | Secure Enclave 認證金鑰、每次安裝的根、CSR 匯出與憑證鏈匯入、RootOfTrust | 認證鏈串到測試用的 CA；開 root 時回報 `UNVERIFIED` |
| S3 | 自架 RKP（選用）；獨立程序（若 S0 查證可行） | rkpd 對測試伺服器佈建成功 |
