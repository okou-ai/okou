// The opt-in feature builds assertion-heavy fixtures for dependent Runner tests.
// Keep these test-only allowances within the fixture module.
#![cfg_attr(
    feature = "test-support",
    allow(
        clippy::unwrap_used,
        clippy::expect_used,
        clippy::panic,
        clippy::indexing_slicing
    )
)]

pub mod active_input_shutdown;
pub mod execution_context;
pub mod guest_control;
pub use raw_http_test_support::raw_http;
pub use runner_host::test_fixtures::ignored_child;

pub use runner_network::ReapGate;

pub fn home_image_cache_key(reuse_key: &str) -> String {
    runner_host::paths::scoped_home_image_cache_key("", "vm0/default", reuse_key, 1024 * 1024)
}

pub fn runner_home_image_cache_dir(paths: &runner_host::paths::RunnerPaths) -> std::path::PathBuf {
    paths.base_dir().join("home-image-cache")
}
