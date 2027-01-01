import AVFoundation
import ChatData
import ChatDomain
import CoreTransferable
import Foundation
import ImageIO
import Photos
import QuickLookThumbnailing
import Synchronization
import UIKit
import UniformTypeIdentifiers

struct ImportedAttachmentFile: Codable, Equatable, Transferable, Sendable {
  let url: URL
  let filename: String
  let contentType: String
  let size: Int
  let thumbnail: Data?

  static var transferRepresentation: some TransferRepresentation {
    FileRepresentation(importedContentType: .image) { received in
      try await AttachmentFileImporter.shared.copy(received.file)
    }
    FileRepresentation(importedContentType: .movie) { received in
      try await AttachmentFileImporter.shared.copy(received.file)
    }
  }

  func remove() {
    guard url.isFileURL else { return }
    try? FileManager.default.removeItem(at: url.deletingLastPathComponent())
  }
}

/// Copy provider-owned URLs while access is granted; file IO and thumbnail decoding stay off main.
actor AttachmentFileImporter {
  static let shared = AttachmentFileImporter()
  private let temporaryDirectory: URL

  init(temporaryDirectory: URL = FileManager.default.temporaryDirectory) {
    self.temporaryDirectory = temporaryDirectory
  }

  func copy(_ source: URL) async throws -> ImportedAttachmentFile {
    let copied = try Self.copyFile(source, temporaryDirectory: temporaryDirectory)
    guard copied.thumbnail == nil, copied.contentType.hasPrefix("video/") else { return copied }
    let thumbnail = await Self.makeVideoThumbnail(copied.url, maximumPixelSize: 160)
    try Task.checkCancellation()
    return ImportedAttachmentFile(
      url: copied.url, filename: copied.filename, contentType: copied.contentType,
      size: copied.size, thumbnail: thumbnail)
  }

  func canUpload(_ file: ImportedAttachmentFile) -> Bool {
    var url = file.url
    guard url.isFileURL else { return false }
    url.removeAllCachedResourceValues()
    guard
      let values = try? url.resourceValues(forKeys: [
        .isRegularFileKey, .fileSizeKey, .isReadableKey
      ])
    else { return false }
    return values.isRegularFile == true && values.isReadable == true && values.fileSize == file.size
  }

  /// Materialize PhotoKit bytes only while the existing importer validates and retains its copy.
  func photo(_ data: Data, filename: String) throws -> ImportedAttachmentFile {
    try Task.checkCancellation()
    let folder = temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: folder) }
    let source = folder.appending(path: filename)
    try data.write(to: source, options: .atomic)
    return try Self.copyFile(source, temporaryDirectory: temporaryDirectory)
  }

  /// Resolve resources only after Add. Never attach an untrimmed original in place of an edit.
  func video(for asset: PHAsset) async throws -> ImportedAttachmentFile {
    try Task.checkCancellation()
    let resources = PHAssetResource.assetResources(for: asset)
    let current = resources.first { $0.type == .fullSizeVideo }
    let original = resources.first { $0.type == .video }
    guard let resource = current ?? (asset.hasAdjustments ? nil : original) else {
      throw ChatError.invalidContract("This photo or video could not be loaded. Select it again.")
    }
    let manager = PHAssetResourceManager.default()
    let options = PHAssetResourceRequestOptions()
    options.isNetworkAccessAllowed = true
    let type = resource.contentType
    let source = original ?? resource
    let name: String
    if #available(iOS 27, *) {
      if let size = resource.dataSize, size > ChatAttachment.maximumUploadSize {
        throw ChatError.invalidContract("File too large (max 512 MB).")
      }
      name = source.filename ?? "Video"
    } else {
      name = source.originalFilename
    }
    let base = (name as NSString).lastPathComponent
    let filename: String
    if UTType(filenameExtension: (base as NSString).pathExtension) != type,
      let suffix = type.preferredFilenameExtension
    {
      filename = (base as NSString).deletingPathExtension + "." + suffix
    } else {
      filename = base
    }
    return try await video(
      filename: filename, contentType: type,
      start: { receive, finish in
        manager.requestData(
          for: resource, options: options, dataReceivedHandler: receive, completionHandler: finish)
      },
      cancel: { manager.cancelDataRequest($0) })
  }

  /// PhotoKit delivers ordered chunks on a private queue. Write directly to the draft's
  /// protected file, bounding disk use even when the resource size isn't known up front.
  func video(
    filename: String, contentType: UTType,
    start: (
      @escaping @Sendable (Data) -> Void, @escaping @Sendable (Error?) -> Void
    ) -> PHAssetResourceDataRequestID,
    cancel: @escaping @Sendable (PHAssetResourceDataRequestID) -> Void
  ) async throws -> ImportedAttachmentFile {
    try Task.checkCancellation()
    guard !filename.isEmpty, filename.utf16.count <= 255 else {
      throw ChatError.invalidContract("The filename is too long. Rename the file and try again.")
    }
    let directory = try Self.attachmentDirectory(in: temporaryDirectory)
    do {
      let url = directory.appending(component: filename)
      try Data().write(to: url, options: .withoutOverwriting)
      let output = Mutex<FileHandle?>(try FileHandle(forWritingTo: url))
      defer {
        output.withLock { handle in
          try? handle?.close()
          handle = nil
        }
      }
      try await PhotoLibraryRequest<Void>.read(
        cancelOnFailure: true,
        start: { complete in
          let receive: @Sendable (Data) -> Void = { data in
            do {
              try output.withLock { handle in
                guard let handle else { return }
                let end = try handle.offset() + UInt64(data.count)
                guard end <= UInt64(ChatAttachment.maximumUploadSize) else {
                  throw ChatError.invalidContract("File too large (max 512 MB).")
                }
                try handle.write(contentsOf: data)
              }
            } catch { complete(.failure(error)) }
          }
          return start(receive) { error in
            if let error {
              complete(.failure(error))
            } else {
              complete(.success(()))
            }
          }
        }, cancel: cancel)
      let size = try output.withLock { handle in
        guard let file = handle else { throw CocoaError(.fileWriteUnknown) }
        let count = try file.offset()
        guard count > 0 else { throw CocoaError(.fileReadCorruptFile) }
        try file.close()
        handle = nil
        return Int(count)
      }
      try Task.checkCancellation()
      let thumbnail = await Self.makeVideoThumbnail(url, maximumPixelSize: 160)
      try Task.checkCancellation()
      return ImportedAttachmentFile(
        url: url, filename: filename,
        contentType: contentType.preferredMIMEType ?? "application/octet-stream", size: size,
        thumbnail: thumbnail)
    } catch {
      try? FileManager.default.removeItem(at: directory)
      throw error
    }
  }

  @MainActor static func image(
    from provider: NSItemProvider
  ) async throws -> ImportedAttachmentFile {
    let identifier =
      provider.registeredTypeIdentifiers.first {
        UTType($0)?.conforms(to: .image) == true
      } ?? UTType.image.identifier
    let name = provider.suggestedName
    let progress = Progress(totalUnitCount: 1)
    let pending = Mutex<CheckedContinuation<ImportedAttachmentFile, Error>?>(nil)
    return try await withTaskCancellationHandler {
      try Task.checkCancellation()
      return try await withCheckedThrowingContinuation { continuation in
        pending.withLock { $0 = continuation }
        if progress.isCancelled {
          pending.withLock { value in
            defer { value = nil }
            return value
          }?.resume(throwing: CancellationError())
          return
        }
        let loading = provider.loadInPlaceFileRepresentation(
          forTypeIdentifier: identifier
        ) { url, _, error in
          // Cancellation can race a successful provider callback. Claim the
          // result before copying so neither files nor continuations are duplicated.
          guard
            let continuation = pending.withLock({ value in
              defer { value = nil }
              return value
            })
          else { return }
          do {
            if let error { throw error }
            guard let url else { throw CocoaError(.fileReadUnknown) }
            let access = url.startAccessingSecurityScopedResource()
            defer { if access { url.stopAccessingSecurityScopedResource() } }
            guard let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize,
              size <= ChatAttachment.maximumUploadSize
            else { throw ChatError.invalidContract("File too large (max 512 MB).") }
            // Validate in place before making our private copy. Provider-owned URLs
            // are valid during this callback. Preserve encoded bytes and orientation;
            // only the small preview is decoded.
            let source = CGImageSourceCreateWithURL(url as CFURL, nil)
            let type = source.flatMap { CGImageSourceGetType($0) }.flatMap { UTType($0 as String) }
            guard let type, type.conforms(to: .image) else {
              throw ChatError.invalidContract("This image could not be loaded. Copy it again.")
            }
            let base = (name as NSString?)?.lastPathComponent
            let filename: String
            if let base, !base.isEmpty,
              UTType(filenameExtension: (base as NSString).pathExtension) == type
            {
              filename = base
            } else {
              let stem = base.map { ($0 as NSString).deletingPathExtension }
              filename =
                "\(stem.flatMap { $0.isEmpty ? nil : $0 } ?? "Image")"
                + ".\(type.preferredFilenameExtension ?? "img")"
            }
            let file = try Self.copyFile(url, filename: filename, contentType: type)
            if progress.isCancelled {
              file.remove()
              throw CancellationError()
            }
            continuation.resume(returning: file)
          } catch { continuation.resume(throwing: error) }
        }
        progress.addChild(loading, withPendingUnitCount: 1)
        if progress.isCancelled { loading.cancel() }
      }
    } onCancel: {
      progress.cancel()
      pending.withLock { value in
        defer { value = nil }
        return value
      }?.resume(throwing: CancellationError())
    }
  }

  private nonisolated static func attachmentDirectory(in temporaryDirectory: URL) throws -> URL {
    let directory =
      temporaryDirectory
      .appending(path: "OkouAttachments/\(UUID().uuidString)", directoryHint: .isDirectory)
    try FileManager.default.createDirectory(
      at: directory, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
    var mutable = directory
    var backup = URLResourceValues()
    backup.isExcludedFromBackup = true
    try mutable.setResourceValues(backup)
    return directory
  }

  private nonisolated static func copyFile(
    _ source: URL, filename: String? = nil, contentType: UTType? = nil,
    temporaryDirectory: URL = FileManager.default.temporaryDirectory
  ) throws -> ImportedAttachmentFile {
    try Task.checkCancellation()
    let access = source.startAccessingSecurityScopedResource()
    defer { if access { source.stopAccessingSecurityScopedResource() } }
    let directory = try attachmentDirectory(in: temporaryDirectory)
    do {
      var result: ImportedAttachmentFile?
      var failure: Error?
      var coordinationError: NSError?
      NSFileCoordinator().coordinate(readingItemAt: source, error: &coordinationError) { url in
        do {
          let values = try url.resourceValues(forKeys: [
            .isRegularFileKey, .fileSizeKey, .contentTypeKey
          ])
          guard values.isRegularFile == true else {
            throw ChatError.invalidContract("Choose a file rather than a folder.")
          }
          guard let size = values.fileSize, size <= ChatAttachment.maximumUploadSize else {
            throw ChatError.invalidContract("File too large (max 512 MB).")
          }
          let filename = filename ?? source.lastPathComponent
          guard !filename.isEmpty, filename.utf16.count <= 255 else {
            throw ChatError.invalidContract(
              "The filename is too long. Rename the file and try again.")
          }
          let destination = directory.appendingPathComponent(filename)
          try FileManager.default.copyItem(at: url, to: destination)
          let type =
            contentType ?? values.contentType
            ?? UTType(filenameExtension: destination.pathExtension)
          result = ImportedAttachmentFile(
            url: destination, filename: filename,
            contentType: type?.preferredMIMEType ?? "application/octet-stream",
            size: size,
            thumbnail: type?.conforms(to: .image) == true
              ? makeThumbnail(destination, maximumPixelSize: 160) : nil
          )
        } catch { failure = error }
      }
      if let failure { throw failure }
      if let coordinationError { throw coordinationError }
      try Task.checkCancellation()
      guard let result else { throw CocoaError(.fileReadUnknown) }
      return result
    } catch {
      try? FileManager.default.removeItem(at: directory)
      throw error
    }
  }

  func thumbnail(_ url: URL, maximumPixelSize: Int = 160, maximumWidth: Int? = nil) -> Data? {
    Self.makeThumbnail(url, maximumPixelSize: maximumPixelSize, maximumWidth: maximumWidth)
  }

  /// Keep full-resolution bitmap decoding bounded for the native image view.
  func previewImageData(_ url: URL) -> Data? {
    guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
      CGImageSourceGetCount(source) == 1,
      let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
      let width = properties[kCGImagePropertyPixelWidth] as? Int,
      let height = properties[kCGImagePropertyPixelHeight] as? Int,
      width > 0, height > 0, Double(width) * Double(height) <= 16_000_000
    else { return nil }
    return try? Data(contentsOf: url, options: .mappedIfSafe)
  }

  func imageDocument(_ url: URL) -> LocalImageDocument? {
    try? LocalImageDocument(image: url)
  }

  /// The first page or slide of a document as Quick Look draws it, wide enough to fill a
  /// result card's cover from the top.
  func documentCover(_ url: URL, size: CGSize = CGSize(width: 400, height: 1_000)) async -> Data? {
    let request = QLThumbnailGenerator.Request(
      fileAt: url, size: size, scale: 2,
      representationTypes: .thumbnail)
    guard
      let representation = try? await QLThumbnailGenerator.shared.generateBestRepresentation(
        for: request)
    else { return nil }
    return representation.uiImage.jpegData(compressionQuality: 0.85)
  }

  private nonisolated static func makeThumbnail(
    _ url: URL, maximumPixelSize: Int, maximumWidth: Int? = nil
  ) -> Data? {
    guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return nil }
    // ImageIO limits the longer side. A narrow strip preview needs its full
    // width even when the source is a long page.
    var pixels = maximumPixelSize
    if let maximumWidth,
      let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
      let width = properties[kCGImagePropertyPixelWidth] as? Int,
      let height = properties[kCGImagePropertyPixelHeight] as? Int,
      width > 0, height > 0
    {
      let rotated = (properties[kCGImagePropertyOrientation] as? Int ?? 1) >= 5
      let ratio = rotated ? Double(width) / Double(height) : Double(height) / Double(width)
      pixels = Int(min(Double(maximumPixelSize), Double(maximumWidth) * max(1, ratio)).rounded(.up))
    }
    guard
      let image = CGImageSourceCreateThumbnailAtIndex(
        source, 0,
        [
          kCGImageSourceCreateThumbnailFromImageAlways: true,
          kCGImageSourceThumbnailMaxPixelSize: pixels,
          kCGImageSourceCreateThumbnailWithTransform: true,
          kCGImageSourceShouldCacheImmediately: true
        ] as CFDictionary)
    else { return nil }
    let data = NSMutableData()
    guard
      let destination = CGImageDestinationCreateWithData(
        data, UTType.jpeg.identifier as CFString, 1, nil)
    else { return nil }
    CGImageDestinationAddImage(destination, image, nil)
    return CGImageDestinationFinalize(destination) ? data as Data : nil
  }

  private nonisolated static func makeVideoThumbnail(
    _ url: URL, maximumPixelSize: Int
  ) async -> Data? {
    let request = VideoThumbnailGenerator(url, maximumPixelSize: maximumPixelSize)
    guard
      let result = try? await withTaskCancellationHandler(
        operation: {
          try await request.generator.image(at: CMTime(seconds: 0, preferredTimescale: 600))
        },
        onCancel: { request.generator.cancelAllCGImageGeneration() }
      )
    else { return nil }
    let data = NSMutableData()
    guard
      let destination = CGImageDestinationCreateWithData(
        data, UTType.jpeg.identifier as CFString, 1, nil)
    else { return nil }
    CGImageDestinationAddImage(destination, result.image, nil)
    return CGImageDestinationFinalize(destination) ? data as Data : nil
  }
}

private final class VideoThumbnailGenerator: @unchecked Sendable {
  let generator: AVAssetImageGenerator
  init(_ url: URL, maximumPixelSize: Int) {
    let asset = AVURLAsset(url: url, options: [AVURLAssetHTTPCookiesKey: [HTTPCookie]()])
    generator = AVAssetImageGenerator(asset: asset)
    generator.appliesPreferredTrackTransform = true
    generator.maximumSize = CGSize(width: maximumPixelSize, height: maximumPixelSize)
  }
}
