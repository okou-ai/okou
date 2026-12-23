import Foundation

/// The exact persisted URL is echoed to Okou. Neither the URL nor the MCP account is a grant.
public struct ChatGmailAttachmentRequest: Hashable, Sendable {
  public let threadID: String
  public let eventID: String
  public let sourceURL: String
  public let sender: String
  public let filenames: [String]

  public init?(source: String, threadID: String, eventID: String) {
    let path = "/chats/\(threadID)#gmail-attachment?"
    guard source.contains(path), Self.validID(threadID), Self.validID(eventID)
    else { return nil }
    let lines = source.split(whereSeparator: \.isNewline).filter { $0.contains(path) }
    guard lines.count == 1, let line = lines.first?.trimmingCharacters(in: .whitespaces)
    else { return nil }
    let link = line.wholeMatch(of: #/\[[^\]]+\]\(([^)]+)\)/#)
    let value = link.map { String($0.1) } ?? line
    let prefix = value.hasPrefix(path) ? path : "https://app.okou.ai" + path
    guard value.hasPrefix(prefix), value.utf16.count <= 8192 else { return nil }
    let query = value.dropFirst(prefix.count)
    guard !query.contains(where: { $0.isWhitespace || $0 == "#" }) else { return nil }

    var fields: [String: [String]] = [:]
    for field in query.split(separator: "&", omittingEmptySubsequences: false) {
      let pair = field.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
      guard pair.count == 2, let key = pair[0].removingPercentEncoding,
        let decoded = pair[1].replacingOccurrences(of: "+", with: " ").removingPercentEncoding
      else { return nil }
      fields[key, default: []].append(decoded)
    }
    guard fields.count == 4, fields["connectionId"]?.count == 1,
      let connection = fields["connectionId"]?.first, Self.validID(connection),
      fields["messageId"]?.count == 1,
      fields["messageId"]?.first?.wholeMatch(of: #/[0-9a-fA-F]{1,32}/#) != nil,
      fields["from"]?.count == 1, let sender = fields["from"]?.first,
      sender.wholeMatch(
        of:
          #/(?!\.)(?!.*\.\.)[a-zA-Z0-9_.'%+\-]*[a-zA-Z0-9_+%\-]@(?:[a-zA-Z0-9][a-zA-Z0-9\-]*\.)+[a-zA-Z]{2,}/#
      ) != nil,
      let filenames = fields["file"], (1...10).contains(filenames.count),
      Set(filenames).count == filenames.count, filenames.allSatisfy(Self.validFile)
    else { return nil }
    self.threadID = threadID
    self.eventID = eventID
    self.sourceURL = value
    self.sender = sender
    self.filenames = filenames
  }

  // Match the API's RFC 9562 UUIDs, including nil and max.
  static func validID(_ id: String) -> Bool {
    guard let uuid = UUID(uuidString: id) else { return false }
    return ((1...8).contains(uuid.uuid.6 >> 4) && uuid.uuid.8 >> 6 == 2)
      || id == "00000000-0000-0000-0000-000000000000"
      || id == "ffffffff-ffff-ffff-ffff-ffffffffffff"
  }

  private static func validFile(_ name: String) -> Bool {
    guard !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, name.utf16.count <= 255
    else { return false }
    return name.unicodeScalars.allSatisfy {
      $0 != "/" && $0 != "\\" && $0 != "\u{FFFD}"
        && $0.properties.generalCategory != .control && $0.properties.generalCategory != .format
    }
  }
}
