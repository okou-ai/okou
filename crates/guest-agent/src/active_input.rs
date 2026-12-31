//! Guest-agent local active-input state shared by CLI follow-up sinks.

use std::collections::{HashMap, VecDeque};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use api_contracts::generated::routes::runs::current::inner_voice;
use futures_util::future::{Fuse, FutureExt};
use guest_contracts::active_input::{
    ACTIVE_INPUT_CLOSED_DIAGNOSTIC, ActiveInputDecodeError, decode_active_input,
};
use serde_json::Value;
use sha2::{Digest, Sha256};
use tokio::sync::{mpsc, watch};
use tokio::time::{Instant, MissedTickBehavior};
use tokio_util::task::AbortOnDropHandle;
use uuid::Uuid;

use crate::error::AgentError;
use crate::http::HttpClient;
use crate::steered_inputs::SteeredInputDeclarations;

const ACTIVE_INPUT_QUEUE_CAPACITY: usize = 8;
const ACTIVE_INPUT_EVENT_ID_CAPACITY: usize = 1_024;
const SUBSCRIPTION_CHECK_INTERVAL: Duration = Duration::from_secs(5 * 60);

/// Source identity is independent of delivery. Only a tracked whisper has
/// a Chat event to acknowledge, but neither kind is a user message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum InputOrigin {
    User,
    InnerVoice { tracked: bool },
}

/// A user follow-up or an Inner Voice reminder for the running CLI.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ActiveInputFrame {
    pub(crate) origin: InputOrigin,
    /// Source chat-event ID or a local UUID for an ephemeral whisper.
    pub uuid: String,
    /// Follow-up text to deliver to the running CLI process.
    pub text: String,
    /// Optional voice clips to deliver with this frame.
    pub voice: Option<guest_contracts::env::VoiceInput>,
}

impl ActiveInputFrame {
    pub(crate) fn is_ephemeral(&self) -> bool {
        self.origin == InputOrigin::InnerVoice { tracked: false }
    }

    pub(crate) fn client_user_message_id(&self) -> Option<&str> {
        (self.origin == InputOrigin::User).then_some(self.uuid.as_str())
    }

    /// Return the frame identity. Only tracked inputs have a source chat event.
    pub fn event_id(&self) -> &str {
        &self.uuid
    }
}

/// Result returned to the process-control caller for an active-input payload.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ActiveInputControlOutcome {
    /// A new follow-up frame was queued, or a matching, non-failed delivery was
    /// already known.
    ///
    /// A retry acknowledgement does not enqueue another frame. This outcome
    /// alone confirms neither backend delivery nor that active input is open.
    Accepted,
    /// The payload was rejected without being queued.
    Rejected { diagnostic: &'static str },
    /// The payload could not be queued because the active-input backlog is full.
    QueueFull { diagnostic: &'static str },
    /// The payload failed with a control-path error.
    Error { diagnostic: &'static str },
}

/// Classification of a CLI stdout user event during active-input replay filtering.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReplayUserEventAction {
    /// A normal external user event that should continue through event delivery.
    External,
    /// The CLI replayed the run's initial prompt frame.
    InternalInitialPrompt,
    /// The CLI replayed an accepted active-input follow-up frame.
    InternalActiveInput,
    /// A prompt-like user event could not be attributed to known run input.
    UnknownPromptUser,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Lifecycle {
    Open,
    Closing,
    Closed,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PendingState {
    Accepted,
    Writing,
    WritingWithUuidlessReplay,
    Written,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum DeliveryState {
    Queued,
    Writing,
    AwaitingConfirmation,
    Accepted,
    Failed,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ReplayEventUuid<'a> {
    Missing,
    String(&'a str),
    NonString,
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum PromptUserContent {
    Text(String),
    ToolResult,
    Unknown,
}

#[derive(Debug)]
struct PendingInput {
    state: PendingState,
    backend_acknowledged: bool,
    text: String,
}

#[derive(Debug)]
struct Delivery {
    text_digest: Option<[u8; 32]>,
    state: DeliveryState,
}

#[derive(Debug)]
struct ActiveInputState {
    lifecycle: Lifecycle,
    initial_prompt_replay_seen: bool,
    whisper_echoes: HashMap<String, String>,
    observed_result: bool,
    pending_uuid_order: VecDeque<String>,
    pending_by_uuid: HashMap<String, PendingInput>,
    deliveries_by_id: HashMap<String, Delivery>,
}

impl Default for ActiveInputState {
    fn default() -> Self {
        Self {
            lifecycle: Lifecycle::Open,
            initial_prompt_replay_seen: false,
            whisper_echoes: HashMap::new(),
            observed_result: false,
            pending_uuid_order: VecDeque::new(),
            pending_by_uuid: HashMap::new(),
            deliveries_by_id: HashMap::new(),
        }
    }
}

impl ActiveInputState {
    fn has_pending_for_result(&self) -> bool {
        self.pending_by_uuid
            .values()
            .any(|input| !input.backend_acknowledged)
    }

    fn has_writing_delivery(&self) -> bool {
        self.deliveries_by_id
            .values()
            .any(|delivery| delivery.state == DeliveryState::Writing)
    }

    fn insert_pending(&mut self, uuid: String, input: PendingInput) {
        self.pending_uuid_order.push_back(uuid.clone());
        self.pending_by_uuid.insert(uuid, input);
    }

    fn remove_pending_by_uuid(&mut self, uuid: &str) -> bool {
        if self.pending_by_uuid.remove(uuid).is_none() {
            return false;
        }
        if let Some(index) = self
            .pending_uuid_order
            .iter()
            .position(|pending_uuid| pending_uuid == uuid)
        {
            self.pending_uuid_order.remove(index);
        }
        true
    }

    fn remove_replayable_pending_by_uuid(&mut self, uuid: &str) -> bool {
        let Some(input) = self.pending_by_uuid.get(uuid) else {
            return false;
        };
        if matches!(input.state, PendingState::Accepted) {
            return false;
        }
        self.remove_pending_by_uuid(uuid)
    }

    fn remove_replayable_pending_by_text(&mut self, text: &str) -> bool {
        if !self.initial_prompt_replay_seen && !self.observed_result {
            return false;
        }

        let uuid = self
            .pending_uuid_order
            .iter()
            .find(|uuid| {
                self.pending_by_uuid.get(*uuid).is_some_and(|input| {
                    matches!(
                        input.state,
                        PendingState::Writing
                            | PendingState::WritingWithUuidlessReplay
                            | PendingState::Written
                    ) && input.text == text
                })
            })
            .cloned();
        let Some(uuid) = uuid else {
            return false;
        };

        let Some(input) = self.pending_by_uuid.get_mut(&uuid) else {
            return false;
        };
        match input.state {
            PendingState::Writing => {
                input.state = PendingState::WritingWithUuidlessReplay;
                true
            }
            PendingState::WritingWithUuidlessReplay => true,
            PendingState::Written => self.remove_pending_by_uuid(&uuid),
            PendingState::Accepted => false,
        }
    }

    fn remove_oldest_pending_if_delivered(&mut self) -> bool {
        while let Some(uuid) = self.pending_uuid_order.front().cloned() {
            match self.pending_by_uuid.get(&uuid) {
                Some(input)
                    if matches!(
                        input.state,
                        PendingState::WritingWithUuidlessReplay | PendingState::Written
                    ) =>
                {
                    return self.remove_pending_by_uuid(&uuid);
                }
                Some(_) => return false,
                None => {
                    self.pending_uuid_order.pop_front();
                }
            }
        }
        false
    }

    fn mark_pending_written(&mut self, uuid: &str) {
        let should_remove = match self.pending_by_uuid.get_mut(uuid) {
            Some(input) if matches!(input.state, PendingState::WritingWithUuidlessReplay) => true,
            Some(input) => {
                input.state = PendingState::Written;
                false
            }
            None => false,
        };
        if should_remove {
            self.remove_pending_by_uuid(uuid);
        }
    }
}

#[derive(Debug)]
struct ActiveInputInner {
    declarations: SteeredInputDeclarations,
    initial_prompt_uuid: String,
    initial_prompt_text: String,
    tx: mpsc::Sender<ActiveInputFrame>,
    close_tx: watch::Sender<bool>,
    sink_in_flight_tx: watch::Sender<bool>,
    state: Mutex<ActiveInputState>,
}

/// Cloneable control-plane side of active input for one guest-agent run.
///
/// The process-control task uses this handle to accept or reject follow-up user
/// input while CLI execution uses the paired [`ActiveInputWriter`] to consume
/// accepted frames. The controller also classifies CLI stdout user events so
/// internally replayed input can be kept out of outbound event delivery.
#[derive(Debug, Clone)]
pub struct ActiveInputController {
    inner: Arc<ActiveInputInner>,
}

/// Single-consumer CLI follow-up side of active input for one guest-agent run.
///
/// [`crate::cli::execute_cli_with_active_input_for_config`] consumes this writer
/// for the lifetime of one CLI execution. It yields accepted follow-up input
/// frames and observes the same terminal close signal as the paired
/// [`ActiveInputController`].
#[derive(Debug)]
pub struct ActiveInputWriter {
    controller: ActiveInputController,
    rx: mpsc::Receiver<ActiveInputFrame>,
    close_rx: watch::Receiver<bool>,
    subscription_reminder: Fuse<AbortOnDropHandle<String>>,
}

/// Paired active-input state for one guest-agent run.
///
/// The runtime creates a cloneable [`ActiveInputController`] for control-plane
/// requests and a single [`ActiveInputWriter`] for CLI follow-up delivery. Consuming
/// the runtime with [`ActiveInputRuntime::into_writer`] transfers the writer to
/// the CLI execution path.
pub struct ActiveInputRuntime {
    controller: ActiveInputController,
    writer: ActiveInputWriter,
}

/// Derives the deterministic Claude user-frame UUID for the run's initial prompt.
///
/// Claude stream-JSON stdin writers use this UUID when sending the initial
/// prompt, and replay filtering uses the same derivation to identify that
/// echoed prompt in CLI stdout. Callers that need to produce or recognize the
/// initial prompt frame should use this helper instead of duplicating the UUID
/// derivation.
pub fn claude_initial_prompt_uuid(run_id: &str) -> String {
    Uuid::new_v5(
        &Uuid::NAMESPACE_OID,
        format!("vm0:{run_id}:claude-initial-prompt").as_bytes(),
    )
    .to_string()
}

fn active_input_decode_rejection(error: ActiveInputDecodeError) -> ActiveInputControlOutcome {
    let diagnostic = match error {
        ActiveInputDecodeError::InvalidPayload => "active input payload is invalid",
        ActiveInputDecodeError::UnsupportedType => "active input payload type is unsupported",
        ActiveInputDecodeError::EmptyText => "active input text is empty",
        ActiveInputDecodeError::InvalidEventId => "active input event id is invalid",
        ActiveInputDecodeError::NonCanonicalEventId => "active input event id is not canonical",
    };
    ActiveInputControlOutcome::Rejected { diagnostic }
}

fn active_input_text_digest(
    text: &str,
    inner_voice: bool,
    voice: Option<&guest_contracts::env::VoiceInput>,
) -> [u8; 32] {
    let mut digest = Sha256::new();
    digest.update([u8::from(inner_voice)]);
    digest.update(text.len().to_le_bytes());
    digest.update(text);
    if let Some(voice) = voice {
        for field in std::iter::once(&voice.transcribe_prompt).chain(&voice.file_ids) {
            digest.update(field.len().to_le_bytes());
            digest.update(field);
        }
    }
    digest.finalize().into()
}

fn user_message_role_allows_replay(event: &Value) -> bool {
    match event.pointer("/message/role") {
        Some(Value::String(role)) => role == "user",
        Some(_) => false,
        None => true,
    }
}

fn parent_tool_use_allows_replay(event: &Value) -> bool {
    matches!(event.get("parent_tool_use_id"), Some(Value::Null) | None)
}

fn replay_event_uuid(event: &Value) -> ReplayEventUuid<'_> {
    match event.get("uuid") {
        Some(Value::String(uuid)) => ReplayEventUuid::String(uuid),
        Some(_) => ReplayEventUuid::NonString,
        None => ReplayEventUuid::Missing,
    }
}

fn prompt_user_content(event: &Value) -> PromptUserContent {
    let Some(content) = event.pointer("/message/content") else {
        return PromptUserContent::Unknown;
    };
    if let Some(text) = content.as_str() {
        return PromptUserContent::Text(text.to_owned());
    }
    let Some(items) = content.as_array() else {
        return PromptUserContent::Unknown;
    };
    if items.is_empty() {
        return PromptUserContent::Unknown;
    }

    let mut text = String::new();
    let mut saw_text = false;
    let mut saw_tool_result = false;
    for item in items {
        match item.get("type").and_then(Value::as_str) {
            Some("tool_result") => {
                saw_tool_result = true;
            }
            Some("text") => {
                let Some(part) = item.get("text").and_then(Value::as_str) else {
                    return PromptUserContent::Unknown;
                };
                saw_text = true;
                text.push_str(part);
            }
            _ => return PromptUserContent::Unknown,
        }
    }

    match (saw_text, saw_tool_result) {
        (true, false) => PromptUserContent::Text(text),
        (false, true) => PromptUserContent::ToolResult,
        _ => PromptUserContent::Unknown,
    }
}

impl ActiveInputRuntime {
    /// Create an active-input runtime that declares accepted inputs steered.
    ///
    /// The declaration worker runs on the current Tokio runtime.
    pub fn new(run_id: &str, initial_prompt_text: &str, http: HttpClient) -> Self {
        Self::new_internal(
            run_id,
            initial_prompt_text,
            SteeredInputDeclarations::start(run_id, http),
        )
    }

    #[cfg(test)]
    pub(crate) fn new_for_test(run_id: &str, initial_prompt_text: &str) -> Self {
        Self::new_internal(
            run_id,
            initial_prompt_text,
            SteeredInputDeclarations::start_for_test(),
        )
    }

    fn new_internal(
        run_id: &str,
        initial_prompt_text: &str,
        declarations: SteeredInputDeclarations,
    ) -> Self {
        let (tx, rx) = mpsc::channel(ACTIVE_INPUT_QUEUE_CAPACITY);
        let (close_tx, close_rx) = watch::channel(false);
        let (sink_in_flight_tx, _) = watch::channel(false);
        let controller = ActiveInputController {
            inner: Arc::new(ActiveInputInner {
                declarations,
                initial_prompt_uuid: claude_initial_prompt_uuid(run_id),
                initial_prompt_text: initial_prompt_text.to_owned(),
                tx,
                close_tx,
                sink_in_flight_tx,
                state: Mutex::new(ActiveInputState::default()),
            }),
        };
        let writer = ActiveInputWriter {
            controller: controller.clone(),
            rx,
            close_rx,
            subscription_reminder: Fuse::terminated(),
        };
        Self { controller, writer }
    }

    /// Returns a cloneable control-plane handle for this runtime.
    ///
    /// Controllers may be cloned for process-control and event-filtering paths;
    /// they all coordinate with the same single writer owned by this runtime.
    pub fn controller(&self) -> ActiveInputController {
        self.controller.clone()
    }

    /// Transfers the single active-input writer to the CLI execution path.
    ///
    /// The writer is intentionally single-consumer. After this call, the
    /// runtime is consumed and only cloned controllers can continue to handle
    /// control payloads or classify replayed user events.
    pub fn into_writer(self) -> ActiveInputWriter {
        self.writer
    }
}

impl ActiveInputController {
    /// Validates and queues one process-control active-input payload.
    ///
    /// `payload` must be a JSON object with the required string fields `type`,
    /// `eventId`, and `text`. `type` must equal `active-input`, `eventId` must
    /// be a canonical UUID, and `text` must be non-empty. The event ID is the
    /// source chat event; it deduplicates forwards and names the steered
    /// declaration:
    ///
    /// ```json
    /// {"type":"active-input","eventId":"b1e2ad6d-930a-4d51-aa40-7952d54f978b","text":"follow-up prompt"}
    /// ```
    ///
    /// [`ActiveInputControlOutcome::Accepted`] means a new follow-up frame was
    /// queued for the paired writer, or a retry matched the payload of a known
    /// queued, writing, or backend-accepted delivery. Known IDs are checked
    /// before lifecycle state, so such retries remain accepted after closure
    /// without enqueueing another frame. This acknowledgement confirms neither
    /// backend delivery nor that active input is open. Reusing a known ID with
    /// different content or origin, or retrying a failed delivery, is rejected.
    ///
    /// Unsupported or invalid payloads are rejected. New valid event IDs are
    /// rejected as closed when active input is closing or closed.
    /// A bounded backlog returns
    /// [`ActiveInputControlOutcome::QueueFull`] so callers can distinguish
    /// backpressure from validation rejection. Callers should branch on the
    /// outcome variant rather than treating diagnostic text as a stable
    /// protocol. The one exception is
    /// [`ACTIVE_INPUT_CLOSED_DIAGNOSTIC`], which Runner uses to classify the
    /// expected closed-lifecycle race for logging.
    pub fn handle_control_payload(&self, payload: &[u8]) -> ActiveInputControlOutcome {
        let mut payload = match decode_active_input(payload) {
            Ok(payload) => payload,
            Err(error) => return active_input_decode_rejection(error),
        };
        let inner_voice = payload.is_inner_voice();
        let voice = payload.take_voice();
        let (event_id, text) = payload.into_parts();
        let text_digest = active_input_text_digest(&text, inner_voice, voice.as_ref());

        let mut state = self
            .inner
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        if let Some(existing) = state.deliveries_by_id.get(&event_id) {
            if existing
                .text_digest
                .is_some_and(|existing_digest| existing_digest != text_digest)
            {
                return ActiveInputControlOutcome::Rejected {
                    diagnostic: "active input event id was reused with different text",
                };
            }
            return match existing.state {
                DeliveryState::Queued
                | DeliveryState::Writing
                | DeliveryState::AwaitingConfirmation
                | DeliveryState::Accepted => ActiveInputControlOutcome::Accepted,
                DeliveryState::Failed => ActiveInputControlOutcome::Rejected {
                    diagnostic: "active input delivery previously failed",
                },
            };
        }
        if state.lifecycle != Lifecycle::Open {
            return ActiveInputControlOutcome::Rejected {
                diagnostic: ACTIVE_INPUT_CLOSED_DIAGNOSTIC,
            };
        }
        if state.deliveries_by_id.len() >= ACTIVE_INPUT_EVENT_ID_CAPACITY {
            return ActiveInputControlOutcome::QueueFull {
                diagnostic: "active input delivery backlog is full",
            };
        }
        if state.pending_by_uuid.len() >= ACTIVE_INPUT_QUEUE_CAPACITY {
            return ActiveInputControlOutcome::QueueFull {
                diagnostic: "active input queue is full",
            };
        }

        let uuid = event_id.clone();
        let frame = ActiveInputFrame {
            origin: if inner_voice {
                InputOrigin::InnerVoice { tracked: true }
            } else {
                InputOrigin::User
            },
            uuid: uuid.clone(),
            text: text.clone(),
            voice,
        };
        state.insert_pending(
            uuid.clone(),
            PendingInput {
                state: PendingState::Accepted,
                backend_acknowledged: false,
                text,
            },
        );
        state.deliveries_by_id.insert(
            event_id,
            Delivery {
                text_digest: Some(text_digest),
                state: DeliveryState::Queued,
            },
        );

        match self.inner.tx.try_send(frame) {
            Ok(()) => ActiveInputControlOutcome::Accepted,
            Err(mpsc::error::TrySendError::Full(frame)) => {
                state.remove_pending_by_uuid(&frame.uuid);
                state.deliveries_by_id.remove(frame.event_id());
                ActiveInputControlOutcome::QueueFull {
                    diagnostic: "active input queue is full",
                }
            }
            Err(mpsc::error::TrySendError::Closed(frame)) => {
                state.remove_pending_by_uuid(&frame.uuid);
                state.deliveries_by_id.remove(frame.event_id());
                state.lifecycle = Lifecycle::Closed;
                ActiveInputControlOutcome::Rejected {
                    diagnostic: ACTIVE_INPUT_CLOSED_DIAGNOSTIC,
                }
            }
        }
    }

    /// Records a successful RPC ACK before a following result is processed.
    ///
    /// The writer still owns response validation, acceptance and declarations.
    /// This observation only lets result-time closure account for a response
    /// already read from stdout even when the writer has not consumed it yet.
    pub(crate) fn mark_backend_acknowledged(&self, uuid: &str) {
        let mut state = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(input) = state.pending_by_uuid.get_mut(uuid)
            && matches!(input.state, PendingState::Writing)
        {
            input.backend_acknowledged = true;
        }
    }

    fn mark_backend_accepted(
        &self,
        frame: &ActiveInputFrame,
        expects_replay: bool,
    ) -> Result<(), AgentError> {
        if frame.is_ephemeral() {
            return Ok(());
        }
        let event_id = frame.event_id();

        let mut state = self
            .inner
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let delivery = state.deliveries_by_id.get_mut(event_id).ok_or_else(|| {
            AgentError::Execution(
                "accepted active-input delivery is missing from live state".to_string(),
            )
        })?;
        let newly_accepted = delivery.state != DeliveryState::Accepted;
        delivery.state = DeliveryState::Accepted;
        if expects_replay {
            state.mark_pending_written(&frame.uuid);
        } else {
            state.remove_pending_by_uuid(&frame.uuid);
        }
        let still_writing = state.has_writing_delivery();
        drop(state);
        if newly_accepted {
            self.inner.declarations.declare(event_id);
        }
        self.inner.sink_in_flight_tx.send_replace(still_writing);
        Ok(())
    }

    fn mark_backend_failed(&self, frame: &ActiveInputFrame) {
        if frame.is_ephemeral() {
            return;
        }
        let event_id = frame.event_id();
        let mut state = self
            .inner
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        if let Some(delivery) = state.deliveries_by_id.get_mut(event_id) {
            delivery.state = DeliveryState::Failed;
        }
        state.remove_pending_by_uuid(&frame.uuid);
        let still_writing = state.has_writing_delivery();
        drop(state);
        self.inner.sink_in_flight_tx.send_replace(still_writing);
    }

    /// Marks a writer-owned frame as actively being delivered.
    ///
    /// Writers should call this immediately before starting delivery to stdin
    /// or another follow-up sink. Replay filtering only treats writer-owned
    /// input as internally replayable, which prevents stale events from
    /// consuming accepted frames that have not reached the CLI. Unknown UUIDs
    /// are ignored.
    pub fn mark_writing(&self, uuid: &str) {
        let mut state = self
            .inner
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        if let Some(input) = state.pending_by_uuid.get_mut(uuid)
            && matches!(input.state, PendingState::Accepted)
        {
            input.state = PendingState::Writing;
        }
        let delivery_writing = if let Some(delivery) = state.deliveries_by_id.get_mut(uuid) {
            delivery.state = DeliveryState::Writing;
            true
        } else {
            false
        };
        drop(state);
        if delivery_writing {
            self.inner.sink_in_flight_tx.send_replace(true);
        }
    }

    /// Completes the local sink write for a backend that defers acceptance
    /// until later execution progress or a prompt response arrives.
    ///
    /// Transitions `DeliveryState::Writing` to `AwaitingConfirmation` and
    /// clears `sink_in_flight` when no other write is active, while retaining
    /// retry deduplication and queue-capacity accounting until the caller
    /// settles the frame with backend acceptance or failure.
    pub(crate) fn mark_written_pending_confirmation(&self, uuid: &str) {
        let mut state = self
            .inner
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let transitioned = if let Some(delivery) = state.deliveries_by_id.get_mut(uuid)
            && delivery.state == DeliveryState::Writing
        {
            delivery.state = DeliveryState::AwaitingConfirmation;
            true
        } else {
            false
        };
        if !transitioned {
            return;
        }
        let still_writing = state.has_writing_delivery();
        drop(state);
        self.inner.sink_in_flight_tx.send_replace(still_writing);
    }

    /// Return whether any active input participated in this run.
    pub fn has_activity(&self) -> bool {
        !self
            .inner
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .deliveries_by_id
            .is_empty()
    }

    /// Return whether an active-input sink operation is in flight.
    pub fn sink_in_flight(&self) -> bool {
        *self.inner.sink_in_flight_tx.borrow()
    }

    /// Wait until the current active-input sink operation settles.
    pub async fn wait_for_sink_idle(&self) -> Result<(), AgentError> {
        let mut receiver = self.inner.sink_in_flight_tx.subscribe();
        while *receiver.borrow() {
            receiver.changed().await.map_err(|_| {
                AgentError::Execution(
                    "active-input sink progress channel closed unexpectedly".to_string(),
                )
            })?;
        }
        Ok(())
    }

    /// Records that the active-input sink cannot make further progress.
    ///
    /// Callers must first confirm that the backend consumer process exited.
    /// This closes only the local in-flight operation; it does not record
    /// backend acceptance or declare the input steered.
    pub(crate) fn mark_sink_stopped_after_consumer_exit(&self) {
        self.inner.sink_in_flight_tx.send_replace(false);
    }

    /// Send the queued steered declarations and stop the declaration worker.
    ///
    /// Concurrent callers wait for the same worker. Cancelling a wait leaves the
    /// worker available for a later caller to finish waiting.
    pub async fn finalize_steered_declarations(&self) -> Result<(), AgentError> {
        let sink_in_flight = self.sink_in_flight();
        self.inner.declarations.finalize().await;
        if sink_in_flight {
            return Err(AgentError::Execution(
                "active-input sink did not reach quiescence".to_string(),
            ));
        }
        Ok(())
    }

    /// Attempts to close active input after a CLI result event.
    ///
    /// A `true` return means the caller can treat active input as idle for this
    /// result and signals the writer to close when the runtime is still open.
    /// A `false` return means there is still pending input to observe or clear,
    /// or the runtime was already closing or closed.
    ///
    /// This is a result-time idle check, not an unconditional terminal close.
    /// A successful RPC ACK already observed on stdout resolves that frame for
    /// this check even if the writer has not yet consumed the response. Queued
    /// and unacknowledged frames still prevent closure.
    pub fn close_for_result_if_idle(&self) -> bool {
        let mut state = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
        let had_observed_result = state.observed_result;
        state.observed_result = true;
        if state.has_pending_for_result() {
            if !had_observed_result {
                return false;
            }
            // Claude should replay stdin user frames before the follow-up
            // result. If replay is missing, a later result can prove progress
            // for the oldest writer-owned input, not for every queued follow-up.
            if !state.remove_oldest_pending_if_delivered() {
                return false;
            }
            if state.has_pending_for_result() {
                return false;
            }
        }
        match state.lifecycle {
            Lifecycle::Open => {
                state.lifecycle = Lifecycle::Closing;
                let _ = self.inner.close_tx.send(true);
                true
            }
            Lifecycle::Closing | Lifecycle::Closed => false,
        }
    }

    /// Closes active input terminally for this run.
    ///
    /// This wakes the paired writer and causes future
    /// [`ActiveInputWriter::next_frame`] calls to resolve with `None`. For enabled
    /// controllers, new valid active-input event IDs are rejected as closed.
    ///
    /// Existing delivery records are retained. [`Self::handle_control_payload`]
    /// still acknowledges matching retries of queued, writing, or backend-accepted
    /// deliveries without enqueueing another frame or implying backend delivery
    /// or an open runtime. Conflicting text and previously failed deliveries
    /// remain rejected.
    pub fn close_terminal(&self) {
        let mut state = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
        state.lifecycle = Lifecycle::Closed;
        let _ = self.inner.close_tx.send(true);
    }

    fn close_if_result_observed(&self) {
        let mut state = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
        if state.observed_result {
            state.lifecycle = Lifecycle::Closed;
            let _ = self.inner.close_tx.send(true);
        }
    }

    /// Classifies a CLI stdout user event for replay filtering.
    ///
    /// [`ReplayUserEventAction::External`] means the event is external Claude
    /// Code output and should continue through event delivery.
    /// [`ReplayUserEventAction::InternalInitialPrompt`] and
    /// [`ReplayUserEventAction::InternalActiveInput`] mean the event is an
    /// internal echo of input the platform already delivered and should be filtered.
    /// [`ReplayUserEventAction::UnknownPromptUser`] means the event looks like a
    /// prompt-style user event but cannot be attributed to known input, so
    /// callers should handle it conservatively.
    pub fn replay_user_event_action(&self, event: &Value) -> ReplayUserEventAction {
        if event.get("type").and_then(Value::as_str) != Some("user") {
            return ReplayUserEventAction::External;
        }
        if !user_message_role_allows_replay(event) {
            return ReplayUserEventAction::External;
        }
        if !parent_tool_use_allows_replay(event) {
            return ReplayUserEventAction::External;
        }

        let event_uuid = replay_event_uuid(event);
        if let ReplayEventUuid::String(uuid) = event_uuid {
            if uuid == self.inner.initial_prompt_uuid {
                let mut state = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
                state.initial_prompt_replay_seen = true;
                return ReplayUserEventAction::InternalInitialPrompt;
            }

            let mut state = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
            if state.whisper_echoes.contains_key(uuid)
                || state.remove_replayable_pending_by_uuid(uuid)
            {
                return ReplayUserEventAction::InternalActiveInput;
            }
        }

        match prompt_user_content(event) {
            PromptUserContent::Text(text) => {
                let mut state = self.inner.state.lock().unwrap_or_else(|e| e.into_inner());
                if event_uuid == ReplayEventUuid::Missing {
                    if state.remove_replayable_pending_by_text(&text)
                        || state.whisper_echoes.values().any(|hint| hint == &text)
                    {
                        return ReplayUserEventAction::InternalActiveInput;
                    }
                    if !state.observed_result && text == self.inner.initial_prompt_text {
                        state.initial_prompt_replay_seen = true;
                    }
                }
                ReplayUserEventAction::UnknownPromptUser
            }
            PromptUserContent::ToolResult => ReplayUserEventAction::External,
            PromptUserContent::Unknown => ReplayUserEventAction::UnknownPromptUser,
        }
    }
}

impl ActiveInputWriter {
    /// Returns the controller paired with this writer.
    ///
    /// The returned controller clone observes and mutates the same run-scoped
    /// active-input state as this writer.
    pub fn controller(&self) -> ActiveInputController {
        self.controller.clone()
    }

    // Keep the cache read independent of the heartbeat's provider refresh grant.
    // A single task returns at most one reminder and dies with the CLI writer.
    pub(crate) fn watch_subscription_usage(&mut self, http: HttpClient) {
        let period = SUBSCRIPTION_CHECK_INTERVAL;
        let mut ticks = tokio::time::interval_at(Instant::now() + period, period);
        ticks.set_missed_tick_behavior(MissedTickBehavior::Delay);
        self.subscription_reminder = AbortOnDropHandle::new(tokio::spawn(async move {
            loop {
                ticks.tick().await;
                if let Some(prompt) = http.clone().whisper(inner_voice::SUBSCRIPTION_USAGE).await {
                    return prompt;
                }
            }
        }))
        .fuse();
    }

    pub(crate) fn whisper_frame(&self, text: String) -> Option<ActiveInputFrame> {
        let mut state = self
            .controller
            .inner
            .state
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if state.lifecycle != Lifecycle::Open || state.observed_result {
            return None;
        }
        // Claude may echo stdin before the writer observes acceptance.
        // Keep replay filtering separate from tracked user deliveries.
        let uuid = Uuid::new_v4().to_string();
        state.whisper_echoes.insert(uuid.clone(), text.clone());
        Some(ActiveInputFrame {
            origin: InputOrigin::InnerVoice { tracked: false },
            uuid,
            text,
            voice: None,
        })
    }

    // Terminal drains may deliver accepted user input but must never start
    // another prompt for a late recommendation.
    pub(crate) fn try_next_frame(&mut self) -> Option<ActiveInputFrame> {
        if *self.close_rx.borrow() {
            return None;
        }
        self.rx.try_recv().ok()
    }

    /// Waits for the next accepted follow-up frame.
    ///
    /// This writer is the single consumer of frames accepted by the paired
    /// controller. The method returns `None` when active input has been closed
    /// or when no further frames can be received.
    pub async fn next_frame(&mut self) -> Option<ActiveInputFrame> {
        loop {
            if *self.close_rx.borrow() {
                return None;
            }
            tokio::select! {
                biased;
                close = self.close_rx.changed() => {
                    if close.is_err() || *self.close_rx.borrow() {
                        return None;
                    }
                }
                frame = self.rx.recv() => return frame,
                // Give real follow-ups priority. Only a live turn can receive a
                // reminder, never a terminal drain through try_next_frame.
                Ok(prompt) = &mut self.subscription_reminder => {
                    if let Some(frame) = self.whisper_frame(prompt) {
                        return Some(frame);
                    }
                }
            }
        }
    }

    /// Record backend acceptance for a sink whose user frame is replayed.
    pub fn mark_backend_accepted_with_replay(
        &self,
        frame: &ActiveInputFrame,
    ) -> Result<(), AgentError> {
        self.controller.mark_backend_accepted(frame, true)
    }

    /// Record backend acceptance for a sink without user-frame replay.
    pub fn mark_backend_accepted_without_replay(
        &self,
        frame: &ActiveInputFrame,
    ) -> Result<(), AgentError> {
        self.controller.mark_backend_accepted(frame, false)
    }

    /// Mark an active-input sink operation as failed.
    pub fn mark_backend_failed(&self, frame: &ActiveInputFrame) {
        self.controller.mark_backend_failed(frame);
    }

    /// After an explicit steer rejection, let the current run finish or close
    /// immediately if its result already reached the controller.
    pub(super) fn mark_steer_rejected(&self, frame: &ActiveInputFrame) {
        if frame.is_ephemeral() {
            return;
        }
        self.controller.mark_backend_failed(frame);
        self.controller.close_if_result_observed();
    }

    /// Marks a writer-owned frame as actively being delivered by this writer.
    ///
    /// This delegates to [`ActiveInputController::mark_writing`]. After the sink
    /// settles, pair it with the matching backend-acceptance method or
    /// [`Self::mark_backend_failed`] (internal backends with deferred
    /// confirmation release the active write first before final settlement).
    pub fn mark_writing(&self, uuid: &str) {
        self.controller.mark_writing(uuid);
    }

    /// Completes the local sink write for a frame whose backend acceptance will
    /// be confirmed asynchronously by later progress or response events.
    pub(crate) fn mark_written_pending_confirmation(&self, uuid: &str) {
        self.controller.mark_written_pending_confirmation(uuid);
    }

    /// Closes active input terminally through the paired controller.
    pub fn close_terminal(&self) {
        self.controller.close_terminal();
    }
}

#[cfg(test)]
mod tests;
