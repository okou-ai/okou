import ChatData
import Foundation

/// Device-local handoff. A directory rename publishes the entire selection at once.
struct ShareInbox: Sendable {
  let root: URL

  static var device: Self? {
    FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: "group.ai.okou.ios")
      .map { Self(root: $0.appending(path: "Library/Caches/SharedAttachments")) }
  }

  func stage() throws -> URL {
    let folder = root.appending(path: ".pending-\(UUID())")
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    return folder
  }

  static func copy(_ source: URL, to folder: URL, index: Int) throws {
    let access = source.startAccessingSecurityScopedResource()
    defer { if access { source.stopAccessingSecurityScopedResource() } }
    let values = try source.resourceValues(forKeys: [
      .isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey
    ])
    guard values.isRegularFile == true, values.isSymbolicLink != true,
      let size = values.fileSize, size <= ChatAttachment.maximumUploadSize
    else { throw CocoaError(.fileReadUnsupportedScheme) }
    let directory = folder.appending(path: String(index))
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
    try FileManager.default.copyItem(
      at: source, to: directory.appending(component: source.lastPathComponent))
  }

  func publish(_ folder: URL) throws {
    try FileManager.default.moveItem(at: folder, to: root.appending(path: UUID().uuidString))
  }

  func discard(_ file: URL) throws {
    let directory = file.deletingLastPathComponent()
    let batch = directory.deletingLastPathComponent()
    guard Int(directory.lastPathComponent) != nil, UUID(uuidString: batch.lastPathComponent) != nil,
      batch.deletingLastPathComponent().standardizedFileURL.path == root.standardizedFileURL.path
    else { throw CocoaError(.fileNoSuchFile) }
    try FileManager.default.removeItem(at: directory)
  }

  @concurrent
  static func pendingFiles() async throws -> [URL] {
    try device?.files() ?? []
  }

  func files(now: Date = Date()) throws -> [URL] {
    let manager = FileManager.default
    guard manager.fileExists(atPath: root.path) else { return [] }
    func children(_ url: URL) throws -> [URL] {
      try manager.contentsOfDirectory(at: url, includingPropertiesForKeys: nil)
        .sorted { $0.path < $1.path }
    }
    var files: [URL] = []
    for batch in try children(root) {
      let pending = batch.lastPathComponent.hasPrefix(".pending-")
      guard pending || UUID(uuidString: batch.lastPathComponent) != nil else { continue }
      let created = try batch.resourceValues(forKeys: [.creationDateKey]).creationDate
      if let created, now.timeIntervalSince(created) > 86_400 {
        try manager.removeItem(at: batch)
      } else if !pending {
        for directory in try children(batch) where Int(directory.lastPathComponent) != nil {
          files += try children(directory)
        }
      }
    }
    return files
  }
}
