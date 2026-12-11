use hyper::Uri;
use runner_types::ids::RunId;
use uuid::Uuid;

pub(super) enum ControlRoute {
    Health,
    MemoryWarm,
    EphemeralTasks,
    Dispatch(RunId),
    Activity(RunId),
    WssTicket(RunId),
}

pub(super) enum IngressRoute {
    Control(ControlRoute),
    SandboxWebSocket(RunId),
}

impl IngressRoute {
    pub(super) fn classify(uri: &Uri, runner_prefix: &str) -> Option<Self> {
        if uri.query().is_some() {
            return None;
        }
        // Keep the raw path so escaped separators and dot segments cannot change routes.
        let path = uri.path().strip_prefix(runner_prefix)?;
        match path {
            "control/health" => return Some(Self::Control(ControlRoute::Health)),
            "control/memory-warm" => return Some(Self::Control(ControlRoute::MemoryWarm)),
            "control/ephemeral-tasks" => return Some(Self::Control(ControlRoute::EphemeralTasks)),
            _ => {}
        }
        if let Some(rest) = path.strip_prefix("control/runs/") {
            let (run, action) = rest.split_once('/')?;
            let run_id = canonical_uuid(run)?.into();
            let control = match action {
                "dispatch" => ControlRoute::Dispatch(run_id),
                "activity" => ControlRoute::Activity(run_id),
                "wss-ticket" => ControlRoute::WssTicket(run_id),
                _ => return None,
            };
            return Some(Self::Control(control));
        }
        let sandbox = path.strip_prefix("sandbox/runs/")?;
        Some(Self::SandboxWebSocket(canonical_uuid(sandbox)?.into()))
    }
}

fn canonical_uuid(segment: &str) -> Option<Uuid> {
    let id = segment.parse::<Uuid>().ok()?;
    (id.as_hyphenated().encode_lower(&mut Uuid::encode_buffer()) == segment).then_some(id)
}
