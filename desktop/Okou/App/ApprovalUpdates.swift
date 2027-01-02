import Ably
import Foundation
import OkouCore

struct PendingApproval: Equatable, Sendable {
  let actionId: String
  let actionType: String
  let threadId: String?
  let expiresAt: Date
}

/// Subscribes to the member Ably channel for approval lifecycle events, decoupled
/// from the main chat window so approvals arrive even when chat is closed.
@MainActor
final class ApprovalUpdates {
  private struct RealtimeToken: Decodable {
    let token: String
  }

  private struct CreatedPayload: Decodable {
    let actionId: String
    let actionType: String
    let threadId: String?
    let expiresAt: String
  }

  private struct ResolvedPayload: Decodable {
    let actionId: String
    let status: String
  }

  private var realtime: ARTRealtime?
  private var tokens: [UUID: Task<Void, Never>] = [:]
  private let onCreated: @MainActor (PendingApproval) -> Void
  private let onResolved: @MainActor (String) -> Void

  init(
    user: String, org: String, api: APIClient,
    tokenProvider: @escaping @Sendable (Bool) async throws -> String,
    onCreated: @escaping @MainActor (PendingApproval) -> Void,
    onResolved: @escaping @MainActor (String) -> Void
  ) {
    self.onCreated = onCreated
    self.onResolved = onResolved

    let options = ARTClientOptions()
    options.autoConnect = false
    options.clientId = user
    options.useTokenAuth = true
    options.dispatchQueue = .main
    options.authCallback = { [weak self] _, completion in
      Task { @MainActor [weak self] in
        guard let self, realtime != nil else {
          completion(nil, CancellationError())
          return
        }
        let id = UUID()
        tokens[id] = Task { [weak self] in
          defer { self?.tokens[id] = nil }
          do {
            let response = try await api.authenticatedRequest(
              ApiRoutes.platformRealtimeJwt, timeout: 15, tokenProvider: tokenProvider)
            try Task.checkCancellation()
            guard response.status == 200 else {
              throw DesktopFailure("network_error", "Unable to fetch realtime token")
            }
            let jwt = try response.decode(RealtimeToken.self).token
            guard !jwt.isEmpty else {
              throw DesktopFailure("invalid_response", "Empty realtime token")
            }
            completion(jwt as NSString, nil)
          } catch {
            completion(nil, error)
          }
        }
      }
    }

    let connection = ARTRealtime(options: options)
    realtime = connection
    let member = connection.channels.get("user-org:\(user):\(org):member")
    member.subscribe("chatActionCreated") { [weak self] message in
      guard let self, realtime != nil else { return }
      self.handleCreated(message.data)
    }
    member.subscribe("chatActionResolved") { [weak self] message in
      guard let self, realtime != nil else { return }
      self.handleResolved(message.data)
    }
    connection.connect()
  }

  private func handleCreated(_ raw: Any?) {
    guard let payload: CreatedPayload = Self.decode(raw),
      let actionUUID = UUID(uuidString: payload.actionId),
      let expiresAt = Self.parseISO8601(payload.expiresAt),
      expiresAt > Date()
    else { return }
    let normalizedThreadId = payload.threadId.flatMap { UUID(uuidString: $0)?.uuidString.lowercased() }
    let approval = PendingApproval(
      actionId: actionUUID.uuidString.lowercased(),
      actionType: payload.actionType,
      threadId: normalizedThreadId,
      expiresAt: expiresAt)
    onCreated(approval)
  }

  private func handleResolved(_ raw: Any?) {
    guard let payload: ResolvedPayload = Self.decode(raw),
      let actionUUID = UUID(uuidString: payload.actionId)
    else { return }
    onResolved(actionUUID.uuidString.lowercased())
  }

  private static func decode<T: Decodable>(_ raw: Any?) -> T? {
    guard let raw else { return nil }
    let data: Data
    if let text = raw as? String {
      data = Data(text.utf8)
    } else if let rawData = raw as? Data {
      data = rawData
    } else if JSONSerialization.isValidJSONObject(raw),
      let serialized = try? JSONSerialization.data(withJSONObject: raw)
    {
      data = serialized
    } else {
      return nil
    }
    return try? JSONDecoder().decode(T.self, from: data)
  }

  private static func parseISO8601(_ value: String) -> Date? {
    let withFractional = ISO8601DateFormatter()
    withFractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    if let date = withFractional.date(from: value) { return date }
    let standard = ISO8601DateFormatter()
    standard.formatOptions = [.withInternetDateTime]
    return standard.date(from: value)
  }

  func stop() {
    for task in tokens.values { task.cancel() }
    tokens.removeAll()
    let connection = realtime
    realtime = nil
    connection?.close()
  }
}
