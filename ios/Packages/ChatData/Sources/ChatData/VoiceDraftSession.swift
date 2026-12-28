import ChatDomain
import Foundation

public enum VoiceDraftError: LocalizedError {
  case unavailable, changed, durationLimit

  public var errorDescription: String? {
    switch self {
    case .unavailable: "Cannot restore this recording. Discard it to start another."
    case .changed: "This recording changed. Reopen the draft and try again."
    case .durationLimit: "The one-hour recording limit was reached. Your recording is saved."
    }
  }
}

public struct VoiceDraftStorage: Sendable {
  let directory: URL

  public init(directory: URL) { self.directory = directory }

  /// Isolated temporary recording storage for ephemeral composers such as For you and Fork.
  /// The directory is created only when recording begins and removed when the draft is discarded.
  public static func ephemeral(id: UUID = UUID()) -> VoiceDraftStorage {
    VoiceDraftStorage(
      directory: FileManager.default.temporaryDirectory
        .appendingPathComponent("OkouVoiceDrafts", isDirectory: true)
        .appendingPathComponent(id.uuidString, isDirectory: true))
  }

  public var hasRecording: Bool {
    FileManager.default.fileExists(atPath: directory.path)
  }

  public func remove() throws {
    if hasRecording { try FileManager.default.removeItem(at: directory) }
  }
}

/// Audio bytes and completed segments survive process exit independently of HTTP work.
/// One composer owns a session; cancellation never removes its recovery files.
public actor VoiceDraftSession {
  public static let sampleRate = 16_000
  private static let segmentSamples = 15 * sampleRate
  private static let overlapSamples = 2 * sampleRate
  private static let maximumBytes = 60 * 60 * sampleRate * 2

  private struct Segment: Codable {
    let endSample: Int
    let transcript: String
    let vadPolicyVersion: String?
  }
  private struct Record: Codable {
    let id: UUID
    let context: VoiceEditorContext
    var asVoiceMessage: Bool?
    var uploadedClipID: String?
    var segments: [Segment] = []
    var text: String?
  }

  public nonisolated let restoredRecordingID: UUID?
  public nonisolated let restoredAsVoiceMessage: Bool
  public nonisolated let restoredDuration: Double
  public var hasPreparedText: Bool { record?.text != nil }
  private let storage: VoiceDraftStorage
  private let client: VoiceInputClient
  private let activityDetection: any VoiceActivityDetection
  private var record: Record?
  private var sampleCount: Int
  private var encoder: VoiceOpusEncoder?
  private var staging: Task<Void, Error>?
  private var pendingDiscards: [UUID: Task<Void, Never>] = [:]

  deinit {
    staging?.cancel()
    for task in pendingDiscards.values { task.cancel() }
  }

  public init(
    client: VoiceInputClient, storage: VoiceDraftStorage,
    activityDetection: any VoiceActivityDetection
  ) throws {
    self.client = client
    self.storage = storage
    self.activityDetection = activityDetection
    if storage.hasRecording {
      var saved = try JSONDecoder().decode(
        Record.self, from: Data(contentsOf: storage.directory.appendingPathComponent("record.json"))
      )
      let size =
        try storage.directory.appendingPathComponent("audio.pcm")
        .resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
      guard size.isMultiple(of: 2), size <= Self.maximumBytes,
        (saved.segments.last?.endSample ?? 0) <= size / 2
      else { throw VoiceDraftError.unavailable }
      // A changed detector must reconsider locally skipped audio, including a
      // cached final text. Later segments depend on that transcript context.
      if let stale = saved.segments.firstIndex(where: {
        $0.vadPolicyVersion != nil && $0.vadPolicyVersion != activityDetection.policyVersion
      }) {
        saved.segments.removeSubrange(stale...)
        saved.text = nil
      }
      record = saved
      sampleCount = size / 2
    } else {
      sampleCount = 0
    }
    restoredAsVoiceMessage = record?.asVoiceMessage == true
    restoredRecordingID = record?.id
    restoredDuration = Double(sampleCount) / Double(Self.sampleRate)
  }

  public func begin(context: VoiceEditorContext, asVoiceMessage: Bool = false) throws -> UUID {
    guard record == nil, !storage.hasRecording else { throw VoiceDraftError.changed }
    try FileManager.default.createDirectory(
      at: storage.directory, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
    var directory = storage.directory
    var values = URLResourceValues()
    values.isExcludedFromBackup = true
    try directory.setResourceValues(values)
    try Data().write(
      to: directory.appendingPathComponent("audio.pcm"),
      options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    let saved = Record(id: UUID(), context: context, asVoiceMessage: asVoiceMessage)
    try save(saved)
    record = saved
    sampleCount = 0
    encoder = asVoiceMessage ? VoiceOpusEncoder() : nil
    return saved.id
  }

  public func append(_ pcm: Data, recordingID: UUID) throws -> Double {
    guard record?.id == recordingID else { throw VoiceDraftError.changed }
    guard pcm.count.isMultiple(of: 2) else { throw VoiceDraftError.unavailable }
    let maximum = record?.asVoiceMessage == true ? 25 * 1024 * 1024 - 44 : Self.maximumBytes
    let remaining = maximum - sampleCount * 2
    let bytes = pcm.prefix(remaining)
    let file = try FileHandle(forWritingTo: storage.directory.appendingPathComponent("audio.pcm"))
    defer { try? file.close() }
    try file.seekToEnd()
    try file.write(contentsOf: bytes)
    sampleCount += bytes.count / 2
    if let encoder {
      do {
        try encoder.append(bytes)
        if staging == nil, encoder.packets.count >= VoiceOpusEncoder.batch {
          staging = Task { [weak self] in
            try await self?.stage(recordingID)
          }
        }
      } catch {
        // The local recording remains usable even if the device codec fails.
        self.encoder = nil
      }
    }
    if bytes.count < pcm.count {
      if record?.asVoiceMessage == true {
        throw ChatError.invalidContract(
          "Voice recordings can contain up to 25 MiB. Your recording is saved.")
      }
      throw VoiceDraftError.durationLimit
    }
    return Double(sampleCount) / Double(Self.sampleRate)
  }

  public func transcribeAvailable(recordingID: UUID, finished: Bool = false) async throws {
    while let current = record, current.id == recordingID {
      let previousEnd = current.segments.last?.endSample ?? 0
      guard previousEnd < sampleCount else { return }
      let start = max(0, previousEnd - Self.overlapSamples)
      let end = min(sampleCount, start + Self.segmentSamples)
      if !finished && end - start < Self.segmentSamples { return }
      let file = try FileHandle(
        forReadingFrom: storage.directory.appendingPathComponent("audio.pcm"))
      let pcm: Data
      do {
        try file.seek(toOffset: UInt64(start * 2))
        pcm = try file.read(upToCount: (end - start) * 2) ?? Data()
        try file.close()
      } catch {
        try? file.close()
        throw error
      }
      // Earlier overlap cannot establish that this segment contains new speech.
      // Preserve the original segment bytes when speech is weak or uncertain.
      let overlap = previousEnd - start
      let mayContainSpeech = try await activityDetection.mayContainSpeech(
        Data(pcm.dropFirst(overlap * 2)))
      try Task.checkCancellation()
      guard record?.id == recordingID,
        (record?.segments.last?.endSample ?? 0) == previousEnd
      else { throw VoiceDraftError.changed }
      let transcript: String
      if mayContainSpeech {
        let previous = String(
          current.segments.map(\.transcript).joined(separator: " ").suffix(1_000))
        transcript = try await client.transcribe(
          pcm: pcm, previousTranscript: previous,
          overlapSeconds: Double(overlap) / Double(Self.sampleRate),
          totalSeconds: Double(sampleCount) / Double(Self.sampleRate), context: current.context)
      } else {
        transcript = ""
      }
      try Task.checkCancellation()
      guard var updated = record, updated.id == recordingID,
        (updated.segments.last?.endSample ?? 0) == previousEnd
      else { throw VoiceDraftError.changed }
      updated.segments.append(
        Segment(
          endSample: end, transcript: transcript,
          vadPolicyVersion: mayContainSpeech ? nil : activityDetection.policyVersion))
      try save(updated)
      record = updated
    }
    throw CancellationError()
  }

  public func finish(recordingID: UUID) async throws -> String {
    try await transcribeAvailable(recordingID: recordingID, finished: true)
    guard let current = record, current.id == recordingID else { throw VoiceDraftError.changed }
    if let text = current.text { return text }
    let text = try await client.polish(current.segments.map(\.transcript))
    try Task.checkCancellation()
    guard var updated = record, updated.id == recordingID else { throw VoiceDraftError.changed }
    updated.text = text
    try save(updated)
    record = updated
    return text
  }

  private func stage(_ id: UUID) async throws {
    while record?.id == id, let encoder,
      encoder.packets.count >= VoiceOpusEncoder.batch + (encoder.finished ? 1 : 0)
    {
      let batch = Array(encoder.packets.prefix(VoiceOpusEncoder.batch))
      let response = try await client.uploadPackets(id: id, offset: encoder.offset, packets: batch)
      try Task.checkCancellation()
      guard record?.id == id, self.encoder === encoder,
        response.offset == encoder.offset + batch.count
      else { throw VoiceDraftError.changed }
      encoder.offset = response.offset
      encoder.packets.removeFirst(batch.count)
    }
    if record?.id == id { staging = nil }
  }

  public func discardStaging(recordingID id: UUID) {
    guard record?.id == id else { return }
    let needsCleanup = staging != nil || (encoder?.offset ?? 0) > 0
    staging?.cancel()
    staging = nil
    encoder = nil
    guard needsCleanup, record?.uploadedClipID == nil else { return }

    // The worker rejects late packets for a discarded recording. Local recovery
    // files and the next recording need not wait for that acknowledgement.
    let cleanupID = UUID()
    let cleanup = Task {
      defer { pendingDiscards[cleanupID] = nil }
      _ = try? await client.uploadPackets(id: id, offset: 0, packets: [], discard: true)
    }
    pendingDiscards[cleanupID] = cleanup
  }

  private func finishUpload(_ id: UUID) async throws -> String? {
    // A failed background PATCH leaves the same prefix queued for explicit send.
    _ = await staging?.result
    try Task.checkCancellation()
    guard record?.id == id else { throw VoiceDraftError.changed }
    if let encoder {
      do { try encoder.append(Data(), final: true) } catch { self.encoder = nil }
    }
    if let encoder {
      let needed = (sampleCount + 104 + 319) / 320 - encoder.offset
      if needed > 0, encoder.packets.count >= needed {
        encoder.packets.removeLast(encoder.packets.count - needed)
        try await stage(id)
        try Task.checkCancellation()
        guard record?.id == id, self.encoder === encoder else { throw VoiceDraftError.changed }
        let response = try await client.uploadPackets(
          id: id, offset: encoder.offset, packets: encoder.packets, samples: sampleCount)
        guard response.offset == encoder.offset + encoder.packets.count, let file = response.fileId
        else { throw VoiceDraftError.changed }
        return file
      }
    }
    return nil
  }

  private func uploadWav() async throws -> String {
    let pcm = try Data(contentsOf: storage.directory.appendingPathComponent("audio.pcm"))
    let url = storage.directory.appendingPathComponent("recording.wav")
    try Self.wav(pcm).write(
      to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    defer { try? FileManager.default.removeItem(at: url) }
    return try await client.uploadClip(file: url)
  }

  public func uploadClip(recordingID: UUID) async throws -> String {
    guard let current = record, current.id == recordingID, sampleCount > 0
    else { throw VoiceDraftError.unavailable }
    guard sampleCount * 2 + 44 <= 25 * 1024 * 1024 else {
      throw ChatError.invalidContract(
        "Voice recordings can contain up to 25 MiB. Your recording is saved.")
    }
    if let id = current.uploadedClipID { return id }
    let uploaded: String?
    do {
      uploaded = try await finishUpload(recordingID)
    } catch let error as APIClientError where error.statusCode == 409 || error.statusCode == 503 {
      // The prefix expired or the deployment has no native R2 binding.
      uploaded = nil
    }
    try Task.checkCancellation()
    guard record?.id == recordingID else { throw VoiceDraftError.changed }
    let id: String
    if let uploaded { id = uploaded } else { id = try await uploadWav() }
    try Task.checkCancellation()
    guard var updated = record, updated.id == recordingID else { throw VoiceDraftError.changed }
    updated.uploadedClipID = id
    try save(updated)
    record = updated
    return id
  }

  public func discard() throws {
    if let id = record?.id { discardStaging(recordingID: id) }
    try storage.remove()
    record = nil
    sampleCount = 0
  }

  private func save(_ value: Record) throws {
    try JSONEncoder().encode(value).write(
      to: storage.directory.appendingPathComponent("record.json"),
      options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
  }

  static func wav(_ pcm: Data) -> Data {
    var result = Data()
    func ascii(_ value: String) { result.append(Data(value.utf8)) }
    func integer<T: FixedWidthInteger>(_ value: T) {
      var little = value.littleEndian
      withUnsafeBytes(of: &little) { result.append(contentsOf: $0) }
    }
    ascii("RIFF")
    integer(UInt32(36 + pcm.count))
    ascii("WAVEfmt ")
    integer(UInt32(16))
    integer(UInt16(1))
    integer(UInt16(1))
    integer(UInt32(sampleRate))
    integer(UInt32(sampleRate * 2))
    integer(UInt16(2))
    integer(UInt16(16))
    ascii("data")
    integer(UInt32(pcm.count))
    result.append(pcm)
    return result
  }
}
