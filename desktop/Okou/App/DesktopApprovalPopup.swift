import ClerkKit
import Foundation
import OkouCore

/// Coordinates the non-activating floating approval window and pending queue for
/// one verified workspace, independent of whether the main chat window is open.
@MainActor
final class DesktopApprovalPopup {
  struct Configuration: Encodable {
    let previewCredential: String?
    let usePreviewGateway: Bool
    let destination: URL
    let transfer: URL?
    let userId: String
    let orgId: String
    let actionId: String
  }

  private struct Reply: Decodable {
    let id: UUID
    let event: String
  }

  private struct ActionEvent: Decodable {
    let action: String
    let actionId: String?
    let threadId: String?
  }

  private let previewCredential: String?
  private let usePreviewGateway: Bool
  private let send: @MainActor @Sendable (DesktopEvent) -> Void

  var onChange: (() -> Void)?
  var onOpenThread: ((String) -> Void)?

  private(set) var pending: [PendingApproval] = []
  private var activeActionId: String?
  private var windowId: UUID?
  private var owner: DesktopSessionIdentity?
  private var destinationOrigin: URL?
  private weak var session: DesktopSessionCoordinator?
  private var preferences: Preferences?
  private var chatReadyProvider: (() -> Bool)?
  private var prepareTask: Task<Void, Never>?
  private var expiryTask: Task<Void, Never>?
  private var currentResume = false
  private var allowSessionRetry = true
  private var dismissed = false

  init(
    previewCredential: String?, usePreviewGateway: Bool,
    send: @escaping @MainActor @Sendable (DesktopEvent) -> Void
  ) {
    self.previewCredential = previewCredential
    self.usePreviewGateway = usePreviewGateway
    self.send = send
  }

  func enqueue(
    _ item: PendingApproval, identity: DesktopSessionIdentity, destinationOrigin: URL,
    session: DesktopSessionCoordinator, preferences: Preferences,
    chatReady: @escaping () -> Bool
  ) {
    guard session.validateApprovalSession(identity), item.expiresAt > Date() else { return }
    pruneExpired()
    guard !pending.contains(where: { $0.actionId == item.actionId }) else { return }
    owner = identity
    self.destinationOrigin = destinationOrigin
    self.session = session
    self.preferences = preferences
    chatReadyProvider = chatReady
    pending.append(item)
    dismissed = false
    scheduleExpirySweep()
    if activeActionId == nil {
      openWindow(for: item, allowRetry: true)
    }
    onChange?()
  }

  func resolve(actionId: String) {
    let normalized = actionId.lowercased()
    let beforeCount = pending.count
    pending.removeAll { $0.actionId == normalized }
    pruneExpired()
    let wasActive = activeActionId == normalized
    if wasActive {
      closeWindowOnly()
      if !dismissed, let next = pending.first {
        openWindow(for: next, allowRetry: true)
      }
    }
    scheduleExpirySweep()
    if wasActive || pending.count != beforeCount {
      onChange?()
    }
  }

  func reopenPending(
    identity: DesktopSessionIdentity, destinationOrigin: URL,
    session: DesktopSessionCoordinator, preferences: Preferences,
    chatReady: @escaping () -> Bool
  ) {
    guard session.validateApprovalSession(identity) else { return }
    pruneExpired()
    guard let next = pending.first else {
      onChange?()
      return
    }
    owner = identity
    self.destinationOrigin = destinationOrigin
    self.session = session
    self.preferences = preferences
    chatReadyProvider = chatReady
    dismissed = false
    openWindow(for: next, allowRetry: true)
    onChange?()
  }

  func receive(_ message: String) {
    guard let reply = try? JSONDecoder().decode(Reply.self, from: Data(message.utf8)),
      reply.id == windowId
    else { return }
    guard let identity = owner, let session, session.validateApprovalSession(identity) else {
      stop()
      return
    }
    switch reply.event {
    case "ready":
      if !currentResume {
        try? preferences?.setChatSession(identity)
      }
    case "dismiss":
      dismissed = true
      closeWindowOnly()
      onChange?()
    case "auth-failed":
      let actionId = activeActionId
      let canRetry = allowSessionRetry && currentResume && (chatReadyProvider?() != true)
      closeWindowOnly()
      if canRetry, let actionId, let item = pending.first(where: { $0.actionId == actionId }) {
        try? preferences?.setChatSession(nil)
        openWindow(for: item, allowRetry: false)
      }
    case "failed":
      closeWindowOnly()
    default:
      guard let event = try? JSONDecoder().decode(ActionEvent.self, from: Data(reply.event.utf8))
      else { return }
      switch event.action {
      case "settled":
        if let id = event.actionId, UUID(uuidString: id) != nil {
          resolve(actionId: id)
        }
      case "openThread":
        if let threadId = event.threadId, UUID(uuidString: threadId) != nil {
          onOpenThread?(threadId)
        }
      default:
        break
      }
    }
  }

  private func openWindow(for item: PendingApproval, allowRetry: Bool) {
    guard let identity = owner, let orgId = identity.organizationId,
      let destinationOrigin, let session, let preferences,
      session.validateApprovalSession(identity)
    else { return }
    closeWindowOnly()

    let id = UUID()
    let destination = destinationOrigin
      .appendingPathComponent("actions")
      .appendingPathComponent(item.actionId)
    let resume = allowRetry && preferences.canResumeChat(for: identity)
    windowId = id
    activeActionId = item.actionId
    currentResume = resume
    allowSessionRetry = allowRetry

    prepareTask = Task { [weak self] in
      var transfer: URL?
      if !resume {
        do {
          let link = try await Clerk.shared.auth.prepareSessionTransfer(
            destination: destination, presentation: .webView)
          transfer = link.url
        } catch {
          if let self, self.windowId == id {
            self.closeWindowOnly()
          }
          return
        }
      }
      guard let self, self.windowId == id, session.validateApprovalSession(identity) else {
        return
      }
      let config = Configuration(
        previewCredential: previewCredential,
        usePreviewGateway: usePreviewGateway,
        destination: destination,
        transfer: transfer,
        userId: identity.userId,
        orgId: orgId,
        actionId: item.actionId)
      send(.openApproval(id: id, config: config))
    }
  }

  private func pruneExpired() {
    let now = Date()
    let expiredActive = activeActionId.map { id in
      pending.first(where: { $0.actionId == id })?.expiresAt ?? .distantPast <= now
    } ?? false
    pending.removeAll { $0.expiresAt <= now }
    if expiredActive {
      closeWindowOnly()
      if !dismissed, let next = pending.first {
        openWindow(for: next, allowRetry: true)
      }
    }
  }

  private func scheduleExpirySweep() {
    expiryTask?.cancel()
    expiryTask = nil
    guard let soonest = pending.map(\.expiresAt).min() else { return }
    let delay = max(1, soonest.timeIntervalSinceNow)
    expiryTask = Task { [weak self] in
      do { try await Task.sleep(for: .seconds(delay)) } catch { return }
      guard let self, !Task.isCancelled else { return }
      let before = pending.count
      pruneExpired()
      scheduleExpirySweep()
      if pending.count != before {
        onChange?()
      }
    }
  }

  private func closeWindowOnly() {
    prepareTask?.cancel()
    prepareTask = nil
    if let windowId {
      send(.closeApproval(id: windowId))
    }
    windowId = nil
    activeActionId = nil
  }

  func stop() {
    expiryTask?.cancel()
    expiryTask = nil
    closeWindowOnly()
    let hadPending = !pending.isEmpty
    pending.removeAll()
    owner = nil
    destinationOrigin = nil
    session = nil
    preferences = nil
    chatReadyProvider = nil
    dismissed = false
    if hadPending {
      onChange?()
    }
  }
}
