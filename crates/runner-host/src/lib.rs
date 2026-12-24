//! Runner host filesystem, process registry, local control IPC, locks, paths, and logging primitives.

mod blocking;
mod directory_entry;

pub mod bounded_command;
pub mod byte_size;
pub mod child_cleanup;
pub mod cleanup_progress;
pub mod dmesg;
pub mod error;
pub mod gc;
pub mod home_observation;
pub mod host;
pub mod host_env;
pub mod host_file;
pub mod host_memory;
pub mod idle_prune_control;
pub mod ingress_service_status;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub mod inotify;
pub mod live_runner_instances;
pub mod lock;
pub mod log_file;
pub mod parent_death;
pub mod paths;
pub mod private_fs;
pub mod process;
pub mod runner_dirname;
pub mod runner_ingress_socket;
pub mod runner_process_identity;
pub mod service;
pub mod state_file;

#[cfg(test)]
mod test_support;

#[cfg(any(test, feature = "test-support"))]
pub mod test_fixtures;

pub use error::{HostError, HostResult};
