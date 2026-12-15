//! On-demand machine snapshots shared by all viewers of this node.
use std::io;
use std::sync::Arc;
use std::time::{Duration, Instant};

use bytes::Bytes;
use hyper::header::{self, HeaderValue};
use hyper::{StatusCode, Version};
use serde_json::{Map, Value, json};
use sysinfo::{Disks, Networks, Pid, ProcessRefreshKind, ProcessesToUpdate, System};
use tokio::sync::{Mutex, mpsc};

use super::context::NodeContext;
use super::http::{self, Response, ResponseBody};
use super::session::LinkKind;

const SAMPLE_INTERVAL: Duration = Duration::from_secs(1);
// Mount enumeration and GPU subprocesses are more expensive than reading counters.
const PROBE_INTERVAL: Duration = Duration::from_secs(5);

#[derive(Default)]
pub(super) struct Resources(Mutex<Option<Sample>>);

struct Sample {
    system: System,
    network: Networks,
    at: Instant,
    probed_at: Instant,
    value: Map<String, Value>,
}

fn refresh(system: &mut System, network: &mut Networks, pid: Pid) {
    system.refresh_cpu_usage();
    system.refresh_processes_specifics(
        ProcessesToUpdate::Some(&[pid]),
        true,
        ProcessRefreshKind::nothing().with_cpu().with_memory(),
    );
    network.refresh(true);
}

fn byte_rate(bytes: u64, seconds: f64) -> f64 {
    let per_sec = (bytes as f64 / seconds).round();
    if per_sec.is_finite() { per_sec } else { 0.0 }
}

fn sample(previous: Option<Sample>, probe: bool) -> Sample {
    let pid = Pid::from_u32(std::process::id());
    let (mut system, mut network, start, mut value, probed_at) = match previous {
        Some(last) => (
            last.system,
            last.network,
            last.at,
            last.value,
            last.probed_at,
        ),
        _ => {
            // CPU and byte rates need two readings even for the first viewer.
            let mut system = System::new();
            let mut network = Networks::new();
            refresh(&mut system, &mut network, pid);
            let start = Instant::now();
            std::thread::sleep(sysinfo::MINIMUM_CPU_UPDATE_INTERVAL);
            let mut value = Map::new();
            value.insert("host".into(), json!(System::host_name()));
            value.insert("os".into(), json!(crate::config::os_version_string()));
            (system, network, start, value, start)
        }
    };
    refresh(&mut system, &mut network, pid);
    let at = Instant::now();
    system.refresh_memory();
    let process = system.process(pid);
    let mut rx = 0_u64;
    let mut tx = 0_u64;
    for (name, interface) in &network {
        if name != "lo" && name != "lo0" {
            rx = rx.saturating_add(interface.received());
            tx = tx.saturating_add(interface.transmitted());
        }
    }
    let seconds = at.duration_since(start).as_secs_f64();
    if probe {
        let disks = Disks::new_with_refreshed_list();
        let disk = crate::config::home_dir().ok().and_then(|home| {
            disks
                .list()
                .iter()
                .filter(|disk| home.starts_with(disk.mount_point()))
                .max_by_key(|disk| disk.mount_point().as_os_str().len())
        });
        value.insert("diskTotal".into(), json!(disk.map(|d| d.total_space())));
        value.insert(
            "diskAvailable".into(),
            json!(disk.map(|d| d.available_space())),
        );
    }
    value.insert("cores".into(), json!(system.cpus().len()));
    value.insert(
        "cpuIdle".into(),
        json!(
            (100.0 - system.global_cpu_usage())
                .clamp(0.0, 100.0)
                .round()
        ),
    );
    value.insert("load".into(), json!(System::load_average().one));
    value.insert("memoryTotal".into(), json!(system.total_memory()));
    value.insert("memoryAvailable".into(), json!(system.available_memory()));
    value.insert("rx".into(), json!(byte_rate(rx, seconds)));
    value.insert("tx".into(), json!(byte_rate(tx, seconds)));
    value.insert(
        "nodeCpu".into(),
        json!(process.map(|p| (p.cpu_usage() * 10.0).round() / 10.0)),
    );
    value.insert("nodeMemory".into(), json!(process.map(|p| p.memory())));
    Sample {
        system,
        network,
        at,
        probed_at: if probe { at } else { probed_at },
        value,
    }
}

#[cfg(target_os = "linux")]
async fn gpu() -> Option<Value> {
    let output = tokio::process::Command::new("/usr/bin/nvidia-smi")
        .args([
            "--query-gpu=name,utilization.gpu",
            "--format=csv,noheader,nounits",
        ])
        .kill_on_drop(true)
        .output()
        .await
        .ok()?;
    let text = std::str::from_utf8(&output.stdout).ok()?;
    let (name, busy) = text.lines().next()?.rsplit_once(',')?;
    let idle = 100_u8.checked_sub(busy.trim().parse().ok()?)?;
    Some(json!({"name":name.trim(), "idle":idle}))
}

#[cfg(target_os = "macos")]
async fn gpu() -> Option<Value> {
    let output = tokio::process::Command::new("/usr/sbin/ioreg")
        .args(["-r", "-c", "IOAccelerator", "-l", "-w", "0"])
        .kill_on_drop(true)
        .output()
        .await
        .ok()?;
    let text = std::str::from_utf8(&output.stdout).ok()?;
    let (_, rest) = text.split_once("\"Device Utilization %\"=")?;
    let busy = rest
        .split(|c: char| !c.is_ascii_digit())
        .next()?
        .parse()
        .ok()?;
    let idle = 100_u8.checked_sub(busy)?;
    let name = text
        .split_once("\"model\" = \"")
        .and_then(|(_, v)| v.split('"').next())
        .filter(|model| !model.trim().is_empty())?;
    Some(json!({"name":name, "idle":idle}))
}

#[cfg(not(any(target_os = "macos", target_os = "linux")))]
async fn gpu() -> Option<Value> {
    None
}

impl Resources {
    #[cfg(test)]
    pub(super) async fn is_warm(&self) -> bool {
        self.0.lock().await.is_some()
    }

    async fn snapshot(&self) -> io::Result<(Value, Duration)> {
        let mut cache = self.0.lock().await;
        if let Some(last) = cache.as_ref()
            && let Some(wait) = SAMPLE_INTERVAL.checked_sub(last.at.elapsed())
        {
            return Ok((Value::Object(last.value.clone()), wait));
        }
        let previous = cache
            .take()
            .filter(|last| last.at.elapsed() < PROBE_INTERVAL);
        let probe = previous
            .as_ref()
            .is_none_or(|last| last.probed_at.elapsed() >= PROBE_INTERVAL);
        let reading = tokio::task::spawn_blocking(move || sample(previous, probe));
        let reading = if probe {
            let (reading, gpu) =
                tokio::join!(reading, tokio::time::timeout(Duration::from_secs(1), gpu()));
            let mut reading = reading?;
            reading
                .value
                .insert("gpu".into(), gpu.ok().flatten().unwrap_or(Value::Null));
            reading
        } else {
            reading.await?
        };
        let wait = SAMPLE_INTERVAL.saturating_sub(reading.at.elapsed());
        let value = Value::Object(reading.value.clone());
        *cache = Some(reading);
        Ok((value, wait))
    }

    pub(super) async fn handle(ctx: Arc<NodeContext>, link: LinkKind, stream: bool) -> Response {
        if !stream {
            return match ctx.resources.snapshot().await {
                Ok((value, _)) => http::json_response(StatusCode::OK, &attach_link(value, &link)),
                Err(err) => http::error_response(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "internal",
                    &err.to_string(),
                ),
            };
        }
        let (tx, rx) = mpsc::channel::<io::Result<Bytes>>(1);
        tokio::spawn(async move {
            let mut last = Value::Null;
            loop {
                let sample = tokio::select! {
                    () = tx.closed() => return,
                    result = ctx.resources.snapshot() => result,
                };
                let (value, wait) = match sample {
                    Ok(pair) => pair,
                    Err(err) => {
                        let _ = tx.send(Err(err)).await;
                        return;
                    }
                };
                let value = attach_link(value, &link);
                let frame = if value != last {
                    let bytes = Bytes::from(format!("data: {value}\n\n"));
                    last = value;
                    bytes
                } else {
                    // Keep idle links alive and notice disconnected readers.
                    Bytes::from_static(b": keepalive\n\n")
                };
                if tx.send(Ok(frame)).await.is_err() {
                    return;
                }
                tokio::select! {
                    () = tx.closed() => return,
                    () = tokio::time::sleep(wait) => {}
                }
            }
        });
        // Use HTTP/1.0 so hyper frames the unknown-length SSE stream as
        // close-delimited rather than chunked, preserving raw event framing
        // for tunnel clients.
        let mut response = http::response_with_body(StatusCode::OK, ResponseBody::stream(rx));
        *response.version_mut() = Version::HTTP_10;
        let headers = response.headers_mut();
        headers.insert(
            header::CONTENT_TYPE,
            HeaderValue::from_static("text/event-stream"),
        );
        headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
        response
    }
}

// Per-viewer route details must never be stored in the machine cache.
fn attach_link(mut value: Value, link: &LinkKind) -> Value {
    if let Some(fields) = value.as_object_mut() {
        fields.insert("link".into(), json!(link));
    }
    value
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn byte_rate_always_produces_finite_json_number() {
        assert_eq!(byte_rate(0, 0.0), 0.0);
        assert_eq!(byte_rate(1024, 0.0), 0.0);
        assert_eq!(byte_rate(150, 2.0), 75.0);
        assert!(json!(byte_rate(0, 0.0)).is_number());
        assert!(json!(byte_rate(1024, 0.0)).is_number());
    }
}
