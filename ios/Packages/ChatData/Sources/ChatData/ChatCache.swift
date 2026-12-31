import ChatDomain
import CryptoKit
import Foundation
import OSLog

// Only server-confirmed snapshots and events enter this store. Presentation and
// optimistic state are reconstructed outside it, so a retry cannot persist a
// local guess as if it were an authoritative event.
public actor ChatCache {
  private static let version = 1

  private let fileURL: URL
  private let legacyFileURL: URL?
  private var connection: SQLiteDatabase?
  private var isClosed = false

  public init(
    scope: ChatCacheScope, directory: URL? = nil, migratingFrom legacyDirectory: URL? = nil
  ) {
    let root =
      directory
      ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
      ?? FileManager.default.temporaryDirectory
    let identity = [scope.apiBaseURL.absoluteString, scope.userID, scope.workspaceID].joined(
      separator: "\u{0}")
    let digest = SHA256.hash(data: Data(identity.utf8))
    let filename = digest.map { String(format: "%02x", $0) }.joined() + ".sqlite"
    fileURL = root.appendingPathComponent("ChatCache", isDirectory: true)
      .appendingPathComponent(filename)
    legacyFileURL = legacyDirectory?.appendingPathComponent("ChatCache", isDirectory: true)
      .appendingPathComponent(filename)
  }

  /// Retire this connection even when a completed task still retains its owner.
  /// Later work must create a new scoped cache instead of reopening a retired one.
  public func close() {
    isClosed = true
    connection = nil
  }

  func loadFeatureSwitches() throws -> SidebarFeatureSwitches? {
    try withDatabase { database in
      let query = try database.prepare("SELECT snapshot FROM feature_switches WHERE id = 1")
      guard try query.step() else { return nil }
      return try JSONDecoder().decode(SidebarFeatureSwitches.self, from: query.blob(at: 0))
    }
  }

  func saveFeatureSwitches(_ switches: SidebarFeatureSwitches) throws {
    try Task.checkCancellation()
    let data = try JSONEncoder().encode(switches)
    try withDatabase { database in
      let write = try database.prepare(
        "INSERT OR REPLACE INTO feature_switches (id, snapshot) VALUES (1, ?)")
      try write.bind(data, at: 1)
      try write.run()
    }
  }

  func loadComputers() throws -> ComputerCheckpoint? {
    try withDatabase { database in
      let query = try database.prepare("SELECT snapshot FROM owned_computers WHERE id = 1")
      guard try query.step() else { return nil }
      return try JSONDecoder().decode(ComputerCheckpoint.self, from: query.blob(at: 0))
    }
  }

  func saveComputers(_ checkpoint: ComputerCheckpoint?) throws {
    try Task.checkCancellation()
    try withDatabase { database in
      guard let checkpoint else {
        try database.prepare("DELETE FROM owned_computers WHERE id = 1").run()
        return
      }
      let write = try database.prepare(
        "INSERT OR REPLACE INTO owned_computers (id, snapshot) VALUES (1, ?)")
      try write.bind(JSONEncoder().encode(checkpoint), at: 1)
      try write.run()
    }
  }

  func loadArtifactDirectory() throws -> ArtifactDirectory? {
    try withDatabase { database in
      let query = try database.prepare("SELECT snapshot FROM artifact_directory WHERE id = 1")
      guard try query.step() else { return nil }
      return try JSONDecoder().decode(ArtifactDirectory.self, from: query.blob(at: 0))
    }
  }

  func saveArtifactDirectory(_ directory: ArtifactDirectory) throws {
    try Task.checkCancellation()
    let data = try JSONEncoder().encode(directory)
    try withDatabase { database in
      let write = try database.prepare(
        "INSERT OR REPLACE INTO artifact_directory (id, snapshot) VALUES (1, ?)")
      try write.bind(data, at: 1)
      try write.run()
    }
  }

  func loadConnectorDirectory() throws -> MemberConnectorDirectory? {
    try withDatabase { database in
      let query = try database.prepare("SELECT snapshot FROM connector_directory WHERE id = 1")
      guard try query.step() else { return nil }
      return try JSONDecoder().decode(MemberConnectorDirectory.self, from: query.blob(at: 0))
    }
  }

  func clearConnectorDirectory() throws {
    try withDatabase { database in
      let clear = try database.prepare("DELETE FROM connector_directory WHERE id = 1")
      try clear.run()
    }
  }

  func saveConnectorDirectory(_ directory: MemberConnectorDirectory) throws {
    try Task.checkCancellation()
    let data = try JSONEncoder().encode(directory)
    try withDatabase { database in
      let write = try database.prepare(
        "INSERT OR REPLACE INTO connector_directory (id, snapshot) VALUES (1, ?)")
      try write.bind(data, at: 1)
      try write.run()
    }
  }

  public func loadProjects() throws -> [ChatProject]? {
    try withDatabase { database in
      let query = try database.prepare("SELECT snapshot FROM project_list WHERE id = 1")
      guard try query.step() else { return nil }
      return try JSONDecoder().decode([ChatProject].self, from: query.blob(at: 0))
    }
  }

  public func saveProjects(_ projects: [ChatProject]) throws {
    try Task.checkCancellation()
    let data = try JSONEncoder().encode(projects)
    try withDatabase { database in
      let write = try database.prepare(
        "INSERT OR REPLACE INTO project_list (id, snapshot) VALUES (1, ?)")
      try write.bind(data, at: 1)
      try write.run()
    }
  }

  func loadProjectSnapshot() throws -> ProjectSnapshot? {
    try withDatabase { try readProjectSnapshot($0) }
  }

  func commitProjectSnapshot(
    _ snapshot: ProjectSnapshot, replacing cursor: ChatCacheCursor?
  ) throws -> ProjectSnapshot {
    try Task.checkCancellation()
    try snapshot.validate()
    var snapshot = snapshot
    snapshot.includesFolderBindings = true
    let data = try JSONEncoder().encode(snapshot)
    return try withDatabase { database in
      try database.transaction {
        if let current = try readProjectSnapshot(database), current.cursor != cursor,
          current.latestSeqId >= snapshot.latestSeqId
        {
          return current
        }
        let write = try database.prepare(
          "INSERT OR REPLACE INTO project_sync (id, snapshot) VALUES (1, ?)")
        try write.bind(data, at: 1)
        try write.run()
        return snapshot
      }
    }
  }

  private func readProjectSnapshot(_ database: SQLiteDatabase) throws -> ProjectSnapshot? {
    let query = try database.prepare("SELECT snapshot FROM project_sync WHERE id = 1")
    guard try query.step() else { return nil }
    let data = try query.blob(at: 0)
    do {
      let snapshot = try JSONDecoder().decode(ProjectSnapshot.self, from: data)
      guard snapshot.includesFolderBindings == true else { return nil }
      try snapshot.validate()
      return snapshot
    } catch {
      // An unreadable cache is not a Project list. Rebuild from the canonical
      // snapshot instead of inventing a cursor for the unversioned warm display.
      Logger(subsystem: "ai.okou.ios", category: "ChatCache")
        .error(
          "event=chat.cache.projects.baseline.invalid error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
        )
      return nil
    }
  }

  public func loadIndicators() throws -> CachedChatIndicators? {
    try withDatabase { try readIndicatorState($0).snapshot }
  }

  func beginIndicatorsRead() throws -> ChatIndicatorsRead {
    try updateIndicatorState { $0.beginRead() }
  }

  func saveIndicators(_ indicators: Indicators, request: ChatIndicatorsRead) throws -> Bool {
    try updateIndicatorState { $0.save(indicators, request: request) }
  }

  func changeReadState(_ change: ChatReadStateChange, threads: [ChatThread]) throws {
    try updateIndicatorState { $0.change(change, threads: threads) }
  }

  private func readIndicatorState(_ database: SQLiteDatabase) throws -> ChatIndicatorCacheState {
    let query = try database.prepare("SELECT state FROM chat_indicators WHERE id = 1")
    guard try query.step() else { return ChatIndicatorCacheState() }
    return try JSONDecoder().decode(ChatIndicatorCacheState.self, from: query.blob(at: 0))
  }

  private func updateIndicatorState<Result>(
    _ update: (inout ChatIndicatorCacheState) -> Result
  ) throws -> Result {
    try withDatabase { database in
      // App and NSE use different actors/connections. Reserve request IDs and
      // fence read mutations under the same cross-process SQLite write lock.
      try database.transaction {
        var state = try readIndicatorState(database)
        let result = update(&state)
        let write = try database.prepare(
          "INSERT OR REPLACE INTO chat_indicators (id, state) VALUES (1, ?)")
        try write.bind(JSONEncoder().encode(state), at: 1)
        try write.run()
        return result
      }
    }
  }

}

// The shared sidebar snapshot, its cursor and absences awaiting verification or device cleanup.
extension ChatCache {
  public func loadThreadList() throws -> CachedThreadList? {
    try withDatabase { database in
      let snapshot = try database.prepare(
        "SELECT snapshot, snapshot_event_id, snapshot_seq_id FROM thread_list WHERE id = 1")
      guard try snapshot.step() else { return nil }
      let cursor = ChatCacheCursor(
        eventID: snapshot.optionalText(at: 1), seqID: try snapshot.integer(at: 2))
      guard ChatCacheValidation.validListCursor(cursor) else { throw ChatCacheError.corrupt }

      let query = try database.prepare("SELECT id, seq_id, data FROM thread_events ORDER BY seq_id")
      var events: [ChatCacheEvent] = []
      var previous = cursor.seqID
      while try query.step() {
        let event = try query.event()
        guard event.seqID > previous else { throw ChatCacheError.corrupt }
        events.append(event)
        previous = event.seqID
      }
      return CachedThreadList(
        snapshot: try snapshot.blob(at: 0), snapshotCursor: cursor, events: events)
    }
  }

  private static func listCursor(in database: SQLiteDatabase) throws -> ChatCacheCursor? {
    let head = try database.prepare(
      """
      SELECT event_id, seq_id FROM (
        SELECT snapshot_event_id AS event_id, snapshot_seq_id AS seq_id FROM thread_list
        UNION ALL SELECT id, seq_id FROM thread_events
      ) ORDER BY seq_id DESC LIMIT 1
      """)
    guard try head.step() else { return nil }
    return ChatCacheCursor(eventID: head.optionalText(at: 0), seqID: try head.integer(at: 1))
  }

  func threadListCursor() throws -> ChatCacheCursor? {
    try withDatabase { try Self.listCursor(in: $0) }
  }

  @discardableResult
  public func replaceThreadList(
    snapshot: Data, cursor: ChatCacheCursor, events: [ChatCacheEvent],
    startingAt baseline: ChatCacheCursor? = nil, afterExpiry: Bool = false,
    compactedDeletes: Set<String> = [], unverifiedAbsences: Set<String> = []
  ) throws -> Bool {
    guard ChatCacheValidation.validListCursor(cursor) else { throw ChatCacheError.invalidCursor }
    try ChatCacheValidation.validate(events, after: cursor.seqID)
    return try withDatabase { database in
      try database.transaction {
        let current = try Self.listCursor(in: database) ?? ChatCacheCursor(eventID: nil, seqID: 0)
        if let baseline, current != baseline { return false }
        // Only the server's rejection of this exact cursor permits a backwards replacement.
        guard
          (afterExpiry && current == baseline)
            || current.seqID <= (events.last?.seqID ?? cursor.seqID)
        else { return false }
        try database.execute("DELETE FROM thread_events")
        try database.execute("DELETE FROM thread_list")
        let insert = try database.prepare(
          "INSERT INTO thread_list (id, snapshot, snapshot_event_id, snapshot_seq_id) VALUES (1, ?, ?, ?)"
        )
        try insert.bind(snapshot, at: 1)
        try insert.bind(cursor.eventID, at: 2)
        try insert.bind(cursor.seqID, at: 3)
        try insert.run()
        for event in events { try Self.insert(event, into: "thread_events", database: database) }
        for id in unverifiedAbsences { try database.recordThreadAbsence(id, confirmed: false) }
        for id in compactedDeletes { try database.recordThreadAbsence(id, confirmed: true) }
        return true
      }
    }
  }

  @discardableResult
  public func appendThreadEvents(
    _ events: [ChatCacheEvent], startingAt baseline: ChatCacheCursor? = nil
  ) throws -> Bool {
    if events.isEmpty {
      guard let baseline else { return true }
      return try threadListCursor() == baseline
    }
    try ChatCacheValidation.validate(events, after: 0)
    return try withDatabase { database in
      try database.transaction {
        let base = try database.prepare("SELECT snapshot_seq_id FROM thread_list WHERE id = 1")
        guard try base.step() else { throw ChatCacheError.missingThreadList }
        let snapshotSeqID = try base.integer(at: 0)
        guard let current = try Self.listCursor(in: database) else {
          throw ChatCacheError.missingThreadList
        }
        if let baseline, current != baseline { return false }
        var previous = current.seqID
        for event in events {
          // A newer snapshot already includes events from an older in-flight page.
          if event.seqID <= snapshotSeqID { continue }
          if event.seqID <= previous {
            guard
              try Self.existingEvent(id: event.id, in: "thread_events", database: database)
                == event
            else { throw ChatCacheError.invalidEventSequence }
          } else {
            try Self.insert(event, into: "thread_events", database: database)
            previous = event.seqID
          }
        }
        return true
      }
    }
  }

  func absentThreadIDs(confirmed: Bool) throws -> Set<String> {
    try withDatabase { try $0.absentThreadIDs(confirmed: confirmed) }
  }

  func markThreadUnavailable(_ id: String) throws {
    try withDatabase { try $0.recordThreadAbsence(id, confirmed: true) }
  }

  func resolveThreadAbsences(dismissing: Set<String>, unavailable: Set<String>) throws {
    try withDatabase { database in
      try database.transaction {
        for id in unavailable { try database.recordThreadAbsence(id, confirmed: true) }
        try database.forgetThreadAbsences(dismissing, confirmed: false)
      }
    }
  }

  func forgetUnavailableThreads(_ ids: Set<String>) throws {
    try withDatabase { database in
      try database.transaction { try database.forgetThreadAbsences(ids, confirmed: true) }
    }
  }
}

extension ChatCache {
  public func loadHistoryCursor(threadID: String, schemaVersion: Int) throws -> ChatCacheCursor? {
    try withDatabase { try $0.historyCursor(threadID: threadID, schemaVersion: schemaVersion) }
  }

  func loadHistoryCursorBatch(threadIDs: ArraySlice<String>, schemaVersion: Int) throws
    -> [String: ChatCacheCursor]
  {
    try Task.checkCancellation()
    // Keep the validated prefix if a later corrupt cursor triggers a database reset and retry.
    var cursors = [String: ChatCacheCursor](minimumCapacity: threadIDs.count)
    try withDatabase { database in
      try database.readHistoryCursors(threadIDs, schemaVersion: schemaVersion, into: &cursors)
    }
    return cursors
  }

  public func loadHistory(threadID: String) throws -> CachedChatHistory? {
    try withDatabase { database in
      let history = try database.prepare(
        "SELECT cursor_event_id, cursor_seq_id, schema_version FROM histories WHERE thread_id = ?")
      try history.bind(threadID, at: 1)
      guard try history.step() else { return nil }
      let cursor = ChatCacheCursor(
        eventID: history.optionalText(at: 0), seqID: try history.integer(at: 1))
      let schemaVersion = try history.integer(at: 2)
      guard ChatCacheValidation.validHistoryCursor(cursor), schemaVersion > 0 else {
        throw ChatCacheError.corrupt
      }

      let query = try database.prepare(
        "SELECT id, seq_id, data FROM history_rows WHERE thread_id = ? ORDER BY seq_id")
      try query.bind(threadID, at: 1)
      var rows: [ChatCacheEvent] = []
      var previous = 0
      while try query.step() {
        let row = try query.event()
        guard row.seqID > previous, row.seqID <= cursor.seqID else {
          throw ChatCacheError.corrupt
        }
        rows.append(row)
        previous = row.seqID
      }
      guard
        (rows.last.map { ChatCacheCursor(eventID: $0.id, seqID: $0.seqID) }
          ?? ChatCacheCursor(eventID: nil, seqID: 0)) == cursor
      else { throw ChatCacheError.corrupt }
      return CachedChatHistory(rows: rows, cursor: cursor, schemaVersion: schemaVersion)
    }
  }

  public func replaceHistory(
    threadID: String, rows: [ChatCacheEvent], cursor: ChatCacheCursor, schemaVersion: Int
  ) throws {
    try ChatCacheValidation.validateHistory(
      rows: rows, cursor: cursor, schemaVersion: schemaVersion)
    try withDatabase { database in
      try database.transaction {
        let existing = try database.prepare(
          "SELECT cursor_seq_id, schema_version FROM histories WHERE thread_id = ?")
        try existing.bind(threadID, at: 1)
        if try existing.step() {
          let schema = try existing.integer(at: 1)
          guard schema <= schemaVersion else { throw ChatCacheError.incompatibleHistorySchema }
          if schema == schemaVersion, try existing.integer(at: 0) > cursor.seqID { return }
        }
        let delete = try database.prepare("DELETE FROM histories WHERE thread_id = ?")
        try delete.bind(threadID, at: 1)
        try delete.run()
        let insert = try database.prepare(
          "INSERT INTO histories (thread_id, cursor_event_id, cursor_seq_id, schema_version) VALUES (?, ?, ?, ?)"
        )
        try insert.bind(threadID, at: 1)
        try insert.bind(cursor.eventID, at: 2)
        try insert.bind(cursor.seqID, at: 3)
        try insert.bind(schemaVersion, at: 4)
        try insert.run()
        for row in rows {
          try Self.insert(row, into: "history_rows", threadID: threadID, database: database)
        }
      }
    }
  }

  public func appendHistory(
    threadID: String, rows: [ChatCacheEvent], cursor: ChatCacheCursor, schemaVersion: Int
  ) throws {
    try ChatCacheValidation.validateHistory(
      rows: rows, cursor: cursor, schemaVersion: schemaVersion, allowEmptyPage: true)
    try withDatabase { database in
      try database.transaction {
        let current = try database.prepare(
          "SELECT cursor_event_id, cursor_seq_id, schema_version FROM histories WHERE thread_id = ?"
        )
        try current.bind(threadID, at: 1)
        guard try current.step() else { throw ChatCacheError.missingHistory }
        let previousCursor = ChatCacheCursor(
          eventID: current.optionalText(at: 0), seqID: try current.integer(at: 1))
        guard try current.integer(at: 2) == schemaVersion else {
          throw ChatCacheError.incompatibleHistorySchema
        }
        var previous = previousCursor.seqID
        for row in rows {
          if row.seqID <= previous {
            guard
              try Self.existingEvent(
                id: row.id, in: "history_rows", threadID: threadID, database: database) == row
            else { throw ChatCacheError.invalidEventSequence }
          } else {
            try Self.insert(row, into: "history_rows", threadID: threadID, database: database)
            previous = row.seqID
          }
        }
        // An overlapping app/extension page can already be present. Preserve
        // the newer durable cursor after validating every replayed row above.
        if cursor.seqID < previousCursor.seqID { return }
        guard cursor.seqID >= previousCursor.seqID,
          rows.isEmpty ? cursor == previousCursor : cursor.seqID == previous
        else { throw ChatCacheError.invalidCursor }
        let update = try database.prepare(
          "UPDATE histories SET cursor_event_id = ?, cursor_seq_id = ? WHERE thread_id = ?")
        try update.bind(cursor.eventID, at: 1)
        try update.bind(cursor.seqID, at: 2)
        try update.bind(threadID, at: 3)
        try update.run()
      }
    }
  }

  public func deleteHistory(threadID: String) throws {
    try withDatabase { database in
      let delete = try database.prepare("DELETE FROM histories WHERE thread_id = ?")
      try delete.bind(threadID, at: 1)
      try delete.run()
    }
  }

  private func withDatabase<Result>(_ body: (SQLiteDatabase) throws -> Result) throws -> Result {
    do {
      return try body(database())
    } catch let error as SQLiteError where error.isCorrupt {
      try reset()
      return try body(database())
    } catch ChatCacheError.corrupt {
      try reset()
      return try body(database())
    } catch ChatCacheError.unsupportedVersion {
      try reset()
      return try body(database())
    }
  }

  private func database() throws -> SQLiteDatabase {
    guard !isClosed else { throw ChatCacheError.unavailable }
    if let connection { return connection }
    let directory = fileURL.deletingLastPathComponent()
    try FileManager.default.createDirectory(
      at: directory, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
    let protection: [FileAttributeKey: Any] = [
      .protectionKey: FileProtectionType.completeUntilFirstUserAuthentication
    ]
    try FileManager.default.setAttributes(protection, ofItemAtPath: directory.path)
    for suffix in ["", "-wal", "-shm"] {
      let path = fileURL.path + suffix
      if FileManager.default.fileExists(atPath: path) {
        try FileManager.default.setAttributes(protection, ofItemAtPath: path)
      }
    }
    var values = URLResourceValues()
    values.isExcludedFromBackup = true
    var mutableDirectory = directory
    try mutableDirectory.setResourceValues(values)
    let opened = try SQLiteDatabase(url: fileURL)
    try opened.initialize(version: Self.version)
    if let legacyFileURL, legacyFileURL != fileURL {
      do {
        try opened.importLegacy(from: legacyFileURL)
      } catch {
        // A damaged old cache must not reset a newer store created by the NSE.
        Logger(subsystem: "ai.okou.ios", category: "ChatCache")
          .error(
            "event=chat.cache.import.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
          )
      }
    }
    for suffix in ["", "-wal", "-shm"] {
      let path = fileURL.path + suffix
      if FileManager.default.fileExists(atPath: path) {
        try FileManager.default.setAttributes(protection, ofItemAtPath: path)
      }
    }
    connection = opened
    return opened
  }

  private func reset() throws {
    connection = nil
    for suffix in ["", "-wal", "-shm"] {
      let path = URL(fileURLWithPath: fileURL.path + suffix)
      if FileManager.default.fileExists(atPath: path.path) {
        try FileManager.default.removeItem(at: path)
      }
    }
  }

  private static func insert(
    _ event: ChatCacheEvent, into table: String, threadID: String? = nil,
    database: SQLiteDatabase
  ) throws {
    let statement: SQLiteStatement
    if let threadID {
      statement = try database.prepare(
        "INSERT INTO history_rows (thread_id, id, seq_id, data) VALUES (?, ?, ?, ?)")
      try statement.bind(threadID, at: 1)
      try statement.bind(event.id, at: 2)
      try statement.bind(event.seqID, at: 3)
      try statement.bind(event.data, at: 4)
    } else {
      precondition(table == "thread_events")
      statement = try database.prepare(
        "INSERT INTO thread_events (id, seq_id, data) VALUES (?, ?, ?)")
      try statement.bind(event.id, at: 1)
      try statement.bind(event.seqID, at: 2)
      try statement.bind(event.data, at: 3)
    }
    try statement.run()
  }

  private static func existingEvent(
    id: String, in table: String, threadID: String? = nil, database: SQLiteDatabase
  ) throws -> ChatCacheEvent? {
    let statement: SQLiteStatement
    if let threadID {
      statement = try database.prepare(
        "SELECT id, seq_id, data FROM history_rows WHERE thread_id = ? AND id = ?")
      try statement.bind(threadID, at: 1)
      try statement.bind(id, at: 2)
    } else {
      precondition(table == "thread_events")
      statement = try database.prepare("SELECT id, seq_id, data FROM thread_events WHERE id = ?")
      try statement.bind(id, at: 1)
    }
    return try statement.step() ? statement.event() : nil
  }
}

extension SQLiteDatabase {
  fileprivate func initialize(version: Int) throws {
    try execute("PRAGMA journal_mode = WAL")
    try execute("PRAGMA foreign_keys = ON")
    try execute("CREATE TABLE IF NOT EXISTS cache_migrations (id INTEGER PRIMARY KEY)")
    // Additive so both the previous App and its NSE can still open this cache.
    try execute(
      "CREATE TABLE IF NOT EXISTS chat_indicators (id INTEGER PRIMARY KEY CHECK (id = 1), state BLOB NOT NULL)"
    )
    try execute(
      "CREATE TABLE IF NOT EXISTS feature_switches (id INTEGER PRIMARY KEY CHECK (id = 1), snapshot BLOB NOT NULL)"
    )
    try execute(
      "CREATE TABLE IF NOT EXISTS artifact_directory (id INTEGER PRIMARY KEY CHECK (id = 1), snapshot BLOB NOT NULL)"
    )
    try execute(
      "CREATE TABLE IF NOT EXISTS connector_directory (id INTEGER PRIMARY KEY CHECK (id = 1), snapshot BLOB NOT NULL)"
    )
    try execute(
      "CREATE TABLE IF NOT EXISTS owned_computers (id INTEGER PRIMARY KEY CHECK (id = 1), snapshot BLOB NOT NULL)"
    )
    let currentVersion: Int
    do {
      // Opening the sidebar must not scan unrelated cached chat histories.
      // Actual reads retain withDatabase's corrupt/not-a-database recovery.
      let query = try prepare("PRAGMA user_version")
      guard try query.step() else { throw ChatCacheError.corrupt }
      currentVersion = try query.integer(at: 0)
    }
    guard currentVersion == 0 || currentVersion == version else {
      throw ChatCacheError.unsupportedVersion
    }
    try execute(
      """
      CREATE TABLE IF NOT EXISTS project_list (
        id INTEGER PRIMARY KEY CHECK (id = 1),
        snapshot BLOB NOT NULL
      )
      """)
    try execute(
      """
      CREATE TABLE IF NOT EXISTS project_sync (
        id INTEGER PRIMARY KEY CHECK (id = 1),
        snapshot BLOB NOT NULL
      )
      """)
    try execute(
      """
      CREATE TABLE IF NOT EXISTS thread_absences (
        thread_id TEXT PRIMARY KEY, confirmed INTEGER NOT NULL CHECK (confirmed IN (0, 1))
      )
      """)
    if currentVersion == version { return }
    try transaction {
      try execute(
        """
        CREATE TABLE IF NOT EXISTS thread_list (
          id INTEGER PRIMARY KEY CHECK (id = 1),
          snapshot BLOB NOT NULL,
          snapshot_event_id TEXT,
          snapshot_seq_id INTEGER NOT NULL CHECK (snapshot_seq_id >= 0)
        )
        """)
      try execute(
        """
        CREATE TABLE IF NOT EXISTS thread_events (
          id TEXT PRIMARY KEY,
          seq_id INTEGER NOT NULL UNIQUE CHECK (seq_id > 0),
          data BLOB NOT NULL
        )
        """)
      try execute(
        """
        CREATE TABLE IF NOT EXISTS histories (
          thread_id TEXT PRIMARY KEY,
          cursor_event_id TEXT,
          cursor_seq_id INTEGER NOT NULL CHECK (cursor_seq_id >= 0),
          schema_version INTEGER NOT NULL CHECK (schema_version > 0)
        )
        """)
      try execute(
        """
        CREATE TABLE IF NOT EXISTS history_rows (
          thread_id TEXT NOT NULL REFERENCES histories(thread_id) ON DELETE CASCADE,
          id TEXT NOT NULL,
          seq_id INTEGER NOT NULL CHECK (seq_id > 0),
          data BLOB NOT NULL,
          PRIMARY KEY (thread_id, id),
          UNIQUE (thread_id, seq_id)
        )
        """)
      try execute("PRAGMA user_version = \(version)")
    }
  }

  /// The extension can create the shared store before the first app launch.
  /// Merge the old app-private cache once, preserving newer shared cursors.
  fileprivate func importLegacy(from url: URL) throws {
    let imported: Bool = try {
      let check = try prepare("SELECT 1 FROM cache_migrations WHERE id = 1")
      return try check.step()
    }()
    guard !imported else { return }
    guard FileManager.default.fileExists(atPath: url.path) else {
      try execute("INSERT OR IGNORE INTO cache_migrations (id) VALUES (1)")
      return
    }
    do {
      let attach = try prepare("ATTACH DATABASE ? AS legacy")
      try attach.bind(url.path, at: 1)
      try attach.run()
    }
    defer { try? execute("DETACH DATABASE legacy") }
    try transaction {
      let legacyVersion: Int = try {
        let query = try prepare("PRAGMA legacy.user_version")
        guard try query.step() else { throw ChatCacheError.unsupportedVersion }
        return try query.integer(at: 0)
      }()
      guard legacyVersion == 1 else { throw ChatCacheError.unsupportedVersion }
      func listCursor(_ prefix: String) throws -> Int? {
        let query = try prepare(
          "SELECT MAX(seq_id) FROM (SELECT snapshot_seq_id AS seq_id FROM \(prefix)thread_list UNION ALL SELECT seq_id FROM \(prefix)thread_events)"
        )
        _ = try query.step()
        return try query.optionalInteger(at: 0)
      }
      if let old = try listCursor("legacy."), old > (try listCursor("") ?? -1) {
        try execute("DELETE FROM thread_events")
        try execute("DELETE FROM thread_list")
        try execute("INSERT INTO thread_list SELECT * FROM legacy.thread_list")
        try execute("INSERT INTO thread_events SELECT * FROM legacy.thread_events")
      }
      struct LegacyHistory {
        let id: String
        let sequence: Int
        let schema: Int
      }
      let histories: [LegacyHistory] = try {
        let query = try prepare(
          "SELECT thread_id, cursor_seq_id, schema_version FROM legacy.histories")
        var rows: [LegacyHistory] = []
        while try query.step() {
          guard let id = query.optionalText(at: 0) else { throw ChatCacheError.corrupt }
          rows.append(
            LegacyHistory(
              id: id, sequence: try query.integer(at: 1), schema: try query.integer(at: 2)))
        }
        return rows
      }()
      for history in histories {
        let id = history.id
        let sequence = history.sequence
        let schema = history.schema
        let shouldCopy: Bool = try {
          let query = try prepare(
            "SELECT cursor_seq_id, schema_version FROM histories WHERE thread_id = ?")
          try query.bind(id, at: 1)
          guard try query.step() else { return true }
          let currentSchema = try query.integer(at: 1)
          let currentSequence = try query.integer(at: 0)
          return schema > currentSchema || (schema == currentSchema && sequence > currentSequence)
        }()
        guard shouldCopy else { continue }
        let delete = try prepare("DELETE FROM histories WHERE thread_id = ?")
        try delete.bind(id, at: 1)
        try delete.run()
        for table in ["histories", "history_rows"] {
          let copy = try prepare(
            "INSERT INTO \(table) SELECT * FROM legacy.\(table) WHERE thread_id = ?")
          try copy.bind(id, at: 1)
          try copy.run()
        }
      }
      try execute("INSERT OR IGNORE INTO cache_migrations (id) VALUES (1)")
    }
  }

}

extension SQLiteStatement {
  fileprivate func event() throws -> ChatCacheEvent {
    guard let id = optionalText(at: 0), !id.isEmpty else { throw ChatCacheError.corrupt }
    return ChatCacheEvent(id: id, seqID: try integer(at: 1), data: try blob(at: 2))
  }
}
