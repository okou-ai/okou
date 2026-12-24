import ChatData
import ChatDomain
import Compression
import Foundation

struct ArtifactZipEntry: Hashable, Identifiable, Sendable {
  let path: String
  let filename: String
  let compressionMethod: UInt16
  let compressedSize: Int
  let uncompressedSize: Int
  let localHeaderOffset: Int
  let kind: ChatArtifact.Kind

  var id: String { path }

  var isPreviewable: Bool {
    switch kind {
    case .markdown, .text, .json, .csv, .image, .pdf:
      uncompressedSize <= maximumPreviewBytes
    default:
      false
    }
  }

  var maximumPreviewBytes: Int {
    switch kind {
    case .markdown, .text, .json, .csv: 2 * 1024 * 1024
    case .image, .pdf: 10 * 1024 * 1024
    default: 0
    }
  }
}

struct ArtifactZipArchive: Sendable {
  let fileURL: URL
  let entries: [ArtifactZipEntry]
  // Keep the temporary bytes alive for entry reads, including uncached, preview-only files.
  var previewFile: ChatAttachmentFile?

  func files(matching query: String) -> [ArtifactZipEntry] {
    let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !term.isEmpty else { return entries }
    return entries.filter { $0.path.localizedCaseInsensitiveContains(term) }
  }
}

enum ArtifactZipLimit: LocalizedError {
  case archiveTooLarge
  case tooManyEntries

  var errorDescription: String? {
    switch self {
    case .archiveTooLarge:
      String(localized: "Archives over 32 MB can’t be previewed.", table: "ZipPreview")
    case .tooManyEntries:
      String(localized: "This archive has too many files to preview.", table: "ZipPreview")
    }
  }
}

enum ArtifactZipError: LocalizedError {
  case invalidArchive
  case unsupportedCompression
  case entryTooLarge

  var errorDescription: String? {
    switch self {
    case .invalidArchive: String(localized: "Unable to read this ZIP archive.")
    case .unsupportedCompression: String(localized: "This archive entry cannot be previewed.")
    case .entryTooLarge: String(localized: "This archive entry is too large to preview.")
    }
  }
}

actor ArtifactZipReader {
  static let shared = ArtifactZipReader()
  static let maximumBytes = 32 * 1024 * 1024
  private static let maxEntries = 2_000
  private static let eocdSignature: UInt32 = 0x0605_4b50
  private static let centralDirSignature: UInt32 = 0x0201_4b50
  private static let localHeaderSignature: UInt32 = 0x0403_4b50

  func readArchive(at fileURL: URL) throws -> ArtifactZipArchive {
    try Task.checkCancellation()
    if let size = try fileURL.resourceValues(forKeys: [.fileSizeKey]).fileSize,
      size > Self.maximumBytes
    {
      throw ArtifactZipLimit.archiveTooLarge
    }
    let data = try Data(contentsOf: fileURL, options: .mappedIfSafe)
    let entries = try parseCentralDirectory(data)
    return ArtifactZipArchive(fileURL: fileURL, entries: entries)
  }

  func extract(_ entry: ArtifactZipEntry, from archive: ArtifactZipArchive) throws -> Data {
    try Task.checkCancellation()
    guard entry.isPreviewable, entry.uncompressedSize <= entry.maximumPreviewBytes else {
      throw ArtifactZipError.entryTooLarge
    }
    let data = try Data(contentsOf: archive.fileURL, options: .mappedIfSafe)
    let offset = entry.localHeaderOffset
    guard offset >= 0, offset + 30 <= data.count,
      readUInt32(data, at: offset) == Self.localHeaderSignature
    else {
      throw ArtifactZipError.invalidArchive
    }
    let nameLength = Int(readUInt16(data, at: offset + 26))
    let extraLength = Int(readUInt16(data, at: offset + 28))
    let payloadStart = offset + 30 + nameLength + extraLength
    let payloadEnd = payloadStart + entry.compressedSize
    guard payloadStart >= 0, payloadEnd <= data.count else {
      throw ArtifactZipError.invalidArchive
    }
    let compressed = data.subdata(in: payloadStart..<payloadEnd)
    switch entry.compressionMethod {
    case 0:
      guard compressed.count == entry.uncompressedSize else {
        throw ArtifactZipError.invalidArchive
      }
      return compressed
    case 8:
      return try inflateRawDeflate(compressed, expectedSize: entry.uncompressedSize)
    default:
      throw ArtifactZipError.unsupportedCompression
    }
  }

  private func parseCentralDirectory(_ data: Data) throws -> [ArtifactZipEntry] {
    guard data.count >= 22 else { throw ArtifactZipError.invalidArchive }
    let searchStart = max(0, data.count - 65_557)
    var eocdOffset: Int?
    var cursor = data.count - 22
    while cursor >= searchStart {
      if readUInt32(data, at: cursor) == Self.eocdSignature {
        eocdOffset = cursor
        break
      }
      cursor -= 1
    }
    guard let eocd = eocdOffset else { throw ArtifactZipError.invalidArchive }
    let totalEntries = Int(readUInt16(data, at: eocd + 10))
    let centralSize = Int(readUInt32(data, at: eocd + 12))
    let centralOffset = Int(readUInt32(data, at: eocd + 16))
    guard centralOffset >= 0, centralSize >= 0, centralOffset + centralSize <= data.count else {
      throw ArtifactZipError.invalidArchive
    }

    // Count directory records before filtering so hidden entries also consume the budget.
    guard totalEntries <= Self.maxEntries else { throw ArtifactZipLimit.tooManyEntries }
    var entries: [String: ArtifactZipEntry] = [:]
    var pos = centralOffset
    let end = centralOffset + centralSize
    for _ in 0..<totalEntries {
      try Task.checkCancellation()
      guard pos + 46 <= end, readUInt32(data, at: pos) == Self.centralDirSignature else {
        throw ArtifactZipError.invalidArchive
      }
      let flags = readUInt16(data, at: pos + 8)
      let method = readUInt16(data, at: pos + 10)
      let compressedSize = Int(readUInt32(data, at: pos + 20))
      let uncompressedSize = Int(readUInt32(data, at: pos + 24))
      let nameLength = Int(readUInt16(data, at: pos + 28))
      let extraLength = Int(readUInt16(data, at: pos + 30))
      let commentLength = Int(readUInt16(data, at: pos + 32))
      let localOffset = Int(readUInt32(data, at: pos + 42))
      let nameStart = pos + 46
      let nextPos = nameStart + nameLength + extraLength + commentLength
      guard nextPos <= end else { throw ArtifactZipError.invalidArchive }
      pos = nextPos

      // Skip encrypted entries and unsafe paths.
      guard (flags & 0x01) == 0,
        let rawPath = String(
          data: data.subdata(in: nameStart..<(nameStart + nameLength)), encoding: .utf8),
        let cleanPath = sanitizedEntryPath(rawPath)
      else { continue }

      let filename = (cleanPath as NSString).lastPathComponent
      let probe = ChatArtifact(source: .file(cleanPath), filename: filename)
      entries[cleanPath] = ArtifactZipEntry(
        path: cleanPath, filename: filename, compressionMethod: method,
        compressedSize: compressedSize, uncompressedSize: uncompressedSize,
        localHeaderOffset: localOffset, kind: probe.kind)
    }
    return entries.values.sorted { $0.path.localizedStandardCompare($1.path) == .orderedAscending }
  }

  private func sanitizedEntryPath(_ raw: String) -> String? {
    guard !raw.isEmpty, !raw.hasSuffix("/"), !raw.contains("\0"), !raw.contains("\\"),
      !raw.hasPrefix("/")
    else { return nil }
    let components = raw.split(separator: "/", omittingEmptySubsequences: false)
    guard !components.contains(where: { $0.isEmpty || $0 == "." || $0 == ".." }) else {
      return nil
    }
    if components.first == "__MACOSX" { return nil }
    if let last = components.last, last.hasPrefix("._") { return nil }
    return raw
  }

  private func inflateRawDeflate(_ compressed: Data, expectedSize: Int) throws -> Data {
    guard expectedSize >= 0 else { throw ArtifactZipError.invalidArchive }
    if expectedSize == 0 { return Data() }
    var destination = Data(count: expectedSize)
    let decodedSize = destination.withUnsafeMutableBytes { dstBuffer in
      compressed.withUnsafeBytes { srcBuffer in
        guard let dst = dstBuffer.bindMemory(to: UInt8.self).baseAddress,
          let src = srcBuffer.bindMemory(to: UInt8.self).baseAddress
        else { return 0 }
        return compression_decode_buffer(
          dst, expectedSize, src, compressed.count, nil, COMPRESSION_ZLIB)
      }
    }
    guard decodedSize == expectedSize else { throw ArtifactZipError.invalidArchive }
    return destination
  }

  private func readUInt16(_ data: Data, at offset: Int) -> UInt16 {
    UInt16(data[offset]) | (UInt16(data[offset + 1]) << 8)
  }

  private func readUInt32(_ data: Data, at offset: Int) -> UInt32 {
    UInt32(data[offset])
      | (UInt32(data[offset + 1]) << 8)
      | (UInt32(data[offset + 2]) << 16)
      | (UInt32(data[offset + 3]) << 24)
  }
}
