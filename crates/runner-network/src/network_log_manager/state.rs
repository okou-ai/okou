use std::collections::{HashMap, HashSet, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, Weak};

use super::{DnsReadinessCounts, NonTcpTraffic, SourceEvent};
use tokio::sync::Notify;
use tracing::warn;

#[derive(Default)]
pub(super) struct NetworkLogState {
    state: Mutex<State>,
}

#[derive(Default)]
struct State {
    source_paths: HashMap<String, SourceState>,
    // An unread dnsmasq query carries an IP but no assignment or timestamp.
    // Keep only affected pool IPs until their next successful drain.
    undrained_dns: HashSet<String>,
    pending_paths: HashMap<Arc<Path>, PathState>,
    next_generation: u64,
}

// At most 1 KiB of serials per active debug source. A late answer whose
// query has been evicted cannot be attributed and is omitted.
const RECENT_DNS_QUERIES: usize = 256;

// The session owns the producer drain; a registration accepts rows until removed.
pub(super) struct SourceState {
    path: Arc<Path>,
    generation: u64,
    registered_at: runner_host::dmesg::Timestamp,
    pub(super) non_tcp: Arc<NonTcpTraffic>,
    pub(super) writer_backpressure_observed: bool,
    pub(super) readiness: Option<DnsReadinessCounts>,
    dns_queries: Option<VecDeque<u32>>,
    writer_failed: Arc<AtomicBool>,
}

impl SourceState {
    fn matches(&self, path: &Path, generation: u64) -> bool {
        self.generation == generation && self.path.as_ref() == path
    }
}

struct PathState {
    pending: usize,
    notify: Arc<Notify>,
}

impl PathState {
    fn new() -> Self {
        Self {
            pending: 0,
            notify: Arc::new(Notify::new()),
        }
    }
}

pub(super) struct SourceRegistration {
    pub(super) source_ip: String,
    pub(super) path: Arc<Path>,
    pub(super) generation: u64,
    pub(super) writer_failed: Arc<AtomicBool>,
}

pub(super) struct SourceSnapshot {
    pub(super) path: Arc<Path>,
    generation: u64,
    writer_failed: Arc<AtomicBool>,
}

pub(super) struct AcceptedAppend {
    line: String,
    completion: PendingWriteCompletion,
}

impl AcceptedAppend {
    pub(super) fn path(&self) -> &Arc<Path> {
        &self.completion.path
    }

    pub(super) fn line(&self) -> &str {
        &self.line
    }

    pub(super) fn line_len(&self) -> usize {
        self.line.len()
    }

    /// Preserve one accounting lock per normal path batch.
    pub(super) fn complete_batch(mut rows: Vec<Self>, success: bool) {
        let Some(first) = rows.first() else {
            return;
        };
        let state = first.completion.state.upgrade();
        let path = Arc::clone(&first.completion.path);
        let count = rows.len();
        for row in &mut rows {
            let completion = &mut row.completion;
            if !success {
                completion.writer_failed.store(true, Ordering::Release);
            }
            completion.settled = true;
        }
        if let Some(state) = state {
            state.complete_path(path, count);
        }
    }
}

/// Follows an accepted row through the queue and into the blocking append.
/// Drop records failure, never successful persistence.
struct PendingWriteCompletion {
    state: Weak<NetworkLogState>,
    path: Arc<Path>,
    writer_failed: Arc<AtomicBool>,
    settled: bool,
}

impl Drop for PendingWriteCompletion {
    fn drop(&mut self) {
        if self.settled {
            return;
        }
        if !self.writer_failed.swap(true, Ordering::AcqRel) {
            warn!(path = %self.path.display(), "accepted network log write abandoned by its owner");
        }
        if let Some(state) = self.state.upgrade() {
            state.complete_path(Arc::clone(&self.path), 1);
        }
    }
}

impl NetworkLogState {
    // Registry/accounting only: no I/O, await or nested work under this lock.
    fn lock(&self) -> std::sync::MutexGuard<'_, State> {
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    pub(super) fn register_source_ip(
        &self,
        source_ip: String,
        path: PathBuf,
        non_tcp: Arc<NonTcpTraffic>,
    ) -> SourceRegistration {
        let mut state = self.lock();
        state.next_generation += 1;
        let generation = state.next_generation;
        let path: Arc<Path> = path.into();
        let writer_failed = Arc::new(AtomicBool::new(false));
        let capture_dns = !path.as_os_str().is_empty()
            && !state.undrained_dns.contains(&source_ip)
            && !state.source_paths.contains_key(&source_ip);
        if let Some(replaced) = state.source_paths.insert(
            source_ip.clone(),
            SourceState {
                path: Arc::clone(&path),
                generation,
                registered_at: runner_host::dmesg::timestamp_now(),
                non_tcp,
                writer_backpressure_observed: false,
                readiness: None,
                dns_queries: capture_dns.then(VecDeque::new),
                writer_failed: Arc::clone(&writer_failed),
            },
        ) {
            // The previous session can no longer drain this source.
            replaced.non_tcp.partial.store(true, Ordering::Relaxed);
        }
        SourceRegistration {
            source_ip,
            path,
            generation,
            writer_failed,
        }
    }

    #[cfg(any(test, feature = "test-support"))]
    pub(super) fn unregister_source_ip(&self, source_ip: &str) {
        let mut state = self.lock();
        state.source_paths.remove(source_ip);
    }

    #[cfg(test)]
    pub(super) fn source_ip_registered(&self, source_ip: &str) -> bool {
        self.lock().source_paths.contains_key(source_ip)
    }

    #[cfg(test)]
    pub(super) fn source_and_pending_path_share_identity(
        &self,
        source_ip: &str,
        path: &Path,
    ) -> bool {
        let state = self.lock();
        let Some(source) = state.source_paths.get(source_ip) else {
            return false;
        };
        let Some((pending_path, _)) = state.pending_paths.get_key_value(path) else {
            return false;
        };
        Arc::ptr_eq(&source.path, pending_path)
    }

    pub(super) fn observe_source(
        &self,
        source_ip: &str,
        event: SourceEvent,
    ) -> Option<SourceSnapshot> {
        let mut state = self.lock();
        let source = state.source_paths.get_mut(source_ip)?;
        // Account before any writer wait. Correlate DNS in the same registration
        // as the writer snapshot: the IP can be reused before a reply arrives.
        match event {
            SourceEvent::Packet { bytes, emitted_at } => {
                // dmesg -w also replays packets emitted before IP assignment.
                if emitted_at < source.registered_at {
                    return None;
                }
                source.non_tcp.observe_packet(bytes);
            }
            SourceEvent::DnsQuery { serial, readiness } => {
                if readiness && let Some(counts) = &mut source.readiness {
                    counts.query_count = counts.query_count.saturating_add(1);
                }
                let queries = source.dns_queries.as_mut()?;
                if queries.len() == RECENT_DNS_QUERIES {
                    queries.pop_front();
                }
                queries.push_back(serial);
            }
            SourceEvent::DnsResult { serial, readiness } => {
                if readiness && let Some(counts) = &mut source.readiness {
                    counts.result_count = counts.result_count.saturating_add(1);
                }
                // Multiple answers, including CNAME targets, share the serial.
                if !source.dns_queries.as_ref()?.contains(&serial) {
                    return None;
                }
            }
            #[cfg(any(test, feature = "test-support"))]
            SourceEvent::TestRow => {}
        }
        if source.path.as_os_str().is_empty() {
            return None;
        }
        Some(SourceSnapshot {
            path: Arc::clone(&source.path),
            generation: source.generation,
            writer_failed: Arc::clone(&source.writer_failed),
        })
    }

    pub(super) fn try_accept_snapshot(
        self: &Arc<Self>,
        source_ip: &str,
        snapshot: &SourceSnapshot,
        line: String,
    ) -> Option<AcceptedAppend> {
        let mut state = self.lock();
        let source_state = state.source_paths.get(source_ip)?;
        if !source_state.matches(snapshot.path.as_ref(), snapshot.generation) {
            return None;
        }
        let path_state = state
            .pending_paths
            .entry(Arc::clone(&snapshot.path))
            .or_insert_with(PathState::new);
        path_state.pending += 1;
        Some(AcceptedAppend {
            line,
            completion: PendingWriteCompletion {
                state: Arc::downgrade(self),
                path: Arc::clone(&snapshot.path),
                writer_failed: Arc::clone(&snapshot.writer_failed),
                settled: false,
            },
        })
    }

    pub(super) fn mark_writer_backpressure(&self, source_ip: &str, snapshot: &SourceSnapshot) {
        let mut state = self.lock();
        let Some(source_state) = state.source_paths.get_mut(source_ip) else {
            return;
        };
        if !source_state.matches(snapshot.path.as_ref(), snapshot.generation) {
            return;
        }
        source_state.writer_backpressure_observed = true;
    }

    pub(super) fn is_current_session(&self, source_ip: &str, path: &Path, generation: u64) -> bool {
        self.lock()
            .source_paths
            .get(source_ip)
            .is_some_and(|source| source.matches(path, generation))
    }

    pub(super) fn begin_dns_readiness(&self, source_ip: &str, generation: u64) {
        let mut state = self.lock();
        if let Some(source) = state.source_paths.get_mut(source_ip)
            && source.generation == generation
        {
            source.readiness = Some(DnsReadinessCounts::default());
        }
    }

    pub(super) fn finalize_session(
        &self,
        source_ip: &str,
        path: &Path,
        generation: u64,
        dns_drained: bool,
    ) -> Option<SourceState> {
        let mut state = self.lock();
        if state.source_paths.get(source_ip)?.matches(path, generation) {
            if dns_drained {
                state.undrained_dns.remove(source_ip);
            } else {
                state.undrained_dns.insert(source_ip.to_owned());
            }
            state.source_paths.remove(source_ip)
        } else {
            None
        }
    }

    pub(super) async fn flush_path(&self, path: &Path) {
        loop {
            let notified = {
                let state = self.lock();
                let Some(path_state) = state.pending_paths.get(path) else {
                    return;
                };
                path_state.notify.clone().notified_owned()
            };

            tokio::pin!(notified);
            // Register before rechecking pending state so a concurrent final
            // completion cannot notify between the check and the await.
            notified.as_mut().enable();

            {
                let state = self.lock();
                if !state.pending_paths.contains_key(path) {
                    return;
                }
            }

            notified.as_mut().await;
        }
    }

    fn complete_path(&self, path: Arc<Path>, count: usize) {
        if count == 0 {
            return;
        }
        let notify = {
            let mut state = self.lock();
            let Some(path_state) = state.pending_paths.get_mut(path.as_ref()) else {
                warn!(path = %path.display(), "network log write completed for unknown path");
                return;
            };

            if path_state.pending < count {
                warn!(
                    path = %path.display(),
                    pending = path_state.pending,
                    completed = count,
                    "network log pending count below completed count"
                );
                path_state.pending = 0;
            } else {
                path_state.pending -= count;
            }

            if path_state.pending == 0 {
                state
                    .pending_paths
                    .remove(path.as_ref())
                    .map(|state| state.notify)
            } else {
                None
            }
        };

        if let Some(notify) = notify {
            notify.notify_waiters();
        }
    }
}
