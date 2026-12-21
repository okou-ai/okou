extension SQLiteDatabase {
  func historyCursor(threadID: String, schemaVersion: Int) throws -> ChatCacheCursor? {
    let query = try prepare(
      "SELECT cursor_event_id, cursor_seq_id FROM histories WHERE thread_id = ? AND schema_version = ?"
    )
    try query.bind(threadID, at: 1)
    try query.bind(schemaVersion, at: 2)
    guard try query.step() else { return nil }
    return try query.historyCursor()
  }

  /// Read only cursor metadata in the same order as the sorted warming request.
  func readHistoryCursors(
    _ threadIDs: ArraySlice<String>, schemaVersion: Int,
    into cursors: inout [String: ChatCacheCursor]
  ) throws {
    if threadIDs.count == 1, let id = threadIDs.first {
      cursors[id] = try historyCursor(threadID: id, schemaVersion: schemaVersion)
      return
    }
    let placeholders = Array(repeating: "?", count: threadIDs.count).joined(separator: ",")
    let query = try prepare(
      """
      SELECT cursor_event_id, cursor_seq_id, thread_id FROM histories
      WHERE schema_version = ? AND thread_id IN (\(placeholders))
      ORDER BY thread_id
      """)
    try query.bind(schemaVersion, at: 1)
    for (offset, id) in threadIDs.enumerated() {
      try query.bind(id, at: Int32(offset + 2))
    }
    while try query.step() {
      guard let id = query.optionalText(at: 2) else { throw ChatCacheError.corrupt }
      cursors[id] = try query.historyCursor()
    }
  }
}

extension SQLiteStatement {
  fileprivate func historyCursor() throws -> ChatCacheCursor {
    let cursor = ChatCacheCursor(eventID: optionalText(at: 0), seqID: try integer(at: 1))
    guard ChatCacheValidation.validHistoryCursor(cursor) else { throw ChatCacheError.corrupt }
    return cursor
  }
}
