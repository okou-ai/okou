import ChatDomain
import Foundation
import OSLog

public actor ChatSync {
  public struct ThreadList: Sendable {
    public let threads: [ChatThread]
    public let eventIDs: Set<String>
    public let deletedThreadIDs: Set<String>
    public let removedThreadIDs: Set<String>
    public let removalsToAcknowledge: Set<String>
    public let isPersisted: Bool
    public let cursor: ChatCacheCursor
  }

  public struct ThreadListWithIndicators: Sendable {
    public let threads: [ChatThread]
    public let indicators: Indicators?
    public let eventIDs: Set<String>
    public let cursor: ChatCacheCursor
  }

  let client: APIClient
  private let chatEventSchemaVersion = 9
  private typealias CachedHistory = ChatHistoryIO.State
  private var historyIO: ChatHistoryIO {
    ChatHistoryIO(client: client, cache: cache, schemaVersion: chatEventSchemaVersion)
  }
  private func readCachedHistory(threadID: String) async -> CachedHistory? {
    await historyIO.readCachedHistory(threadID: threadID, memory: histories[threadID])
  }
  let cache: ChatCache?
  var artifactDirectory: ArtifactDirectory?
  var connectorDirectory: MemberConnectorDirectory?
  var connectorRead: (revision: Int, task: Task<Bool, Error>)?
  var connectorRevision = 0
  var loadedConnectorRevision = 0
  var pendingChatThreadsFrontier: SyncFrontierStream?
  var pendingProjectsFrontier: SyncFrontierStream?
  var pendingArtifactsFrontier: (artifacts: SyncFrontierStream, favorites: SyncFrontierStream)?
  var pendingConnectorsFrontier: (accounts: SyncFrontierStream, permissions: SyncFrontierStream)?
  var pendingDevicesFrontier: SyncFrontierStream?
  private var indicatorState = ChatIndicatorCacheState()
  private var histories: [String: CachedHistory] = [:]
  private var readingHistories = Set<String>()
  private struct HistoryWaiter {
    let id: UUID
    let continuation: CheckedContinuation<Bool, Never>
  }
  private var historyWaiters: [String: [HistoryWaiter]] = [:]

  public init(client: APIClient, cache: ChatCache? = nil) {
    self.client = client
    self.cache = cache
  }

  /// Dirty rows survive a failed write until a later catch-up persists them.
  public func releaseHistory(threadID: String) -> Bool {
    guard !readingHistories.contains(threadID) else { return false }
    if cache != nil,
      let history = histories[threadID], history.replaced || !history.newRows.isEmpty
    {
      return false
    }
    histories[threadID] = nil
    return true
  }

  public func markThreadUnavailable(_ id: String) async throws {
    try await cache?.markThreadUnavailable(id)
  }

  public func cachedThreads() async -> [ChatThread]? {
    await cachedThreadList()?.threads
  }

  /// A reader of a committed cursor only needs a different head, even when a reset lowered its sequence.
  public func cachedThreadList(
    newerThan sequence: Int? = nil, excluding cursor: ChatCacheCursor? = nil
  ) async -> ThreadList? {
    await restoreThreadList(newerThan: sequence, excluding: cursor)?.list
  }

  /// Keep the decoded input only until the first foreground refresh.
  public struct ThreadListSeed: Sendable {
    fileprivate let owner: ChatSync
    fileprivate let state: ThreadListState
  }

  public func restoreThreadList(
    newerThan sequence: Int? = nil, excluding cursor: ChatCacheCursor? = nil
  ) async -> (list: ThreadList, seed: ThreadListSeed)? {
    guard var cached = await readCachedThreadList(newerThan: sequence, excluding: cursor) else {
      return nil
    }
    let unavailable = await threadAbsences(confirmed: true)
    let list = cached.list(unavailable: unavailable, persisted: true)
    return (list, ThreadListSeed(owner: self, state: cached))
  }

  public func cachedHistory(threadID: String) async -> ChatHistory? {
    guard let cached = await readCachedHistory(threadID: threadID) else { return nil }
    return try? ChatEventProjection.history(rows: cached.rows.map(\.event))
  }

}

extension ChatSync {
  public func threads() async throws -> [ChatThread] {
    try await threadsWithIndicators().threads
  }

  public func threadsWithIndicators() async throws -> ThreadListWithIndicators {
    let result = try await threadList()
    let indicators: Indicators?
    do {
      indicators = try await self.indicators()
    } catch let error as APIClientError where error.statusCode == 401 || error.statusCode == 426 {
      throw error
    } catch is CancellationError {
      throw CancellationError()
    } catch {
      Logger(subsystem: "ai.okou.ios", category: "ChatSync")
        .info(
          "event=chat.indicators.read.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
        )
      indicators = nil
    }
    let threads = result.threads.map { thread in
      var updated = thread
      updated.indicator = indicators?.threads[thread.id]
      updated.unreadAt = indicators?.unreadAt[thread.id]
      if thread.isMuted && updated.indicator == .unread { updated.indicator = nil }
      return updated
    }
    return ThreadListWithIndicators(
      threads: threads, indicators: indicators, eventIDs: result.eventIDs, cursor: result.cursor)
  }

  /// Synchronize list metadata independently of unread and running-state reads.
  public func threadList(reusing seed: ThreadListSeed? = nil) async throws -> ThreadList {
    try await synchronizeThreadList(
      requirePersistence: false, reusing: seed?.owner === self ? seed?.state : nil)
  }

  /// Cache navigation without fetching indicators or marking any conversation read.
  public func prefetchThreadList() async throws {
    _ = try await synchronizeThreadList(requirePersistence: true)
  }

  private func synchronizeThreadList(
    requirePersistence: Bool, reusing restored: ThreadListState? = nil
  ) async throws -> ThreadList {
    let frontier = pendingChatThreadsFrontier
    pendingChatThreadsFrontier = nil
    let cached = await readCachedThreadList(reusing: restored)
    if frontier?.action == .upToDate, var cached {
      let unavailable = await threadAbsences(confirmed: true)
      return cached.list(
        previouslyListed: cached.projection().ids,
        observedEvents: Set(cached.events.map(\.id)),
        deleted: cached.deletedThreadIDs,
        unavailable: unavailable,
        persisted: true)
    }
    var state: ThreadListState
    let baseline: ChatCacheCursor?
    var needsTail = true
    if frontier?.action == .snapshot {
      if let cursor = cached?.cursor {
        baseline = cursor
      } else {
        baseline = try? await cache?.threadListCursor()
      }
      if let url = frontier?.url {
        state = try await downloadThreadSnapshot(
          url: url,
          latestEventID: frontier?.latestEventId,
          latestSeqID: frontier?.throughSeq.map(Int.init),
          reusing: cached)
        needsTail = frontier?.hasTail != false
      } else if frontier?.hasTail == false {
        state = try emptyThreadSnapshotState(reusing: cached)
        needsTail = false
      } else {
        state = try await fetchThreadSnapshot()
      }
    } else if let cached {
      state = cached
      baseline = cached.cursor
    } else {
      // Legacy projections may not decode. Still guard their durable cursor during repair.
      baseline = try? await cache?.threadListCursor()
      state = try await fetchThreadSnapshot()
    }
    let previousIDs = state.projection().ids
    if needsTail {
      // With a long cached tail, check the snapshot first so one incremental read
      // also covers events published while the snapshot request was in flight.
      let checkedEarly = state.needsRebase
      let candidate = checkedEarly ? try await snapshotForRebase(reusing: state) : nil
      state = try await catchUpThreadEvents(state)
      if state.needsRebase {
        // A tail that just crossed the threshold still needs a read after the check.
        let next = checkedEarly ? candidate : try await snapshotForRebase(reusing: state)
        if let next, next.replaced || !checkedEarly {
          state = try await catchUpThreadEvents(next)
        }
      }
    }
    // Observe deletions from the original cursor even when a new snapshot covers them.
    var eventIDs = Set(state.events.map(\.id))
    var deletedIDs = (cached?.deletedThreadIDs ?? []).union(state.deletedThreadIDs)
    var persisted = false
    do {
      persisted = try await persistThreadList(
        &state, startingAt: baseline ?? ChatCacheCursor(eventID: nil, seqID: 0),
        previouslyListed: previousIDs, deletions: deletedIDs)
      if let durable = await readCachedThreadList(reusing: persisted ? state : nil) {
        state = durable
        if !persisted { deletedIDs.removeAll() }
        persisted = true
        eventIDs.formUnion(durable.events.map(\.id))
        deletedIDs.formUnion(durable.deletedThreadIDs)
      } else if !persisted, requirePersistence {
        throw ChatCacheError.unavailable
      }
    } catch {
      if requirePersistence { throw error }
      Logger(subsystem: "ai.okou.ios", category: "ChatCache")
        .error(
          "event=chat.cache.list.save.failed error=\(error.localizedDescription, privacy: .private)"
        )
    }
    let unavailable = await threadAbsences(confirmed: true)
    let list = state.list(
      previouslyListed: previousIDs, observedEvents: eventIDs, deleted: deletedIDs,
      unavailable: unavailable, persisted: persisted)
    for removedID in list.removedThreadIDs {
      histories.removeValue(forKey: removedID)
      do {
        try await cache?.deleteHistory(threadID: removedID)
      } catch {
        Logger(subsystem: "ai.okou.ios", category: "ChatCache")
          .error(
            "event=chat.cache.history.delete.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
          )
      }
    }
    return list
  }

}

extension ChatSync {
  public func cachedIndicators() async -> CachedChatIndicators? {
    guard let cache else { return indicatorState.snapshot }
    do {
      return try await cache.loadIndicators()
    } catch {
      logIndicatorCacheFailure(error)
      // A process-local counter cannot stand in for the shared cache revision.
      // The mounted list already owns its last confirmed presentation.
      return nil
    }
  }

  public func indicators() async throws -> Indicators {
    if let result = try await liveIndicators() { return result }
    guard let current = await cachedIndicators() else { throw CancellationError() }
    return current.indicators
  }

  /// A superseded read cannot establish which runs are active. Only unread
  /// timestamps survive in the shared cache, even when the winning read was live.
  public func liveIndicators() async throws -> Indicators? {
    let localRequest = indicatorState.beginRead()
    let request: ChatIndicatorsRead?
    do { request = try await cache?.beginIndicatorsRead() } catch {
      logIndicatorCacheFailure(error)
      request = nil
    }
    let result: Indicators = try await client.request("/api/indicators")
    try Task.checkCancellation()
    guard indicatorState.accepts(localRequest) else { return nil }
    if let request, let cache {
      do {
        guard try await cache.saveIndicators(result, request: request) else { return nil }
      } catch is CancellationError {
        throw CancellationError()
      } catch { logIndicatorCacheFailure(error) }
    }
    try Task.checkCancellation()
    guard indicatorState.save(result, request: localRequest) else { return nil }
    return result
  }

  func changeReadState(_ change: ChatReadStateChange) async {
    // Fence the in-flight local readers before suspending for disk metadata.
    indicatorState.change(change)
    let threads: [ChatThread]
    if case .invalidated = change {
      threads = []
    } else {
      threads = await cachedThreads() ?? []
    }
    do { try await cache?.changeReadState(change, threads: threads) } catch {
      logIndicatorCacheFailure(error)
    }
  }

  private func logIndicatorCacheFailure(_ error: Error) {
    Logger(subsystem: "ai.okou.ios", category: "ChatCache")
      .error(
        "event=chat.cache.unread.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
      )
  }

  /// Both push entry points own and cancel the optional indicators read. It
  /// starts alongside history, but cannot extend the core prefetch deadline.
  public func prefetchNotification(threadID: String, tailOnly: Bool = false) async throws {
    try await withThrowingTaskGroup(of: Void.self) { group in
      group.addTask {
        do { _ = try await self.indicators() } catch {
          if !Task.isCancelled {
            Logger(subsystem: "ai.okou.ios", category: "ChatSync")
              .info(
                "event=notifications.unread.read.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
              )
          }
        }
      }
      defer { group.cancelAll() }
      if tailOnly {
        try await prefetchHistoryTail(threadID: threadID)
      } else {
        try await prefetchHistory(threadID: threadID)
      }
      try Task.checkCancellation()
      try await prefetchThreadList()
    }
  }

  /// Populate unopened conversations without retaining their projections or blocking a foreground read.
  public func warmHistories(threadIDs: [String]) async throws {
    guard let cache else { return }
    let ids = Array(Set(threadIDs)).sorted()
    guard !ids.isEmpty else { return }
    let cursors = try await warmingCursors(for: ids, cache: cache)
    let body = try JSONSerialization.data(
      withJSONObject: ids.map { [$0, cursors[$0]?.lastSeqId ?? 0] as [Any] })
    let data = try await client.data("/api/chat/events/catch-up", method: "POST", body: body).data
    let response = try Self.decode(EventCatchUpResponse.self, from: data)
    let missing = Set(response.notFoundThreads)
    guard missing.count == response.notFoundThreads.count,
      missing.isDisjoint(with: response.events.keys),
      missing.union(response.events.keys) == Set(ids),
      let object = try JSONSerialization.jsonObject(with: data) as? [String: Any],
      let rawEvents = object["events"] as? [String: [Any]]
    else { throw ChatError.invalidContract("Chat history catch-up returned an invalid partition.") }
    for (id, rows) in response.events {
      try ChatHistoryIO.validate(rows: rows, threadID: id, after: cursors[id]?.lastSeqId ?? 0)
      guard rawEvents[id]?.count == rows.count else { throw APIClientError.incompatibleData }
    }
    // Save the validated updates before a slow or failed snapshot can hold up other chats.
    let ready = missing.isEmpty ? ids : ids.filter { !missing.contains($0) }
    for id in ready + response.notFoundThreads {
      try Task.checkCancellation()
      let cursor = cursors[id] ?? .start
      var rebuilt: CachedHistory?
      if missing.contains(id) {
        // Network work stays outside the per-thread read lock. Opening the chat can overtake it.
        let snapshot = try await historyIO.loadSnapshot(threadID: id)
        rebuilt = try await historyIO.catchUpHistory(threadID: id, initial: snapshot)
      } else if response.events[id]?.isEmpty == true, cursors[id] != nil {
        continue
      }
      guard readingHistories.insert(id).inserted else { continue }
      defer { finishHistoryRead(threadID: id) }
      let current = await readCachedHistory(threadID: id)
      try Task.checkCancellation()
      // A foreground read may have advanced while the batch was in flight.
      guard (current?.cursor ?? .start) == cursor else { continue }
      var next: CachedHistory
      if let rebuilt {
        next = rebuilt
      } else {
        next =
          current
          ?? CachedHistory(
            rows: [], rawRows: [], newRows: [], cursor: .start,
            replaced: true, cursorFromServerSnapshot: false)
        guard let rows = response.events[id], let raw = rawEvents[id] else {
          throw APIClientError.incompatibleData
        }
        let entries = try zip(rows, raw).map { row, value in
          ChatCacheEvent(
            id: row.id, seqID: row.seqId, data: try JSONSerialization.data(withJSONObject: value))
        }
        next.rows.append(contentsOf: rows)
        next.rawRows.append(contentsOf: entries)
        next.newRows.append(contentsOf: entries)
        if let last = rows.last {
          next.cursor = EventCursor(lastEventId: last.id, lastSeqId: last.seqId)
        }
      }
      let saved = await historyIO.persistHistory(next, threadID: id)
      if saved {
        next.newRows = []
        next.replaced = false
      }
      next.cursorFromServerSnapshot = false
      // Only resident readers retain raw history, including their dirty-write recovery state.
      // An unsuccessful speculative write must not fill memory with unopened conversations.
      if histories[id] != nil { histories[id] = next }
    }
  }

  private func warmingCursors(for ids: [String], cache: ChatCache) async throws
    -> [String: EventCursor]
  {
    var cursors = [String: EventCursor](minimumCapacity: ids.count)
    var missing: [String] = []
    for id in ids {
      try Task.checkCancellation()
      if let cursor = histories[id]?.cursor {
        cursors[id] = cursor
      } else {
        missing.append(id)
      }
    }

    // Release the cache actor between batches so foreground reads can overtake warming.
    var remaining = missing[...]
    while !remaining.isEmpty {
      let batch = remaining.prefix(100)
      let stored = try await cache.loadHistoryCursorBatch(
        threadIDs: batch, schemaVersion: chatEventSchemaVersion)
      try Task.checkCancellation()
      for (id, cursor) in stored {
        cursors[id] = EventCursor(lastEventId: cursor.eventID, lastSeqId: cursor.seqID)
      }
      remaining = remaining.dropFirst(batch.count)
    }
    return cursors
  }

  public func activitySummary(threadID: String, runID: String) async throws -> ChatActivitySummary {
    try await client.activitySummary(threadID: threadID, runID: runID)
  }

  public func recommendedFollowup(threadID: String, userEventID: String) async throws
    -> ChatRecommendedFollowup?
  {
    try await client.recommendedFollowup(threadID: threadID, userEventID: userEventID)
  }

  public func eventHistory(threadID: String) async throws -> ChatHistory {
    let history = try await readHistory(threadID: threadID, requirePersistence: false)
    return try ChatEventProjection.history(rows: history.rows.map(\.event))
  }

  /// Reads the chat itself; a confirmed missing chat throws `UnavailableChatThread`.
  public func confirmThreadAvailable(threadID: String) async throws {
    let _: ThreadDetail = try await withExistingChatThread(threadID, at: .detail) {
      try await self.client.request("/api/chat-threads/\(threadID)")
    }
  }

  /// Extension catch-up reads only the durable cursor and one event page at a time.
  /// SQLite arbitrates overlapping app/extension writers; no UI history is retained.
  public func prefetchHistoryTail(threadID: String) async throws {
    guard let cache else { throw ChatCacheError.unavailable }
    var cursor = try await cache.loadHistoryCursor(
      threadID: threadID, schemaVersion: chatEventSchemaVersion)
    var fromSnapshot = false
    var confirmFreshTail = false
    func rebuild() async throws -> ChatCacheCursor {
      let snapshot = try await historyIO.loadSnapshot(threadID: threadID)
      guard await historyIO.persistHistory(snapshot, threadID: threadID),
        let cursor = try await cache.loadHistoryCursor(
          threadID: threadID, schemaVersion: chatEventSchemaVersion)
      else { throw ChatCacheError.unavailable }
      return cursor
    }
    if cursor == nil {
      cursor = try await rebuild()
      fromSnapshot = true
      confirmFreshTail = true
    }
    while let current = cursor {
      try Task.checkCancellation()
      do {
        var query = [
          URLQueryItem(name: "sinceSeqId", value: String(current.seqID)),
          URLQueryItem(name: "limit", value: "50")
        ]
        if let id = current.eventID { query.append(URLQueryItem(name: "sinceEventId", value: id)) }
        let response = try await client.data(
          "/api/chat-threads/\(threadID)/event-rows", query: query)
        let page = try Self.decode(EventRowsPage.self, from: response.data)
        let raw = try Self.rawArray("rows", in: response.data)
        try ChatHistoryIO.validate(rows: page.rows, threadID: threadID, after: current.seqID)
        let expected =
          page.rows.last.map { EventCursor(lastEventId: $0.id, lastSeqId: $0.seqId) }
          ?? EventCursor(lastEventId: current.eventID, lastSeqId: current.seqID)
        guard page.rows.count == raw.count, page.cursor.isValid, page.cursor == expected,
          !page.hasMore || !page.rows.isEmpty
        else { throw APIClientError.incompatibleData }
        let entries = zip(page.rows, raw).map { row, data in
          ChatCacheEvent(id: row.id, seqID: row.seqId, data: data)
        }
        try await cache.appendHistory(
          threadID: threadID, rows: entries,
          cursor: ChatCacheCursor(eventID: page.cursor.lastEventId, seqID: page.cursor.lastSeqId),
          schemaVersion: chatEventSchemaVersion)
        cursor = try await cache.loadHistoryCursor(
          threadID: threadID, schemaVersion: chatEventSchemaVersion)
        if !page.rows.isEmpty { fromSnapshot = false }
        let more = page.hasMore || confirmFreshTail
        confirmFreshTail = false
        if !more { break }
      } catch let error as APIClientError where error.statusCode == 410 {
        guard !fromSnapshot else {
          throw ChatError.invalidContract("History cursor expired immediately after its snapshot.")
        }
        cursor = try await rebuild()
        fromSnapshot = true
        confirmFreshTail = true
      }
    }
    guard cursor != nil else { throw ChatCacheError.unavailable }
  }

  /// Persist raw events without building UI projections or updating read cursors.
  public func prefetchHistory(threadID: String) async throws {
    _ = try await readHistory(threadID: threadID, requirePersistence: true)
  }

  private func readHistory(
    threadID: String, requirePersistence: Bool
  ) async throws -> CachedHistory {
    // Actor methods can interleave at every network/cache await. Serialize each
    // thread's catch-up and durable cursor update, including calls from Stop.
    if !readingHistories.insert(threadID).inserted {
      let id = UUID()
      let acquired = await withTaskCancellationHandler {
        await withCheckedContinuation { continuation in
          if Task.isCancelled {
            continuation.resume(returning: false)
          } else {
            historyWaiters[threadID, default: []].append(
              HistoryWaiter(id: id, continuation: continuation))
          }
        }
      } onCancel: {
        Task { await self.cancelHistoryWaiter(threadID: threadID, id: id) }
      }
      guard acquired else { throw CancellationError() }
    }
    defer { finishHistoryRead(threadID: threadID) }
    try Task.checkCancellation()
    return try await loadHistory(threadID: threadID, requirePersistence: requirePersistence)
  }

  private func cancelHistoryWaiter(threadID: String, id: UUID) {
    guard var waiters = historyWaiters[threadID],
      let index = waiters.firstIndex(where: { $0.id == id })
    else { return }
    let waiter = waiters.remove(at: index)
    historyWaiters[threadID] = waiters.isEmpty ? nil : waiters
    waiter.continuation.resume(returning: false)
  }

  private func finishHistoryRead(threadID: String) {
    if var waiters = historyWaiters[threadID], !waiters.isEmpty {
      let next = waiters.removeFirst()
      historyWaiters[threadID] = waiters.isEmpty ? nil : waiters
      next.continuation.resume(returning: true)
    } else {
      readingHistories.remove(threadID)
    }
  }

  private func loadHistory(
    threadID: String, requirePersistence: Bool
  ) async throws -> CachedHistory {
    let cached = await readCachedHistory(threadID: threadID)
    var history: CachedHistory
    if let cached {
      history = cached
    } else {
      history = try await historyIO.loadSnapshot(threadID: threadID)
    }
    history = try await historyIO.catchUpHistory(threadID: threadID, initial: history)
    if await historyIO.persistHistory(history, threadID: threadID) {
      history.newRows = []
      history.replaced = false
    } else if requirePersistence {
      throw ChatCacheError.unavailable
    }
    history.cursorFromServerSnapshot = false
    histories[threadID] = history
    if let durable = await readCachedHistory(threadID: threadID),
      durable.cursor.lastSeqId > history.cursor.lastSeqId
    {
      histories[threadID] = durable
      return durable
    }
    return history
  }
}
