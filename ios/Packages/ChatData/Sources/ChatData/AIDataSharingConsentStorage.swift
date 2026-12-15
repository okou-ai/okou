import CryptoKit
import Dispatch
import Foundation
import OSLog

public enum AIDataSharingConsentError: Error {
  case closed
  case unsupportedVersion
}

/// One account's device-owned acceptance of sharing its content with third-party AI services.
/// Only accepted disclosure versions are stored; declining leaves nothing behind, and
/// withdrawing removes them. Mutable connection state is confined to `queue`, so writes,
/// close, and a replacement reader run in order.
public final class AIDataSharingConsentStorage: @unchecked Sendable {
  private static let queue = DispatchQueue(
    label: "ai.okou.ai-data-sharing-consent", qos: .userInitiated)
  private let fileURL: URL
  private var connection: SQLiteDatabase?
  private var closed = false

  public init(apiBaseURL: URL, userID: String, directory: URL? = nil) {
    let root =
      directory
      ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
    let identity = [apiBaseURL.absoluteString, userID].joined(separator: "\u{0}")
    let name = SHA256.hash(data: Data(identity.utf8)).map { String(format: "%02x", $0) }.joined()
    fileURL = root.appending(path: "AIDataSharingConsent", directoryHint: .isDirectory)
      .appending(path: name + ".sqlite")
  }

  /// The newest disclosure version this account accepted, or nil when it never accepted one.
  public func acceptedVersion() -> Task<Int?, Error> {
    submit { owner -> Int? in
      let query = try owner.database().prepare(
        "SELECT version FROM accepted_disclosures ORDER BY version DESC LIMIT 1")
      return try query.step() ? query.integer(at: 0) : nil
    }
  }

  public func accept(version: Int) -> Task<Void, Error> {
    submit { owner in
      let write = try owner.database().prepare(
        "INSERT OR IGNORE INTO accepted_disclosures (version) VALUES (?)")
      try write.bind(version, at: 1)
      try write.run()
    }
  }

  /// Forgets every accepted version, so the account is asked again.
  public func withdraw() -> Task<Void, Error> {
    submit { owner in
      try owner.database().execute("DELETE FROM accepted_disclosures")
    }
  }

  /// The queue owns bounded shutdown after every previously accepted operation.
  public func close() -> Task<Void, Never> {
    let (completion, result) = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
    Self.queue.async { [self] in
      closed = true
      connection = nil
      result.yield(())
      result.finish()
    }
    return Task {
      for await _ in completion { return }
    }
  }

  private func submit<Value: Sendable>(
    _ operation: @escaping @Sendable (AIDataSharingConsentStorage) throws -> Value
  ) -> Task<Value, Error> {
    // Enqueue before creating the async waiter, so a later reader sees an accepted write.
    let (completion, result) = AsyncStream<Result<Value, Error>>.makeStream(
      bufferingPolicy: .bufferingNewest(1))
    Self.queue.async { [self] in
      do { result.yield(.success(try operation(self))) } catch {
        Logger(subsystem: "ai.okou.ios", category: "AIDataSharing")
          .error(
            "event=ai_data_sharing.consent.operation.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
          )
        result.yield(.failure(error))
      }
      result.finish()
    }
    return Task {
      for await outcome in completion { return try outcome.get() }
      throw CancellationError()
    }
  }

  private func database() throws -> SQLiteDatabase {
    guard !closed else { throw AIDataSharingConsentError.closed }
    if let connection { return connection }
    let directory = fileURL.deletingLastPathComponent()
    try FileManager.default.createDirectory(
      at: directory, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
    let opened = try SQLiteDatabase(url: fileURL)
    try opened.execute("PRAGMA journal_mode = WAL")
    try opened.transaction {
      let version = try opened.prepare("PRAGMA user_version")
      guard try version.step(), [0, 1].contains(try version.integer(at: 0)) else {
        throw AIDataSharingConsentError.unsupportedVersion
      }
      try opened.execute(
        "CREATE TABLE IF NOT EXISTS accepted_disclosures (version INTEGER PRIMARY KEY NOT NULL)")
      try opened.execute("PRAGMA user_version = 1")
    }
    // An answer is a preference, not a cache: it keeps normal Application Support backup.
    for suffix in ["", "-wal", "-shm"] {
      let path = fileURL.path + suffix
      if FileManager.default.fileExists(atPath: path) {
        try FileManager.default.setAttributes(
          [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
          ofItemAtPath: path)
      }
    }
    connection = opened
    return opened
  }
}
