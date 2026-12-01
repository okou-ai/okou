#![cfg(feature = "test-support")]

//! Shared CLI fixtures compiled independently of their integration executables.
//!
//! Enable `test-support` only in development dependencies or an explicit fixture
//! build. Default builds expose no fixture API and activate no dependencies.
//! Guest runtime adapters and process-global setup remain with their test owners.

pub mod child;
pub mod command;
pub mod delivery_image;
#[cfg(unix)]
pub mod directory_permissions;
pub mod http;
pub mod json_fixture;
pub mod mock_build;
pub mod process_session;
pub mod procfs;
pub mod readiness;
pub mod tar_fixture;
pub mod thread;
