import ChatDomain
import Foundation
import Synchronization

/// Disposable file data owned by one workspace, shared by uploads, cards and previews.
final class ChatFileCache: Sendable {
  private struct Entry {
    let file: ChatAttachmentFile
    let uploaded: Bool
    var access: UInt64
  }

  private struct State {
    var entries: [ChatArtifact.Source: Entry] = [:]
    var voiceDurations: [String: (seconds: TimeInterval, access: UInt64)] = [:]
    // One device upload may outlive its draft even when it exceeds the shared byte budget.
    var largeVideo: ChatAttachmentFile?
    var size = 0
    var clock: UInt64 = 0
    var closed = false
  }

  private let state = Mutex(State())
  private let maximumSize = 256 * 1024 * 1024
  private let maximumCount = 64
  private let maximumVoiceDurations = 256

  func voiceDuration(for id: String) -> TimeInterval? {
    state.withLock { state in
      guard let duration = state.voiceDurations[id] else { return nil }
      state.clock &+= 1
      state.voiceDurations[id]?.access = state.clock
      return duration.seconds
    }
  }

  func rememberVoiceDuration(_ seconds: TimeInterval, for id: String) {
    guard seconds > 0, seconds < Double(Int32.max) else { return }
    state.withLock { state in
      guard !state.closed else { return }
      state.clock &+= 1
      state.voiceDurations[id] = (seconds, state.clock)
      if state.voiceDurations.count > maximumVoiceDurations,
        let oldest = state.voiceDurations.min(by: { $0.value.access < $1.value.access })
      {
        state.voiceDurations[oldest.key] = nil
      }
    }
  }

  func file(for source: ChatArtifact.Source, uploadedOnly: Bool = false) -> ChatAttachmentFile? {
    state.withLock { state in
      guard !state.closed else { return nil }
      if let video = state.largeVideo, let id = video.originalAttachmentID, source == .file(id) {
        if FileManager.default.fileExists(atPath: video.url.path) { return video }
        state.largeVideo = nil
      }
      guard var entry = state.entries[source] else { return nil }
      guard FileManager.default.fileExists(atPath: entry.file.url.path) else {
        state.entries[source] = nil
        state.size -= entry.file.size
        return nil
      }
      guard !uploadedOnly || entry.uploaded else { return nil }
      state.clock &+= 1
      entry.access = state.clock
      state.entries[source] = entry
      return entry.file
    }
  }

  func insert(
    _ file: ChatAttachmentFile, for source: ChatArtifact.Source,
    uploadedKind: ChatArtifact.Kind? = nil
  ) {
    state.withLock { state in
      guard !state.closed else { return }
      if file.size > maximumSize {
        if uploadedKind == .video, file.size <= ChatAttachment.maximumUploadSize {
          state.largeVideo = file
        }
        return
      }
      if let previous = state.entries.removeValue(forKey: source) {
        state.size -= previous.file.size
      }
      state.clock &+= 1
      state.entries[source] = Entry(file: file, uploaded: uploadedKind != nil, access: state.clock)
      state.size += file.size
      while state.size > maximumSize || state.entries.count > maximumCount {
        guard let oldest = state.entries.min(by: { $0.value.access < $1.value.access }) else {
          break
        }
        state.size -= oldest.value.file.size
        state.entries[oldest.key] = nil
      }
    }
  }

  func close() {
    state.withLock { state in
      state.closed = true
      state.largeVideo = nil
      state.entries.removeAll()
      state.voiceDurations.removeAll()
      state.size = 0
    }
  }
}
