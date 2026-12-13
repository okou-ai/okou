//! On-demand machine snapshots shared by all viewers of this node.
use std::io;
use std::time::{Duration, Instant};

use serde_json::{Value, json};
use sysinfo::{Disks, Networks, Pid, ProcessRefreshKind, ProcessesToUpdate, System};
use tokio::io::{AsyncWrite, AsyncWriteExt};
use tokio::sync::Mutex;

use super::http;

const EVERY: Duration = Duration::from_secs(5);

#[derive(Default)]
pub(super) struct Resources(Mutex<Option<Sample>>);

struct Sample {
    system: System,
    network: Networks,
    at: Instant,
    value: Value,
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

fn sample(previous: Option<Sample>) -> Sample {
    let pid = Pid::from_u32(std::process::id());
    let (mut system, mut network, start) = match previous {
        Some(last) if last.at.elapsed() < EVERY * 2 => (last.system, last.network, last.at),
        _ => {
            // CPU and byte rates need two readings even for the first viewer.
            let mut system = System::new();
            let mut network = Networks::new();
            refresh(&mut system, &mut network, pid);
            let start = Instant::now();
            std::thread::sleep(sysinfo::MINIMUM_CPU_UPDATE_INTERVAL);
            (system, network, start)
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
    let disks = Disks::new_with_refreshed_list();
    let home = crate::config::home_dir().unwrap_or_else(|_| "/".into());
    let disk = disks
        .list()
        .iter()
        .filter(|disk| home.starts_with(disk.mount_point()))
        .max_by_key(|disk| disk.mount_point().as_os_str().len());
    let value = json!({
        "host": System::host_name(),
        "os": crate::config::os_version_string(),
        "cores": system.cpus().len(),
        "cpuIdle": (100.0 - system.global_cpu_usage()).clamp(0.0, 100.0).round(),
        "load": System::load_average().one,
        "memoryTotal": system.total_memory(),
        "memoryAvailable": system.available_memory(),
        "diskTotal": disk.map(|d| d.total_space()),
        "diskAvailable": disk.map(|d| d.available_space()),
        "rx": (rx as f64 / seconds).round(),
        "tx": (tx as f64 / seconds).round(),
        "nodeCpu": process.map(|p| (p.cpu_usage()*10.0).round()/10.0),
        "nodeMemory": process.map(|p| p.memory()),
    });
    Sample {
        system,
        network,
        at,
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
        .unwrap_or("Apple GPU");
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
            && let Some(wait) = EVERY.checked_sub(last.at.elapsed())
        {
            return Ok((last.value.clone(), wait));
        }
        let previous = cache.take();
        let (reading, gpu) = tokio::join!(
            tokio::task::spawn_blocking(move || sample(previous)),
            tokio::time::timeout(Duration::from_secs(1), gpu()),
        );
        let mut reading = reading?;
        if let Some(fields) = reading.value.as_object_mut() {
            fields.insert("gpu".into(), gpu.ok().flatten().unwrap_or(Value::Null));
        }
        let wait = EVERY.saturating_sub(reading.at.elapsed());
        let value = reading.value.clone();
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
