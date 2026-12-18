//! Cgroup attribution shared by the existing diagnostic emitters.

use super::{EvidenceStatus, MemorySnapshot, OomEvidence, evidence_has_proof};
use crate::diagnostics::WorkloadResourceLimitDiagnostic;

/// Domain attribution, separate from whether the operation itself failed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum OomClassification {
    /// An in-operation kernel victim or local counter identifies the agent domain.
    AgentOomKill,
    /// Reliable counters account for the workload's kills entirely within tools.
    ContainedToolOom,
    /// OOM occurred, but incomplete or inconsistent evidence cannot prove containment.
    UnprovenContainment,
}

impl OomClassification {
    /// Stable names shared by Guest and Runner diagnostics.
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::AgentOomKill => "agent_oom_kill",
            Self::ContainedToolOom => "contained_tool_oom",
            Self::UnprovenContainment => "unproven_containment",
        }
    }
}

/// Bounded numeric summary of verified domain OOM kills and memory footprint
/// for terminal exec logs.
///
/// Missing, unavailable, recreated, or inconsistent snapshots remain `None` so
/// structured log emitters omit them instead of reporting fabricated zeros.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct OomTerminalSummary {
    /// Verified hierarchical OOM-killed task delta in `workload`.
    pub workload_kills: Option<u64>,
    /// Verified local OOM-killed task delta directly in `workload`.
    pub workload_local_kills: Option<u64>,
    /// Verified local OOM-killed task delta in `workload/runtime`.
    pub runtime_local_kills: Option<u64>,
    /// Verified hierarchical OOM-killed task delta in `workload/tools`.
    pub tools_kills: Option<u64>,
    /// Terminal verified `memory.current` bytes in `workload`.
    pub workload_current_bytes: Option<u64>,
    /// Maximum verified `memory.peak` bytes observed in `workload`.
    pub workload_peak_bytes: Option<u64>,
    /// Terminal verified anonymous memory bytes in `workload`.
    pub workload_anon_bytes: Option<u64>,
    /// Terminal verified file-backed memory bytes in `workload`.
    pub workload_file_bytes: Option<u64>,
    /// Terminal verified `memory.current` bytes in `workload/runtime`.
    pub runtime_current_bytes: Option<u64>,
    /// Maximum verified `memory.peak` bytes observed in `workload/runtime`.
    pub runtime_peak_bytes: Option<u64>,
    /// Terminal verified `memory.current` bytes in `workload/tools`.
    pub tools_current_bytes: Option<u64>,
    /// Maximum verified `memory.peak` bytes observed in `workload/tools`.
    pub tools_peak_bytes: Option<u64>,
}

#[derive(Clone, Copy)]
enum SnapshotDomain {
    Workload,
    Runtime,
    Tools,
}

impl SnapshotDomain {
    const fn role(self) -> &'static str {
        match self {
            Self::Workload => "workload",
            Self::Runtime => "runtime",
            Self::Tools => "tools",
        }
    }

    const fn select(self, groups: &[MemorySnapshot; 3]) -> &MemorySnapshot {
        match self {
            Self::Workload => &groups[0],
            Self::Runtime => &groups[1],
            Self::Tools => &groups[2],
        }
    }
}

fn is_verified_snapshot(
    group: &MemorySnapshot,
    expected: &MemorySnapshot,
    role: &str,
    cgroup: &str,
) -> bool {
    group.role == role
        && group.cgroup == cgroup
        && expected.role == role
        && expected.cgroup == cgroup
        && group.inode.is_some()
        && group.inode == expected.inode
        && matches!(
            group.status,
            EvidenceStatus::Available | EvidenceStatus::Partial | EvidenceStatus::Truncated
        )
}

fn kill_delta(
    group: &MemorySnapshot,
    expected: &MemorySnapshot,
    role: &str,
    cgroup: &str,
    local: bool,
) -> Option<u64> {
    if !is_verified_snapshot(group, expected, role, cgroup) {
        return None;
    }
    let (baseline, events, delta, expected_baseline) = if local {
        (
            &group.local_baseline,
            &group.local_events,
            &group.local_delta,
            &expected.local_baseline,
        )
    } else {
        (
            &group.baseline,
            &group.events,
            &group.delta,
            &expected.baseline,
        )
    };
    if baseline.oom_kill != expected_baseline.oom_kill {
        return None;
    }
    let measured = events.oom_kill?.checked_sub(baseline.oom_kill?)?;
    (delta.oom_kill == Some(measured)).then_some(measured)
}

impl OomEvidence {
    /// Whether kernel victims or reliable local counters identify an OOM kill
    /// in the agent's own containment domain during this operation.
    ///
    /// Shell tools run in separately contained `<workload>/tools/tool-*` leaves.
    /// The kernel routinely reclaims those without ending the run, so only the
    /// workload domain itself and its runtime leaf attribute a terminated agent.
    /// Local counters have an independent cgroup identity and baseline, so they
    /// remain proof when bounded kernel records omit the victim. They identify
    /// the domain, not a specific victim PID. Hierarchical tool kills never
    /// attribute a terminated agent.
    pub fn agent_domain_oom_kill(&self) -> bool {
        let workload = self.groups[0].cgroup.as_str();
        let runtime = format!("{workload}/runtime");
        let kernel_victim = self
            .incidents
            .iter()
            .filter(|incident| {
                !matches!(
                    incident.kernel_status,
                    EvidenceStatus::Recreated | EvidenceStatus::Uncorrelated
                )
            })
            .flat_map(|incident| incident.kernel_events.iter())
            .any(|event| {
                event.boottime_us >= self.started_boottime_us
                    && (event.task_cgroup == workload || event.task_cgroup == runtime)
            });
        kernel_victim
            || std::iter::once(&self.groups)
                .chain(self.incidents.iter().map(|incident| &incident.groups))
                .any(|groups| {
                    kill_delta(&groups[0], &self.groups[0], "workload", workload, true)
                        .is_some_and(|delta| delta > 0)
                        || kill_delta(&groups[1], &self.groups[1], "runtime", &runtime, true)
                            .is_some_and(|delta| delta > 0)
                })
    }

    /// Classify only what retained evidence can prove. Missing agent records
    /// alone are not evidence that every workload kill stayed inside tools.
    pub fn classification(&self) -> Option<OomClassification> {
        if !evidence_has_proof(self) {
            return None;
        }
        if self.agent_domain_oom_kill() {
            return Some(OomClassification::AgentOomKill);
        }
        let workload = self.groups[0].cgroup.as_str();
        let runtime = format!("{workload}/runtime");
        let tools = format!("{workload}/tools");
        let workload_kills = kill_delta(
            &self.groups[0],
            &self.groups[0],
            "workload",
            workload,
            false,
        );
        let tools_kills = kill_delta(&self.groups[2], &self.groups[2], "tools", &tools, false);
        let contained = workload_kills.is_some_and(|kills| kills > 0)
            && workload_kills == tools_kills
            && kill_delta(&self.groups[0], &self.groups[0], "workload", workload, true) == Some(0)
            && kill_delta(&self.groups[1], &self.groups[1], "runtime", &runtime, true) == Some(0)
            && kill_delta(&self.groups[1], &self.groups[1], "runtime", &runtime, false) == Some(0);
        Some(if contained {
            OomClassification::ContainedToolOom
        } else {
            OomClassification::UnprovenContainment
        })
    }

    /// Preserve PID exhaustion and any counters the kernel attributed to the
    /// agent's own containment domain.
    pub fn proves_contained_resource_limit(&self, limit: &WorkloadResourceLimitDiagnostic) -> bool {
        let events = &self.groups[0].events;
        self.classification() == Some(OomClassification::ContainedToolOom)
            && limit.pids_max_events == 0
            && events.max == Some(limit.memory_max_events)
            && events.oom == Some(limit.memory_oom_events)
            && events.oom_kill == Some(limit.memory_oom_kill_events)
            && events.oom_group_kill == Some(limit.memory_oom_group_kill_events)
    }

    /// Extract bounded per-domain OOM kill and memory-footprint metrics when
    /// this evidence carries positive OOM proof.
    ///
    /// Monotonic kill deltas and `memory.peak` values take the maximum verified
    /// sample across the terminal snapshot and retained incidents so a late
    /// unavailable read does not discard an earlier correlated incident.
    /// Point-in-time `current`, `anon`, and `file` values come only from a
    /// verified terminal snapshot.
    pub fn terminal_summary(&self) -> Option<OomTerminalSummary> {
        if !evidence_has_proof(self) {
            return None;
        }
        let workload = self.groups[0].cgroup.as_str();
        let runtime = format!("{workload}/runtime");
        let tools = format!("{workload}/tools");
        let max_kill_delta = |domain: SnapshotDomain, cgroup: &str, local: bool| {
            let expected = domain.select(&self.groups);
            std::iter::once(&self.groups)
                .chain(self.incidents.iter().map(|incident| &incident.groups))
                .filter_map(|groups| {
                    kill_delta(
                        domain.select(groups),
                        expected,
                        domain.role(),
                        cgroup,
                        local,
                    )
                })
                .max()
        };
        let max_peak = |domain: SnapshotDomain, cgroup: &str| {
            let expected = domain.select(&self.groups);
            std::iter::once(&self.groups)
                .chain(self.incidents.iter().map(|incident| &incident.groups))
                .filter_map(|groups| {
                    let group = domain.select(groups);
                    is_verified_snapshot(group, expected, domain.role(), cgroup)
                        .then_some(group.peak)
                        .flatten()
                })
                .max()
        };
        let terminal_snapshot = |domain: SnapshotDomain, cgroup: &str| {
            let group = domain.select(&self.groups);
            is_verified_snapshot(group, group, domain.role(), cgroup).then_some(group)
        };
        let workload_terminal = terminal_snapshot(SnapshotDomain::Workload, workload);
        let runtime_terminal = terminal_snapshot(SnapshotDomain::Runtime, &runtime);
        let tools_terminal = terminal_snapshot(SnapshotDomain::Tools, &tools);
        Some(OomTerminalSummary {
            workload_kills: max_kill_delta(SnapshotDomain::Workload, workload, false),
            workload_local_kills: max_kill_delta(SnapshotDomain::Workload, workload, true),
            runtime_local_kills: max_kill_delta(SnapshotDomain::Runtime, &runtime, true),
            tools_kills: max_kill_delta(SnapshotDomain::Tools, &tools, false),
            workload_current_bytes: workload_terminal.and_then(|group| group.current),
            workload_peak_bytes: max_peak(SnapshotDomain::Workload, workload),
            workload_anon_bytes: workload_terminal.and_then(|group| group.anon),
            workload_file_bytes: workload_terminal.and_then(|group| group.file),
            runtime_current_bytes: runtime_terminal.and_then(|group| group.current),
            runtime_peak_bytes: max_peak(SnapshotDomain::Runtime, &runtime),
            tools_current_bytes: tools_terminal.and_then(|group| group.current),
            tools_peak_bytes: max_peak(SnapshotDomain::Tools, &tools),
        })
    }
}

#[cfg(test)]
mod tests;
