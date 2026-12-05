<!-- @author kongweiguang -->

# nnDesk iOS 客户端预留目录

本目录用于承载 nnDesk iOS / iPadOS 原生客户端工程（SwiftUI + `nndesk-mobile-core` UniFFI Swift 绑定 + `VideoToolbox` 零拷贝硬解 + `AVAudioEngine` 超低延迟音频管线）。

## 共享内核对齐契约

1. **统一控制面与状态机**：直接链接 `../rust/crates/nndesk-mobile-core` 编译产出的 `XCFramework`，与 Android 客户端共享同一套 `nndesk-domain`、`nndesk-protocol`（v3）、`nndesk-application`、`nndesk-transport`（`iroh 1.5` 纯主控 `accept_incoming = false`）、`nndesk-infrastructure`（Keychain 封装 `MasterKeyProvider`）及 `nndesk-media` 纯 Rust Opus 引擎。
2. **协议与账号同步兼容**：握手统一声明 `supports_yuv444 = false`、`supports_hdr10 = false`、`supports_opus_audio = true`、`supports_true_opus = true`，`HandshakeHello.os = DeviceOs::Unknown`；自建服注册上报 `os = "ios", role = "controller"`。
3. **绑定生成命令**：
   ```powershell
   cargo run --manifest-path ../rust/Cargo.toml -p nndesk-uniffi-bindgen -- generate --library <libnndesk_mobile_core.dylib> --language swift --out-dir ./Generated
   ```
