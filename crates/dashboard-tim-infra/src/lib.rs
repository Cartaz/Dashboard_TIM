//! Infrastructure layer for Dashboard TIM:
//! XDG paths, atomic settings/session persistence, SQLite usage storage,
//! MyTIM HTTP API client, pure-Rust Chromium CDP auth, and sync orchestration.

pub mod paths;
pub mod session;
pub mod settings;
pub mod storage;
pub mod sync_service;
pub mod tim_api;
pub mod tim_auth;
