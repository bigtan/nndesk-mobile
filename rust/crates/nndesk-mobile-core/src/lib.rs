//! NNDesk 移动端共享内核（`nndesk-mobile-core`）：
//! 聚合 UniFFI 控制面契约、纯主控 Iroh QUIC 传输枢纽、Android Keystore 加密保险库、
//! 自建服账号同账号免密同步、NDK `AMediaCodec` 零拷贝超低延迟硬解与纯 Rust Opus 音频管线。
//!
//! @author kongweiguang

uniffi::setup_scaffolding!();

pub mod account_manager;
pub mod assist_parser;
pub mod error;
pub mod jni_bridge;
pub mod media;
pub mod runtime;
pub mod security_adapter;
pub mod server_client;
pub mod session;
pub mod tools;
pub mod types;

pub use assist_parser::parse_assist_input_standalone;
pub use error::MobileError;
pub use runtime::MobileCoreRuntime;
pub use session::{
    MobileRemoteSession,
    controls::{ascii_char_to_hid_combo, lookup_hid_usage_by_name},
};
pub use tools::{MobileFileTransferClient, MobilePortForwardClient, MobileTerminalClient};
pub use types::*;
