import Foundation

/// The iOS client uploads one mono 16 kHz PCM WAV plus the voice API's JSON form fields.
public struct FixtureVoiceSegment {
  public let file: Data
  public let options: Data
  public let editorContext: Data?
  public let audioByteCount: Int

  private struct Options: Decodable {
    let previousTranscript: String
    let overlapDurationSeconds: Double?
    let totalDurationSeconds: Double
  }

  public init(_ request: URLRequest) throws {
    let fields = try Self.parts(request)
    guard let audio = fields["file"], let options = fields["options"],
      audio.body.count <= 25 * 1024 * 1024,
      let config = try? JSONDecoder().decode(Options.self, from: options.body),
      config.previousTranscript.utf16.count <= 1_000,
      (0...3_600).contains(config.totalDurationSeconds)
    else { throw URLError(.unsupportedURL) }
    let bytes = try Self.speechByteCount(in: audio.body)
    let seconds = Double(bytes) / 32_000
    let overlap = config.overlapDurationSeconds ?? 0
    guard (0...2).contains(overlap), overlap < seconds, seconds <= 75,
      seconds <= config.totalDurationSeconds
    else { throw URLError(.unsupportedURL) }
    if let context = fields["editorContext"] {
      guard let text = try? JSONDecoder().decode([String: String].self, from: context.body),
        Set(text.keys) == ["before", "selected", "after"],
        text.values.allSatisfy({ $0.utf16.count <= 1_000 })
      else { throw URLError(.unsupportedURL) }
    }
    file = audio.body
    self.options = options.body
    editorContext = fields["editorContext"]?.body
    audioByteCount = bytes
  }

  private struct Part {
    let name: String
    let body: Data

    init(header: String, body: Data) throws {
      let lines = header.components(separatedBy: "\r\n")
      guard
        let disposition = lines.first(where: {
          $0.lowercased().hasPrefix("content-disposition:")
        }), let name = disposition.firstMatch(of: #/(?:^|;\s*)name="([^"]+)"/#)?.1,
        ["file", "options", "editorContext"].contains(String(name)),
        disposition.lowercased().contains("form-data")
      else { throw URLError(.unsupportedURL) }
      if name == "file" {
        let mime = lines.first { $0.lowercased().hasPrefix("content-type:") }?
          .dropFirst("content-type:".count).split(separator: ";").first?
          .trimmingCharacters(in: .whitespaces).lowercased()
        guard ["audio/wav", "audio/wave", "audio/x-wav"].contains(mime ?? ""),
          disposition.firstMatch(of: #/(?:^|;\s*)filename="[^"]+"/#) != nil
        else { throw URLError(.unsupportedURL) }
      }
      self.name = String(name)
      self.body = body
    }
  }

  private static func parts(_ request: URLRequest) throws -> [String: Part] {
    let type = request.value(forHTTPHeaderField: "Content-Type")?.components(separatedBy: ";")
    guard type?.first?.trimmingCharacters(in: .whitespaces).lowercased() == "multipart/form-data",
      let field = type?.dropFirst().map({ $0.trimmingCharacters(in: .whitespaces) })
        .first(where: { $0.lowercased().hasPrefix("boundary=") })
    else { throw URLError(.unsupportedURL) }
    let boundary = field.dropFirst("boundary=".count).trimmingCharacters(
      in: CharacterSet(charactersIn: "\""))
    guard (1...70).contains(boundary.utf8.count), !boundary.contains(where: { $0.isNewline })
    else { throw URLError(.unsupportedURL) }
    let bytes = chatRequestBody(request)
    let start = Data(("--" + boundary + "\r\n").utf8)
    let marker = Data(("\r\n--" + boundary).utf8)
    let separator = Data("\r\n\r\n".utf8)
    guard bytes.starts(with: start) else { throw URLError(.unsupportedURL) }
    var offset = start.count
    var parts: [String: Part] = [:]
    while let split = bytes.range(of: separator, in: offset..<bytes.endIndex),
      let header = String(data: bytes[offset..<split.lowerBound], encoding: .utf8),
      let end = bytes.range(of: marker, in: split.upperBound..<bytes.endIndex)
    {
      let part = try Part(
        header: header, body: bytes.subdata(in: split.upperBound..<end.lowerBound))
      guard parts.updateValue(part, forKey: part.name) == nil else {
        throw URLError(.unsupportedURL)
      }
      let next = bytes[end.upperBound...]
      if next.elementsEqual(Data("--\r\n".utf8)) || next.elementsEqual(Data("--".utf8)) {
        return parts
      }
      guard next.starts(with: [13, 10]) else { throw URLError(.unsupportedURL) }
      offset = end.upperBound + 2
    }
    throw URLError(.unsupportedURL)
  }

  private static func speechByteCount(in wav: Data) throws -> Int {
    guard wav.count >= 44, wav.prefix(4).elementsEqual("RIFF".utf8),
      wav[8..<12].elementsEqual("WAVE".utf8)
    else { throw URLError(.unsupportedURL) }
    func littleEndian(at start: Int, width: Int) -> Int {
      wav[start..<(start + width)].enumerated().reduce(0) {
        $0 | (Int($1.element) << (8 * $1.offset))
      }
    }
    var offset = 12
    var pcm = false
    var audio = 0
    while offset + 8 <= wav.count {
      let tag = wav[offset..<(offset + 4)]
      let size = littleEndian(at: offset + 4, width: 4)
      let start = offset + 8
      guard size <= wav.count - start else { throw URLError(.unsupportedURL) }
      if tag.elementsEqual("fmt ".utf8), size >= 16 {
        pcm =
          littleEndian(at: start, width: 2) == 1 && littleEndian(at: start + 2, width: 2) == 1
          && littleEndian(at: start + 4, width: 4) == 16_000
          && littleEndian(at: start + 14, width: 2) == 16
      }
      if tag.elementsEqual("data".utf8) { audio = size }
      offset = start + size + size % 2
    }
    guard pcm, audio > 0, audio.isMultiple(of: 2) else { throw URLError(.unsupportedURL) }
    return audio
  }
}
