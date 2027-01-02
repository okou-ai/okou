import ChatDomain
import Foundation
import OSLog

extension ChatSync {
  struct ThreadListState: Sendable {
    let snapshot: [ThreadProjection]
    let snapshotObject: String?
    let source: CachedThreadList
    var events: [ThreadEvent] {
      didSet { cachedProjection = nil }
    }
    var newEvents: [ChatCacheEvent]
    var cursor: ChatCacheCursor
    var replaced: Bool
    var cursorFromServerSnapshot: Bool
    var recoveredExpiredCursor = false

    var needsRebase: Bool { !replaced && events.count > 100 }

    struct Projection {
      let threads: [ChatThread]
      let ids: Set<String>
    }

    // A replacement snapshot or a competing durable read creates a fresh state.
    // Only the event tail can change the replay within this state.
    fileprivate var cachedProjection: Projection?

    // A shared-cache writer can replace a snapshot or an earlier event without
    // advancing the head. Include the tail appended during this request.
    func matches(_ stored: CachedThreadList) -> Bool {
      source.snapshotCursor == stored.snapshotCursor && source.snapshot == stored.snapshot
        && source.events + newEvents == stored.events
    }

    mutating func projection() -> Projection {
      if let cachedProjection { return cachedProjection }
      let threads = ChatThreadReplay.sidebarOrder(
        ChatThreadReplay.replay(snapshot: snapshot.map(\.thread), events: events.map(\.change)))
      let result = Projection(threads: threads, ids: Set(threads.map(\.id)))
      cachedProjection = result
      return result
    }

    var deletedThreadIDs: Set<String> {
      Set(events.lazy.filter { $0.kind == .deleted }.map(\.chatThreadId))
    }

    mutating func list(
      previouslyListed: Set<String> = [], observedEvents: Set<String>? = nil,
      deleted: Set<String>? = nil,
      unavailable: Set<String>, persisted: Bool
    ) -> ThreadList {
      let current = projection()
      let currentIDs = current.ids
      return ThreadList(
        threads: current.threads.filter { !unavailable.contains($0.id) },
        eventIDs: observedEvents ?? Set(events.map(\.id)),
        deletedThreadIDs: (deleted ?? deletedThreadIDs).subtracting(currentIDs).union(unavailable),
        removedThreadIDs: previouslyListed.subtracting(currentIDs),
        removalsToAcknowledge: persisted ? unavailable.subtracting(currentIDs) : [],
        isPersisted: persisted, cursor: cursor)
    }
  }

  func threadAbsences(confirmed: Bool) async -> Set<String> {
    do { return try await cache?.absentThreadIDs(confirmed: confirmed) ?? [] } catch {
      Logger(subsystem: "ai.okou.ios", category: "ChatCache")
        .error(
          "event=chat.cache.unavailable.read.failed error=\(error.localizedDescription, privacy: .private)"
        )
      return []
    }
  }

  public func pendingThreadAbsences() async -> Set<String> {
    await threadAbsences(confirmed: false)
  }

  public func resolveThreadAbsences(dismissing: Set<String>, unavailable: Set<String>) async {
    guard !dismissing.isEmpty || !unavailable.isEmpty else { return }
    do {
      try await cache?.resolveThreadAbsences(dismissing: dismissing, unavailable: unavailable)
    } catch {
      Logger(subsystem: "ai.okou.ios", category: "ChatCache")
        .error(
          "event=chat.cache.absence.resolve.failed error=\(error.localizedDescription, privacy: .private)"
        )
    }
  }

  /// Release a missing-parent marker after the app discarded the draft and the durable list no longer has the row.
  public func acknowledgeRemovedThreads(_ ids: Set<String>) async {
    guard !ids.isEmpty else { return }
    do { try await cache?.forgetUnavailableThreads(ids) } catch {
      Logger(subsystem: "ai.okou.ios", category: "ChatCache")
        .error(
          "event=chat.cache.unavailable.ack.failed error=\(error.localizedDescription, privacy: .private)"
        )
    }
  }

  private struct CachedThreadSnapshot: Decodable {
    enum Format: String, Decodable { case projectEvents }
    let cacheFormat: Format
    let snapshotObject: String?
    let chatThreads: [ThreadProjection]
  }

  func readCachedThreadList(
    newerThan sequence: Int? = nil, excluding previous: ChatCacheCursor? = nil,
    reusing candidate: ThreadListState? = nil
  ) async -> ThreadListState? {
    guard let cache else { return nil }
    do {
      guard let stored = try await cache.loadThreadList() else { return nil }
      let cursor =
        stored.events.last.map { ChatCacheCursor(eventID: $0.id, seqID: $0.seqID) }
        ?? stored.snapshotCursor
      // Consult shared storage on every read so NSE commits remain visible, but
      // avoid decoding and replaying a list the caller has already applied.
      if cursor == previous { return nil }
      if let sequence, cursor.seqID <= sequence { return nil }
      if let candidate, candidate.matches(stored) { return candidate }
      let decoder = APIClient.decoder()
      let snapshot = try decoder.decode(
        CachedThreadSnapshot.self, from: stored.snapshot
      )
      let events = try stored.events.map { row in
        let event = try decoder.decode(ThreadEvent.self, from: row.data)
        guard event.id == row.id, event.seqId == row.seqID else {
          throw ChatError.invalidContract("Cached chat list event identity is invalid.")
        }
        return event
      }
      var previous = stored.snapshotCursor.seqID
      for event in events {
        guard event.seqId > previous else {
          throw ChatError.invalidContract("Cached chat list event order is invalid.")
        }
        previous = event.seqId
      }
      return ThreadListState(
        snapshot: snapshot.chatThreads, snapshotObject: snapshot.snapshotObject, source: stored,
        events: events, newEvents: [], cursor: cursor,
        replaced: false, cursorFromServerSnapshot: false)
    } catch {
      Logger(subsystem: "ai.okou.ios", category: "ChatCache")
        .error(
          "event=chat.cache.list.read.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
        )
      return nil
    }
  }

  func snapshotForRebase(reusing state: ThreadListState) async throws -> ThreadListState? {
    do {
      return try await fetchThreadSnapshot(reusing: state)
    } catch let error as APIClientError where error.statusCode == 401 || error.statusCode == 426 {
      throw error
    } catch {
      Logger(subsystem: "ai.okou.ios", category: "ChatCache")
        .debug(
          "event=chat.cache.list.rebase.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
        )
      return nil
    }
  }

  func emptyThreadSnapshotState(reusing cached: ThreadListState? = nil) throws -> ThreadListState {
    if let cached, cached.snapshot.isEmpty,
      cached.source.snapshotCursor == ChatCacheCursor(eventID: nil, seqID: 0)
    {
      return cached
    }
    let archiveData = try JSONSerialization.data(withJSONObject: ["chatThreads": []])
    return try buildThreadSnapshotState(
      archiveData: archiveData, snapshotObject: nil, latestEventID: nil, latestSeqID: nil)
  }

  func downloadThreadSnapshot(
    url: URL, latestEventID: String?, latestSeqID: Int?, reusing cached: ThreadListState? = nil
  ) async throws -> ThreadListState {
    let snapshotObject = Self.threadSnapshotObject(url)
    if let cached, let snapshotObject, let latestEventID, let latestSeqID,
      cached.snapshotObject == snapshotObject,
      cached.source.snapshotCursor == ChatCacheCursor(eventID: latestEventID, seqID: latestSeqID)
    {
      return cached
    }
    let archiveData = try await client.downloadSnapshot(url)
    return try buildThreadSnapshotState(
      archiveData: archiveData, snapshotObject: snapshotObject, latestEventID: latestEventID,
      latestSeqID: latestSeqID)
  }

  private func buildThreadSnapshotState(
    archiveData: Data, snapshotObject: String?, latestEventID: String?, latestSeqID: Int?
  ) throws -> ThreadListState {
    let projections = try Self.decode(ThreadSnapshotArchive.self, from: archiveData).chatThreads
    guard var cachedSnapshot = try JSONSerialization.jsonObject(with: archiveData) as? [String: Any]
    else { throw APIClientError.incompatibleData }
    cachedSnapshot["cacheFormat"] = CachedThreadSnapshot.Format.projectEvents.rawValue
    cachedSnapshot["snapshotObject"] = snapshotObject
    let cachedData = try JSONSerialization.data(withJSONObject: cachedSnapshot)
    let cursor = ChatCacheCursor(eventID: latestEventID, seqID: latestSeqID ?? 0)
    return ThreadListState(
      snapshot: projections, snapshotObject: snapshotObject,
      source: CachedThreadList(snapshot: cachedData, snapshotCursor: cursor, events: []),
      events: [], newEvents: [], cursor: cursor, replaced: true,
      cursorFromServerSnapshot: true)
  }

  func fetchThreadSnapshot(reusing cached: ThreadListState? = nil) async throws -> ThreadListState {
    let response = try await client.data("/api/chat-threads/snapshot")
    let snapshot = try Self.decode(ThreadSnapshot.self, from: response.data)
    switch snapshot {
    case .inline(let rows, let eventID, let seqID):
      if let cached, rows.isEmpty, eventID == nil, seqID == nil, cached.snapshot.isEmpty,
        cached.source.snapshotCursor == ChatCacheCursor(eventID: nil, seqID: 0)
      {
        return cached
      }
      // The inline response is an empty scope on current APIs. Keep the exact
      // projection JSON for a rollback-window response as well.
      guard let object = try JSONSerialization.jsonObject(with: response.data) as? [String: Any],
        let threads = object["chatThreads"]
      else { throw APIClientError.incompatibleData }
      let archiveData = try JSONSerialization.data(withJSONObject: ["chatThreads": threads])
      return try buildThreadSnapshotState(
        archiveData: archiveData, snapshotObject: nil, latestEventID: eventID, latestSeqID: seqID)
    case .remote(let url, let eventID, let seqID):
      return try await downloadThreadSnapshot(
        url: url, latestEventID: eventID, latestSeqID: seqID, reusing: cached)
    }
  }

  // Only the immutable, scoped object keys from chat-thread-snapshot-object.ts
  // identify reusable archives. Never persist a signed URL or assume a stable redirect.
  private static func threadSnapshotObject(_ url: URL) -> String? {
    guard url.scheme == "https",
      let match = url.path(percentEncoded: true).firstMatch(
        of:
          #//chat-thread-snapshots/v1/[0-9a-f]{64}/delta1-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.json\.gz\z/#
      )
    else { return nil }
    return String(match.output)
  }

  func catchUpThreadEvents(_ initial: ThreadListState) async throws -> ThreadListState {
    var state = initial
    while true {
      do {
        try await loadThreadEventTail(into: &state)
        return state
      } catch let error as APIClientError where error.statusCode == 410 {
        guard !state.cursorFromServerSnapshot else {
          throw ChatError.invalidContract(
            "Chat list cursor expired immediately after its snapshot.")
        }
        state = try await fetchThreadSnapshot()
        state.recoveredExpiredCursor = true
      }
    }
  }

  private func loadThreadEventTail(into state: inout ThreadListState) async throws {
    while true {
      let query =
        state.cursor.seqID > 0
        ? [URLQueryItem(name: "sinceSeqId", value: String(state.cursor.seqID))] : []
      let response = try await client.data("/api/chat-threads/events", query: query)
      let page = try Self.decode(ThreadEventsPage.self, from: response.data)
      let rawEvents = try Self.rawArray("events", in: response.data)
      guard page.events.count == rawEvents.count else { throw APIClientError.incompatibleData }
      for (event, data) in zip(page.events, rawEvents) {
        guard event.seqId > state.cursor.seqID,
          !state.events.contains(where: { $0.id == event.id })
        else { throw ChatError.invalidContract("Chat list events are not ordered.") }
        state.events.append(event)
        state.newEvents.append(ChatCacheEvent(id: event.id, seqID: event.seqId, data: data))
        state.cursor = ChatCacheCursor(eventID: event.id, seqID: event.seqId)
      }
      if !page.events.isEmpty { state.cursorFromServerSnapshot = false }
      if !page.hasMore { return }
      if page.events.isEmpty {
        throw ChatError.invalidContract("Chat list cursor did not advance.")
      }
    }
  }

  /// A competing app/extension write wins even if a reset made its cursor smaller.
  func persistThreadList(
    _ state: inout ThreadListState, startingAt baseline: ChatCacheCursor,
    previouslyListed: Set<String>,
    deletions: Set<String>
  )
    async throws -> Bool
  {
    guard let cache else { return false }
    if state.replaced {
      let listed = state.projection().ids
      return try await cache.replaceThreadList(
        snapshot: state.source.snapshot, cursor: state.source.snapshotCursor,
        events: state.newEvents,
        startingAt: baseline, afterExpiry: state.recoveredExpiredCursor,
        compactedDeletes: deletions.subtracting(state.deletedThreadIDs).subtracting(listed),
        unverifiedAbsences: previouslyListed.subtracting(listed).subtracting(deletions))
    }
    return try await cache.appendThreadEvents(state.newEvents, startingAt: baseline)
  }
}
