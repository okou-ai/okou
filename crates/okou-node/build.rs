// Release builds first compile the service, then sign its complete app and
// embed the archive in the distributable CLI. Ordinary builds need no Xcode.
fn main() {
    println!("cargo::rustc-check-cfg=cfg(bundled_agent_tools)");
    println!("cargo::rerun-if-env-changed=OKOU_AGENT_TOOLS");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("linux")
        && let Ok(path) = std::env::var("OKOU_AGENT_TOOLS")
    {
        println!("cargo::rustc-cfg=bundled_agent_tools");
        println!("cargo::rerun-if-changed={path}");
    }
    println!("cargo::rustc-check-cfg=cfg(bundled_node_app)");
    println!("cargo::rerun-if-env-changed=OKOU_NODE_APP_ZIP");
    if let Ok(path) = std::env::var("OKOU_NODE_APP_ZIP") {
        println!("cargo::rerun-if-changed={}", path);
        println!("cargo::rustc-cfg=bundled_node_app");
    }
}
