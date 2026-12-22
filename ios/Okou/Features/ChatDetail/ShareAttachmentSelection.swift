import ChatData
import Foundation
import UniformTypeIdentifiers

/// A single share owns its private copies until the extension finishes or is cancelled.
final class ShareAttachmentSelection: Sendable {
  struct File: Identifiable, Equatable, Sendable {
    let id = UUID()
    let url: URL
    let contentType: String
    let size: Int
    var thumbnail: Data?
    var filename: String { url.lastPathComponent }
  }

  let webURL: URL?
  let files: [File]
  private let directory: URL?

  private init(webURL: URL) {
    self.webURL = webURL
    files = []
    directory = nil
  }

  private init(files: [File], directory: URL) {
    webURL = nil
    self.files = files
    self.directory = directory
  }

  @MainActor
  static func load(_ providers: [NSItemProvider]) async throws -> ShareAttachmentSelection {
    guard (1...10).contains(providers.count) else { throw SelectionError.unsupported }
    // A browser can offer the same link as both a URL and text. Read the URL once,
    // before considering file representations, and never stage a browser's caption.
    let links = providers.filter {
      $0.hasItemConformingToTypeIdentifier(UTType.url.identifier)
        && !$0.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
    }
    if let link = links.first {
      guard links.count == 1,
        providers.allSatisfy({ provider in
          provider === link
            || provider.registeredTypeIdentifiers.allSatisfy {
              UTType($0)?.conforms(to: .plainText) == true
            }
        })
      else { throw SelectionError.unsupported }
      return try await loadWebLink(link)
    }

    let inbox = ShareInbox(
      root: FileManager.default.temporaryDirectory.appending(path: UUID().uuidString))
    let directory = try inbox.stage()
    do {
      var files: [File] = []
      for (index, provider) in providers.enumerated() {
        try Task.checkCancellation()
        guard
          let typeID = provider.registeredTypeIdentifiers.first(where: {
            guard let type = UTType($0) else { return false }
            return type.conforms(to: .data) && !type.conforms(to: .url)
          })
        else { throw SelectionError.unsupported }
        let progress = Progress(totalUnitCount: 1)
        var file: File = try await withTaskCancellationHandler {
          try await withCheckedThrowingContinuation { continuation in
            let receive: @Sendable (URL?, Error?) -> Void = { url, error in
              do {
                if let error { throw error }
                if progress.isCancelled { throw CancellationError() }
                guard let url else { throw SelectionError.unsupported }
                // Provider URLs expire when this callback returns; retain the bytes here.
                try ShareInbox.copy(url, to: directory, index: index)
                let copy = directory.appending(path: String(index)).appending(
                  component: url.lastPathComponent)
                let size = try copy.resourceValues(forKeys: [.fileSizeKey]).fileSize
                guard let size else { throw SelectionError.unsupported }
                let type = UTType(filenameExtension: copy.pathExtension) ?? UTType(typeID)
                continuation.resume(
                  returning: File(
                    url: copy, contentType: type?.preferredMIMEType ?? "application/octet-stream",
                    size: size))
              } catch { continuation.resume(throwing: error) }
            }
            let load = provider.loadFileRepresentation(
              forTypeIdentifier: typeID, completionHandler: receive)
            progress.addChild(load, withPendingUnitCount: 1)
            if progress.isCancelled { load.cancel() }
          }
        } onCancel: {
          progress.cancel()
        }
        if file.contentType.hasPrefix("image/") {
          file.thumbnail = await AttachmentFileImporter.shared.thumbnail(file.url)
        }
        try Task.checkCancellation()
        files.append(file)
      }
      return ShareAttachmentSelection(files: files, directory: inbox.root)
    } catch {
      try? FileManager.default.removeItem(at: inbox.root)
      throw error
    }
  }

  @MainActor
  private static func loadWebLink(_ provider: NSItemProvider) async throws
    -> ShareAttachmentSelection
  {
    try Task.checkCancellation()
    let progress = Progress(totalUnitCount: 1)
    let url: URL = try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { continuation in
        let load = provider.loadObject(ofClass: URL.self) { @Sendable url, error in
          if let error {
            continuation.resume(throwing: error)
          } else if let url {
            continuation.resume(returning: url)
          } else {
            continuation.resume(throwing: SelectionError.unsupported)
          }
        }
        progress.addChild(load, withPendingUnitCount: 1)
        if progress.isCancelled { load.cancel() }
      }
    } onCancel: {
      progress.cancel()
    }
    try Task.checkCancellation()
    guard ["http", "https"].contains(url.scheme?.lowercased() ?? ""),
      url.host()?.isEmpty == false, url.user == nil, url.password == nil
    else { throw SelectionError.unsupported }
    return ShareAttachmentSelection(webURL: url)
  }

  deinit {
    if let directory { try? FileManager.default.removeItem(at: directory) }
  }

  enum SelectionError: LocalizedError {
    case unsupported
    var errorDescription: String? {
      String(
        localized: "Choose one web link or up to 10 files of 512 MB or less each.",
        table: "ShareChat")
    }
  }
}
