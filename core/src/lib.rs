//! NOOR core: the logic of the app, written in Rust.
//!
//! Kotlin handles Bluetooth and sends the raw bytes here.
//! This crate decides what they mean.
pub mod alert;
pub mod config;
pub mod connection;
pub mod engine;
pub mod ffi;
pub mod filter;
pub mod packet;
