//! On-demand machine snapshots shared by all viewers of this node.
use std::io;
use std::time::{Duration, Instant};

use serde_json::{Map, Value, json};
use sysinfo::{Disks, Networks, Pid, ProcessRefreshKind, ProcessesToUpdate, System};
use tokio::io::{AsyncWrite, AsyncWriteExt};
use tokio::sync::Mutex;

use super::http;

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

    pub(super) async fn serve(
        &self,
        io: &mut (impl AsyncWrite + Unpin),
        link: &super::session::LinkKind,
        stream: bool,
    ) -> io::Result<()> {
        // Per-viewer route details must never be stored in the machine cache.
        let with_link = |mut value: Value| {
            if let Some(fields) = value.as_object_mut() {
                fields.insert("link".into(), json!(link));
            }
            value
        };
        if !stream {
            return http::write_json(io, 200, &[], &with_link(self.snapshot().await?.0)).await;
        }
        http::write_head(
            io,
            200,
            &[
                ("Content-Type", "text/event-stream".into()),
                ("Cache-Control", "no-store".into()),
            ],
        )
        .await?;
        let mut last = Value::Null;
        loop {
            let (value, wait) = self.snapshot().await?;
            let value = with_link(value);
            if value != last {
                io.write_all(format!("data: {value}\n\n").as_bytes())
                    .await?;
                last = value;
            } else {
                // Keep idle links alive and notice disconnected readers.
                io.write_all(b": keepalive\n\n").await?;
            }
            io.flush().await?;
            tokio::time::sleep(wait).await;
        }
    }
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
