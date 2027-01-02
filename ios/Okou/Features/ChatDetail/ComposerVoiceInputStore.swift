import CCState
import ChatData
import Foundation

enum ComposerVoiceInputPhase: Equatable { case idle, starting, recording, processing, saved }

enum ComposerVoiceAudioUpload: Equatable {
  case uploading
  case uploaded(String)
}

/// What the voice controls read.
struct ComposerVoiceInputContent: Equatable {
  var phase = ComposerVoiceInputPhase.idle
  var duration: Double = 0
  var levels: [Float] = []
  var error: String?
  var microphoneDenied = false
  var audioUpload: ComposerVoiceAudioUpload?
  var recordingID: UUID?
  var hasSession = false

  var isWorking: Bool { phase == .starting || phase == .recording || phase == .processing }
  var canUseRecording: Bool { hasSession && recordingID != nil && duration > 0 }
}

/// Capture and upload belong to one draft, including while its view unmounts.
@MainActor
final class ComposerVoiceInputStore {
  typealias Phase = ComposerVoiceInputPhase
  typealias AudioUpload = ComposerVoiceAudioUpload
  typealias Content = ComposerVoiceInputContent

  /// Enough bars for the live waveform across phone and iPad composer widths.
  private static let maxWaveformLevels = 240

  private(set) var phase: Phase {
    get { snapshot.phase }
    set {
      update {
        $0.phase = newValue
        $0.audioUpload = nil
      }
    }
  }
  private(set) var duration: Double {
    get { snapshot.duration }
    set { update { $0.duration = newValue } }
  }
  private(set) var levels: [Float] {
    get { snapshot.levels }
    set { update { $0.levels = newValue } }
  }
  private(set) var error: String? {
    get { snapshot.error }
    set { update { $0.error = newValue } }
  }
  private(set) var microphoneDenied: Bool {
    get { snapshot.microphoneDenied }
    set { update { $0.microphoneDenied = newValue } }
  }
  var isWorking: Bool { snapshot.isWorking }
  weak var composer: ComposerDraftStore?
  private let store: CCState.Store
  private let content: CCState.State<Content>
  /// The full voice state, for the recording tray.
  let value: Computed<Content>
  /// Only the phase, for readers that must not refresh with every audio level.
  let phaseValue: Computed<Phase>
  /// The phase of a composer without voice input.
  static let idlePhase = Computed { _ in Phase.idle }
  private let client: VoiceInputClient
  private let lifecycleTasks: LifecycleTasks
  private let storage: VoiceDraftStorage
  private let capture: any VoiceAudioCapture
  private let didRequireUpgrade: @MainActor (Error) -> Void
  private var session: VoiceDraftSession?
  private var recordingID: UUID? {
    get { snapshot.recordingID }
    set { update { $0.recordingID = newValue } }
  }
  private var generation = UUID()
  private var startingTask: Task<Void, Never>?
  private var startActivation: AsyncStream<Void>.Continuation?
  var isWaitingToStartCapture: Bool { phase == .starting && startActivation != nil }

  func resumePendingStart() { startActivation?.yield(()) }

  private var captureTask: Task<Void, Error>?
  private var preparationTask: Task<String, Error>?
  private var startRequested = false

  init(
    client: VoiceInputClient, storage: VoiceDraftStorage,
    capture: any VoiceAudioCapture = NativeVoiceAudioCapture(),
    store: CCState.Store,
    lifecycleTasks: LifecycleTasks,
    didRequireUpgrade: @escaping @MainActor (Error) -> Void
  ) {
    self.client = client
    self.lifecycleTasks = lifecycleTasks
    self.storage = storage
    self.capture = capture
    self.didRequireUpgrade = didRequireUpgrade
    self.store = store
    let content = CCState.State(Content())
    self.content = content
    value = Computed { get in try get(content) }
    phaseValue = Computed { get in try get(content).phase }
    restore()
  }

  var snapshot: Content {
    do { return try store.get(value) } catch {
      preconditionFailure("Cannot read the voice input graph: \(error)")
    }
  }

  private func update(_ mutation: (inout Content) -> Void) {
    do {
      try store.set(
        content,
        update: { previous in
          var next = previous
          mutation(&next)
          return next
        })
    } catch { preconditionFailure("Cannot update the voice input graph: \(error)") }
  }

  func dismissError() {
    if error != nil { error = nil }
  }

  private var pausedMessage: String {
    String(localized: "Recording paused. Use the saved recording when you're ready.")
  }

  private func report(_ failure: Error) {
    if case NativeVoiceAudioCapture.CaptureError.inputFailed = failure, snapshot.canUseRecording {
      error = pausedMessage
      return
    }
    error =
      failure is URLError
      ? String(localized: "Couldn’t send recording. Try again.")
      : ChatRequestFailure.message(for: failure)
    if (failure as? APIClientError)?.statusCode == 426 { didRequireUpgrade(failure) }
  }

  private func restore() {
    do {
      let session = try VoiceDraftSession(client: client, storage: storage)
      self.session = session
      update { $0.hasSession = true }
      recordingID = session.restoredRecordingID
      duration = session.restoredDuration
      phase = storage.hasRecording ? .saved : .idle
    } catch {
      phase = .saved
      self.error = "Cannot restore this recording. " + error.localizedDescription
    }
  }

  func start() async {
    startRequested = false
    await beginStart()?.value
  }

  /// A system entry may arrive before the new draft's native editor is mounted.
  func requestStart() {
    startRequested = true
    startRequestedInputIfReady()
  }

  func startRequestedInputIfReady() {
    guard startRequested else { return }
    guard phase == .idle, let composer, composer.canEditVoice else {
      startRequested = false
      return
    }
    guard composer.editor.readyForVoiceInput else { return }
    startRequested = false
    _ = beginStart()
  }

  private func beginStart() -> Task<Void, Never>? {
    guard phase == .idle, startingTask == nil, let composer,
      composer.canEditVoice
    else {
      return nil
    }
    guard composer.editor.readyForVoiceInput else {
      error = "Finish editing before starting voice input."
      return nil
    }
    let owner = UUID()
    generation = owner
    phase = .starting
    error = nil
    microphoneDenied = false
    let (activations, activation) = AsyncStream<Void>.makeStream(
      bufferingPolicy: .bufferingNewest(1))
    startActivation = activation
    let starting = Task {
      await begin(
        composer: composer, owner: owner, activations: activations)
      activation.finish()
      if generation == owner {
        startActivation = nil
        startingTask = nil
        if phase == .starting { phase = .idle }
      }
    }
    startingTask = starting
    return starting
  }

  private func begin(
    composer: ComposerDraftStore, owner: UUID,
    activations: AsyncStream<Void>
  ) async {
    guard generation == owner, !Task.isCancelled else { return }
    do {
      guard await canStartCapture(in: composer, activations: activations, owner: owner) else {
        return
      }
      try await capture.requestPermission()
      // Allow can arrive before the scene becomes active again. Keep the same tap,
      // but wait to open the microphone until the composer is back in the foreground.
      guard await canStartCapture(in: composer, activations: activations, owner: owner) else {
        return
      }
      startActivation = nil
      let stream = try await capture.start()
      guard generation == owner, composer.canEditVoice else {
        capture.stop()
        if generation == owner { phase = .idle }
        return
      }
      guard let session else { throw VoiceDraftError.unavailable }
      recordingID = nil
      duration = 0
      levels = []
      captureTask?.cancel()
      captureTask = captureStream(stream, session: session, owner: owner)
      phase = .recording
      composer.editor.dismissMentions()
      composer.editor.workflows.dismiss()
    } catch {
      guard generation == owner else { return }
      capture.stop()
      phase = storage.hasRecording ? .saved : .idle
      if case NativeVoiceAudioCapture.CaptureError.permissionDenied = error {
        microphoneDenied = true
        report(error)
      } else {
        report(NativeVoiceAudioCapture.CaptureError.inputFailed(error))
      }
    }
  }

  private func canStartCapture(
    in composer: ComposerDraftStore, activations: AsyncStream<Void>, owner: UUID
  ) async -> Bool {
    var iterator = activations.makeAsyncIterator()
    while generation == owner, !Task.isCancelled, !composer.isForeground {
      guard await iterator.next() != nil else { return false }
    }
    return generation == owner && !Task.isCancelled && composer.canEditVoice
  }

  /// Create recovery files only once there is audio to save. A stop before the
  /// first buffer (including suspension) then leaves no draft to restore.
  private func captureStream(
    _ stream: AsyncThrowingStream<VoiceAudioChunk, Error>, session: VoiceDraftSession,
    owner: UUID
  ) -> Task<Void, Error> {
    Task { [weak self] in
      var activeID: UUID?
      do {
        for try await chunk in stream where !chunk.pcm.isEmpty {
          let id: UUID
          if let activeID {
            id = activeID
          } else {
            id = try await session.begin()
            activeID = id
          }
          let duration = try await session.append(chunk.pcm, recordingID: id)
          // Suspension drains the final audio; only a cancelled capture stops publishing.
          guard let self, !Task.isCancelled else { return }
          update {
            $0.recordingID = id
            $0.duration = duration
            $0.levels = Array(($0.levels + [chunk.level]).suffix(Self.maxWaveformLevels))
          }
        }
        guard let self, generation == owner, phase == .recording else { return }
        captureTask = nil
        if snapshot.canUseRecording {
          phase = .saved
          error = pausedMessage
        } else {
          phase = .idle
        }
      } catch {
        guard let self, generation == owner else { return }
        capture.stop()
        guard phase == .recording else { throw error }
        captureTask = nil
        phase = storage.hasRecording ? .saved : .idle
        report(error)
      }
    }
  }

}

// Finishing, discarding and suspending an active recording.
extension ComposerVoiceInputStore {
  private func trackDiscard(_ cleanup: Task<Void, Never>?) {
    if let cleanup { lifecycleTasks.track(cleanup) }
  }

  private func insertUploadedRecording(
    _ fileID: String, session: VoiceDraftSession, id: UUID, composer: ComposerDraftStore,
    owner: UUID
  ) async throws {
    guard generation == owner, composer.canEditVoice else { return }
    composer.voicePlayback.rememberDuration(duration, for: fileID)
    update { $0.audioUpload = .uploaded(fileID) }
    composer.insertVoiceClip(fileID, recordingID: id)
    guard !composer.hasLocalFailure else {
      error = "Save the draft on this device before discarding the recording."
      return
    }
    trackDiscard(try await session.discard())
    guard generation == owner else { return }
    recordingID = nil
    phase = .idle
  }

  private func finishAudio(
    session: VoiceDraftSession, id: UUID, composer: ComposerDraftStore, owner: UUID,
    send: (@MainActor () async -> Void)?
  ) async throws {
    _ = await preparationTask?.result
    guard generation == owner, composer.canEditVoice else { return }
    let upload = Task { try await session.uploadClip(recordingID: id) }
    preparationTask = upload
    try await insertUploadedRecording(
      upload.value, session: session, id: id, composer: composer, owner: owner)
    if generation == owner, phase == .idle { await send?() }
  }

  func finish(
    send: (@MainActor () async -> Void)? = nil
  ) async {
    guard phase == .recording || phase == .saved, snapshot.canUseRecording,
      let composer, composer.canEditVoice, let session, let id = recordingID
    else { return }
    let owner = generation
    update {
      $0.phase = .processing
      $0.audioUpload = .uploading
      $0.error = nil
    }
    defer {
      // A remote draft conflict can prevent adding the uploaded clip during HTTP work.
      if generation == owner, phase == .processing { phase = .saved }
    }
    capture.stop()
    do {
      try await captureTask?.value
      captureTask = nil
      try await finishAudio(
        session: session, id: id, composer: composer, owner: owner, send: send)
    } catch {
      guard generation == owner else { return }
      captureTask = nil
      phase = .saved
      report(error)
    }
  }

  func discard() async {
    startRequested = false
    startActivation = nil
    generation = UUID()
    let owner = generation
    phase = .processing
    capture.stop()
    startingTask?.cancel()
    preparationTask?.cancel()
    await startingTask?.value
    _ = await captureTask?.result
    _ = await preparationTask?.result
    guard generation == owner else { return }
    startingTask = nil
    captureTask = nil
    preparationTask = nil
    do {
      if let session { trackDiscard(try await session.discard()) } else { try storage.remove() }
      guard generation == owner else { return }
      error = nil
      recordingID = nil
      restore()
    } catch {
      guard generation == owner else { return }
      phase = .saved
      report(error)
    }
  }

  @discardableResult
  func suspend() -> Task<Void, Never> {
    startRequested = false
    startActivation = nil
    generation = UUID()
    let owner = generation
    capture.stop()
    startingTask?.cancel()
    preparationTask?.cancel()
    let captureTask = captureTask
    guard phase != .idle else { return Task { _ = await captureTask?.result } }
    phase = .processing
    let startingTask = startingTask
    let preparationTask = preparationTask
    return Task { [weak self] in
      await startingTask?.value
      _ = await captureTask?.result
      _ = await preparationTask?.result
      guard let self, generation == owner else { return }
      self.startingTask = nil
      self.captureTask = nil
      self.preparationTask = nil
      phase = storage.hasRecording ? .saved : .idle
    }
  }
}
