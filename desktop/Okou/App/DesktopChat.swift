import ClerkKit
import Foundation
import OkouCore

/// One verified native session owns one chat window. Every reply is scoped
/// to its opening, even if the same user signs back in during a reload.
@MainActor
final class DesktopChat {
  private let previewCredential: String?
  private let usePreviewGateway: Bool
  private let send: @MainActor @Sendable (DesktopEvent) -> Void

  init(
    previewCredential: String?, usePreviewGateway: Bool,
    send: @escaping @MainActor @Sendable (DesktopEvent) -> Void
  ) {
    self.previewCredential = previewCredential
    self.usePreviewGateway = usePreviewGateway
    self.send = send
  }

  struct Computer: Encodable, Equatable {
    let name: String
    let version: String
    let deviceId: String?
    let status: String
    let permissionsReady: Bool
    let chromeAvailable: Bool
    let chromeProfiles: Int
    let computersAvailable: Bool
    let supportsLocalTerminal = true
    let supportsAgentViewer = true
    let supportsTerminalSession = true
    let supportsInWindowSettings = true
    let canCheckForUpdates: Bool
    let availableUpdateVersion: String?
    let busy: Bool
    let access: String?
    let settings: Settings
  }

  struct Settings: Encodable, Equatable {
    let keepAwake: Bool
    let accessibility: Bool
    let screenRecording: Bool
    let accessUpdating: Bool
    let accessError: String?
    let profiles: [ChromeProfile]
    let chromeNotice: String?
    let email: String
    let workspace: String
  }

  struct Configuration: Encodable {
    let previewCredential: String?
    let usePreviewGateway: Bool
    let destination: URL
    let transfer: URL?
    let userId: String
    let orgId: String
  }

  private struct Reply: Decodable {
    let id: UUID
    let event: String
  }

  private var window: UUID?
  private var owner: DesktopSessionIdentity?
  private var prepare: Task<Void, Never>?
  private var timeout: Task<Void, Never>?
  private var listener: ((String) -> Void)?
  private var wantsSettings = false
  private var pendingThread: String?
  private var lastComputer: Computer?
  private(set) var ready = false

  func receive(_ message: String) {
    guard let reply = try? JSONDecoder().decode(Reply.self, from: Data(message.utf8)),
      reply.id == window
    else { return }
    listener?(reply.event)
  }

  func update(_ computer: Computer) {
    guard ready, let window, lastComputer != computer else { return }
    lastComputer = computer
    send(.update(id: window, computer: computer))
  }

  func resumeConnector(_ result: DesktopConnectorReturn) {
    guard ready, let window else { return }
    send(.connector(id: window, result: result))
  }

  func showThread(_ id: String) {
    guard UUID(uuidString: id) != nil else { return }
    if ready, let window {
      pendingThread = nil
      send(.thread(id: window, threadId: id))
    } else {
      pendingThread = id
    }
  }

  func open(
    identity: DesktopSessionIdentity, destination: URL, session: DesktopSessionCoordinator,
    preferences: Preferences, settings: Bool,
    onRequest: @escaping (DesktopChatRequest) -> Void,
    onOpened: @escaping () -> Void, onFailure: @escaping () -> Void,
    allowSessionRetry: Bool = true
  ) {
    guard let orgId = identity.organizationId, session.validateChatSession(identity) else {
      stop()
      return
    }
    if owner == identity, let window {
      if ready {
        send(.show(id: window, settings: settings))
        onOpened()
      } else if settings {
        wantsSettings = true
      }
      return
    }
    stop()
    let id = UUID()
    window = id
    owner = identity
    wantsSettings = settings
    let resume = allowSessionRetry && preferences.canResumeChat(for: identity)

    @MainActor func recover(_ chat: DesktopChat, retry: Bool) {
      let pendingSettings = chat.wantsSettings
      chat.stop()
      chat.prepare = Task { [weak chat] in
        let result = await session.recoverChatSession(for: identity, allowRetry: retry)
        guard !Task.isCancelled, let chat else { return }
        switch result {
        case .ignore: return
        case .showFailure: onFailure()
        case .reopen:
          chat.open(
            identity: identity, destination: destination, session: session,
            preferences: preferences, settings: pendingSettings, onRequest: onRequest,
            onOpened: onOpened, onFailure: onFailure, allowSessionRetry: false)
        }
      }
    }

    listener = { [weak self] event in
      guard let self, self.window == id, session.validateChatSession(identity) else { return }
      switch event {
      case "ready" where !ready:
        if !resume { try? preferences.setChatSession(identity) }
        ready = true
        onOpened()
        if let threadId = pendingThread {
          pendingThread = nil
          send(.thread(id: id, threadId: threadId))
          if wantsSettings {
            send(.show(id: id, settings: true))
            wantsSettings = false
          }
        } else {
          send(.show(id: id, settings: wantsSettings))
          wantsSettings = false
        }
      case "auth-failed":
        try? preferences.setChatSession(nil)
        recover(self, retry: allowSessionRetry && (resume || ready))
      case "failed":
        stop()
        onFailure()
      default:
        guard ready, let request = DesktopChatRequest.parse(event) else { return }
        if let current = request.currentOrgId, current != orgId { return }
        onRequest(request)
      }
    }

    // Bound the native transfer separately. Electron owns all page deadlines.
    timeout = Task { [weak self] in
      do { try await Task.sleep(for: .seconds(60)) } catch { return }
      guard let self, window == id else { return }
      listener?("failed")
    }
    prepare = Task { [weak self] in
      var transfer: URL?
      if !resume {
        do {
          let link = try await Clerk.shared.auth.prepareSessionTransfer(
            destination: destination, presentation: .webView)
          transfer = link.url
        } catch {
          if let self, window == id { recover(self, retry: false) }
          return
        }
      }
      guard let self, window == id, session.validateChatSession(identity) else { return }
      timeout?.cancel()
      let config = Configuration(
        previewCredential: previewCredential, usePreviewGateway: usePreviewGateway,
        destination: destination, transfer: transfer, userId: identity.userId, orgId: orgId)
      send(.open(id: id, config: config))
    }
  }

  func stop() {
    if let window { send(.close(id: window)) }
    window = nil
    owner = nil
    ready = false
    listener = nil
    wantsSettings = false
    pendingThread = nil
    lastComputer = nil
    timeout?.cancel()
    timeout = nil
    prepare?.cancel()
    prepare = nil
  }
}
