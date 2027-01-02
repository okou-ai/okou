import ChatDomain
import Foundation

public enum VoiceDraftError: LocalizedError {
  case unavailable, changed

  public var errorDescription: String? {
    switch self {
    case .unavailable: "Cannot restore this recording. Discard it to start another."
    case .changed: "This recording changed. Reopen the draft and try again."
    }
  }
}

public struct VoiceDraftStorage: Sendable {
  let directory: URL

  public init(directory: URL) { self.directory = directory }

  /// Isolated temporary recording storage for ephemeral composers such as Fork.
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

/// Local recordings survive process exit independently of HTTP work.
/// One composer owns a session; cancellation never removes its recovery files.
public actor VoiceDraftSession {
  public static let sampleRate = 16_000
  private static let maximumBytes = 25 * 1024 * 1024 - 44

  private struct Record: Codable {
    let id: UUID
    var uploadedClipID: String?
  }

  public nonisolated let restoredRecordingID: UUID?
  public nonisolated let restoredDuration: Double
  private let storage: VoiceDraftStorage
  private let client: VoiceInputClient
  private var record: Record?
  private var sampleCount: Int
  private var encoder: VoiceOpusEncoder?
  private var staging: Task<Void, Error>?

  deinit { staging?.cancel() }

  public init(
    client: VoiceInputClient, storage: VoiceDraftStorage
  ) throws {
    self.client = client
    self.storage = storage
    if storage.hasRecording {
      let saved = try JSONDecoder().decode(
        Record.self, from: Data(contentsOf: storage.directory.appendingPathComponent("record.json"))
      )
      let size = try storage.directory.appendingPathComponent("audio.pcm")
        .resourceValues(forKeys: [.fileSizeKey]).fileSize
      // Older drafts can be an hour long. Keep them recoverable. uploadClip
      // checks the current message limit before reading the audio.
      guard let size, size.isMultiple(of: 2), size <= 60 * 60 * Self.sampleRate * 2 else {
        throw VoiceDraftError.unavailable
      }
      if size == 0 {
        // Older clients persisted a draft before the microphone delivered its first frame.
        try storage.remove()
      } else {
        record = saved
      }
      sampleCount = size / 2
    } else {
      sampleCount = 0
    }
    restoredRecordingID = record?.id
    restoredDuration = Double(sampleCount) / Double(Self.sampleRate)
  }

  public func begin() throws -> UUID {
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
    let saved = Record(id: UUID())
    try save(saved)
    record = saved
    sampleCount = 0
    encoder = VoiceOpusEncoder()
    return saved.id
  }

  public func append(_ pcm: Data, recordingID: UUID) throws -> Double {
    guard record?.id == recordingID else { throw VoiceDraftError.changed }
    guard pcm.count.isMultiple(of: 2) else { throw VoiceDraftError.unavailable }
    let remaining = Self.maximumBytes - sampleCount * 2
    let bytes = pcm.prefix(max(0, remaining))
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
      throw ChatError.invalidContract(
        "Voice recordings can contain up to 25 MiB. Your recording is saved.")
    }
    return Double(sampleCount) / Double(Self.sampleRate)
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

  private func stop() {
    staging?.cancel()
    staging = nil
    encoder = nil
  }

  /// The composer owns the discard request across recording session replacements.
  private func discardStaging(recordingID id: UUID) -> Task<Void, Never>? {
    guard record?.id == id else { return nil }
    let needsCleanup = staging != nil || (encoder?.offset ?? 0) > 0
    stop()
    guard needsCleanup, record?.uploadedClipID == nil else { return nil }
    // The worker expires staged packets if cleanup is interrupted.
    return Task { [client] in
      _ = try? await client.uploadPackets(id: id, offset: 0, packets: [], discard: true)
    }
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
    guard sampleCount * 2 <= Self.maximumBytes else {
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

  public func discard() throws -> Task<Void, Never>? {
    try storage.remove()
    let cleanup = record.flatMap { discardStaging(recordingID: $0.id) }
    record = nil
    sampleCount = 0
    return cleanup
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
