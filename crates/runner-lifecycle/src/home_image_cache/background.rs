use tokio::sync::watch;

use crate::lifecycle::RunnerMode;

#[derive(Clone, Default)]
pub(super) enum BackgroundGcActivity {
    #[default]
    Unrestricted,
    Running(watch::Receiver<RunnerMode>),
}

impl BackgroundGcActivity {
    pub(super) async fn wait_for_probe(&self) {
        let pause = tokio::time::sleep(super::HOME_CACHE_PRESSURE_PERIOD);
        match self {
            Self::Unrestricted => pause.await,
            Self::Running(mode) => {
                let mut mode = mode.clone();
                tokio::select! {
                    _ = pause => {}
                    _ = mode.changed() => {}
                }
            }
        }
    }

    pub(super) fn is_active(&self) -> bool {
        match self {
            Self::Unrestricted => true,
            Self::Running(mode) => {
                // A drain/resume round trip invalidates an old request even if
                // the watch coalesces both transitions to a Running value.
                let current = mode.borrow();
                *current == RunnerMode::Running && !mode.has_changed().unwrap_or(true)
            }
        }
    }
}
