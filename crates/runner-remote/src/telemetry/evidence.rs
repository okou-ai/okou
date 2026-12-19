//! Keep the webhook's containment boundary when receiving Guest-owned evidence.
use guest_contracts::{
    managed_task::owned_task_path,
    oom_evidence::{MemorySnapshot, OomEvidence},
};
use uuid::Uuid;

fn valid_number(value: &str) -> bool {
    !value.is_empty() && value.bytes().all(|b| b.is_ascii_digit() || b == b'-')
}

fn workload_path(path: &str, workload: &str) -> bool {
    path.len() <= 256
        && (path == workload
            || owned_task_path(path, workload)
            || path.strip_prefix(workload).is_some_and(|suffix| {
                matches!(suffix, "/runtime" | "/tools")
                    || suffix
                        .strip_prefix("/tools/tool-")
                        .is_some_and(valid_number)
            }))
}

pub(super) fn valid_evidence(evidence: &OomEvidence) -> bool {
    let [main, _, _] = &evidence.groups;
    let workload = &main.cgroup;
    let Some(root) = workload.strip_suffix("/workload") else {
        return false;
    };
    if !root
        .strip_prefix("/vm0-exec/exec-")
        .is_some_and(valid_number)
        || Uuid::parse_str(&evidence.operation_id).is_err()
        || evidence
            .guest_boot_id
            .as_deref()
            .is_some_and(|id| Uuid::parse_str(id).is_err())
        || chrono::DateTime::parse_from_rfc3339(&evidence.sampled_at).is_err()
    {
        return false;
    }
    let valid_groups = |groups: &[MemorySnapshot; 3]| {
        let [work, runtime, tools] = groups;
        work.role == "workload"
            && work.cgroup == *workload
            && runtime.role == "runtime"
            && runtime.cgroup == format!("{workload}/runtime")
            && tools.role == "tools"
            && tools.cgroup == format!("{workload}/tools")
            && groups.iter().all(|group| {
                group.cgroup.len() <= 256
                    && [group.limit.as_deref(), group.initial_limit.as_deref()]
                        .into_iter()
                        .flatten()
                        .all(|limit| limit == "max" || limit.parse::<u64>().is_ok())
            })
    };
    valid_groups(&evidence.groups)
        && evidence.incidents.iter().all(|incident| {
            incident.after_observation
                && incident.before_cleanup
                && incident.id.split_once(':').is_some_and(|(op, ordinal)| {
                    op == evidence.operation_id && matches!(ordinal, "1" | "2" | "3" | "4")
                })
                && chrono::DateTime::parse_from_rfc3339(&incident.captured_at).is_ok()
                && valid_groups(&incident.groups)
                && incident.kernel_events.iter().all(|event| {
                    event.source == "guest"
                        && event.boottime_us >= evidence.started_boottime_us
                        && matches!(
                            event.constraint.as_str(),
                            "CONSTRAINT_NONE"
                                | "CONSTRAINT_MEMCG"
                                | "CONSTRAINT_CPUSET"
                                | "CONSTRAINT_MEMORY_POLICY"
                        )
                        && event.victim_pid > 0
                        && (1..=16).contains(&event.victim_comm.chars().count())
                        && !event.victim_comm.chars().any(char::is_control)
                        && (event.task_cgroup == format!("{root}/control")
                            || workload_path(&event.task_cgroup, workload))
                        && event.oom_cgroup.as_deref().is_none_or(|path| {
                            matches!(path, "/" | "/vm0-exec")
                                || path == root
                                || workload_path(path, workload)
                        })
                })
        })
}
