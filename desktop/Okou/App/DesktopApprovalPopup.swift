import AppKit
import Foundation
import OkouCore

/// Coordinates the native non-activating floating approval panel and pending
/// queue for one verified workspace, independent of the main chat window.
@MainActor
final class DesktopApprovalPopup {
  private let api: APIClient
  private let tokenProvider: @Sendable (Bool) async throws -> String
  private let reverify: @MainActor (DesktopSessionIdentity) async throws -> Void
  private let platformUrl: URL

  var onChange: (() -> Void)?
  var onOpenThread: ((String) -> Void)?

  private(set) var pending: [PendingApproval] = []
  private var viewsById: [String: DesktopApprovalView] = [:]
  private var catalogsBySlug: [String: DesktopApprovalPermissionCatalog] = [:]
  private var activeIndex = 0
  private var owner: DesktopSessionIdentity?
  private weak var session: DesktopSessionCoordinator?
  private var dismissed = false
  private var loadTasks: [String: Task<Void, Never>] = [:]
  private var catalogTasks: [String: Task<Void, Never>] = [:]
  private var decisionTask: Task<Void, Never>?
  private var autoDismissTask: Task<Void, Never>?
  private var expiryTask: Task<Void, Never>?

  private let viewModel = ApprovalPanelViewModel()
  private lazy var panel = ApprovalFloatingPanel(viewModel: viewModel)

  init(
    api: APIClient,
    platformUrl: URL,
    tokenProvider: @escaping @Sendable (Bool) async throws -> String,
    reverify: @escaping @MainActor (DesktopSessionIdentity) async throws -> Void
  ) {
    self.api = api
    self.platformUrl = platformUrl
    self.tokenProvider = tokenProvider
    self.reverify = reverify

    viewModel.onSelectPrevious = { [weak self] in
      self?.selectRelative(-1)
    }
    viewModel.onSelectNext = { [weak self] in
      self?.selectRelative(1)
    }
    viewModel.onDismiss = { [weak self] in
      self?.dismissCurrent()
    }
    viewModel.onOpenChat = { [weak self] threadId in
      self?.onOpenThread?(threadId)
    }
    viewModel.onOpenReview = { [weak self] actionId in
      self?.openReviewInBrowser(actionId: actionId)
    }
    viewModel.onApprove = { [weak self] actionId, duration in
      self?.submitDecision(actionId: actionId, choice: "approve", duration: duration)
    }
    viewModel.onDeny = { [weak self] actionId in
      self?.submitDecision(actionId: actionId, choice: "deny", duration: nil)
    }
    viewModel.onOpenHandoff = { [weak self] actionId in
      self?.submitDecision(actionId: actionId, choice: "open", duration: nil)
    }
    viewModel.onContinue = { [weak self] actionId in
      self?.submitDecision(actionId: actionId, choice: "continue", duration: nil)
    }
    viewModel.onLayoutChanged = { [weak self] in
      Task { @MainActor [weak self] in
        guard let self, self.panel.isVisible else { return }
        self.panel.resizeToFit(resetPosition: false)
      }
    }
  }

  func enqueue(
    _ item: PendingApproval, identity: DesktopSessionIdentity, session: DesktopSessionCoordinator
  ) {
    guard session.validateApprovalSession(identity), item.expiresAt > Date() else { return }
    pruneExpired()
    guard !pending.contains(where: { $0.actionId == item.actionId }) else { return }
    owner = identity
    self.session = session
    pending.append(item)
    dismissed = false
    syncQueueMeta()
    scheduleExpirySweep()
    fetchView(for: item, identity: identity, showWhenLoaded: pending.count == 1 || !panel.isVisible)
    onChange?()
  }

  func resolve(actionId: String) {
    let normalized = actionId.lowercased()
    let beforeCount = pending.count
    let wasActive = currentPending?.actionId == normalized
    loadTasks[normalized]?.cancel()
    loadTasks[normalized] = nil
    pending.removeAll { $0.actionId == normalized }
    viewsById[normalized] = nil
    pruneExpired()
    if pending.isEmpty {
      activeIndex = 0
      closePanelOnly()
    } else {
      activeIndex = min(activeIndex, pending.count - 1)
      if wasActive {
        presentActiveIfAllowed()
      } else {
        syncQueueMeta()
      }
    }
    scheduleExpirySweep()
    if wasActive || pending.count != beforeCount {
      onChange?()
    }
  }

  func reopenPending(identity: DesktopSessionIdentity, session: DesktopSessionCoordinator) {
    guard session.validateApprovalSession(identity) else { return }
    pruneExpired()
    guard !pending.isEmpty else {
      onChange?()
      return
    }
    owner = identity
    self.session = session
    dismissed = false
    activeIndex = min(activeIndex, pending.count - 1)
    if let current = currentPending {
      if viewsById[current.actionId] != nil {
        presentActiveIfAllowed()
      } else {
        fetchView(for: current, identity: identity, showWhenLoaded: true)
      }
    }
    onChange?()
  }

  private var currentPending: PendingApproval? {
    guard pending.indices.contains(activeIndex) else { return nil }
    return pending[activeIndex]
  }

  private func selectRelative(_ delta: Int) {
    let next = activeIndex + delta
    guard pending.indices.contains(next) else { return }
    activeIndex = next
    viewModel.errorMessage = nil
    viewModel.selectedDuration = nil
    if let item = currentPending {
      if viewsById[item.actionId] != nil {
        presentActiveIfAllowed()
      } else if let identity = owner {
        fetchView(for: item, identity: identity, showWhenLoaded: true)
      }
    }
  }

  private func dismissCurrent() {
    dismissed = true
    closePanelOnly()
    onChange?()
  }

  private func openReviewInBrowser(actionId: String) {
    let url = platformUrl
      .appendingPathComponent("actions")
      .appendingPathComponent(actionId)
    NSWorkspace.shared.open(url)
  }

  private func fetchView(
    for item: PendingApproval, identity: DesktopSessionIdentity, showWhenLoaded: Bool
  ) {
    loadTasks[item.actionId]?.cancel()
    let client = DesktopApprovalClient(api: api, tokenProvider: tokenProvider)
    loadTasks[item.actionId] = Task { [weak self] in
      defer { self?.loadTasks[item.actionId] = nil }
      do {
        let result = try await client.load(actionId: item.actionId)
        try Task.checkCancellation()
        guard let self, self.owner == identity,
          self.session?.validateApprovalSession(identity) == true
        else { return }
        switch result {
        case .loaded(let view):
          if view.status != "pending" {
            self.resolve(actionId: item.actionId)
            return
          }
          self.viewsById[item.actionId] = view
          self.fetchPermissionCatalogs(for: view, identity: identity)
          if showWhenLoaded, let index = self.pending.firstIndex(where: { $0.actionId == item.actionId }) {
            if !self.panel.isVisible {
              self.activeIndex = index
            }
            self.presentActiveIfAllowed()
          } else if self.currentPending?.actionId == item.actionId {
            self.presentActiveIfAllowed()
          }
        case .expired:
          self.resolve(actionId: item.actionId)
        case .failed:
          break
        }
      } catch is CancellationError {
      } catch {
        // Keep the pending item in the menu bar so the user can retry if offline.
      }
    }
  }

  private func fetchPermissionCatalogs(
    for view: DesktopApprovalView, identity: DesktopSessionIdentity
  ) {
    let slugs = view.permissionSlugs.filter {
      catalogsBySlug[$0] == nil && catalogTasks[$0] == nil
    }
    guard !slugs.isEmpty else { return }
    let client = DesktopApprovalClient(api: api, tokenProvider: tokenProvider)
    for slug in slugs {
      catalogTasks[slug] = Task { [weak self] in
        defer { self?.catalogTasks[slug] = nil }
        guard let catalog = try? await client.permissionCatalog(slug: slug) else { return }
        guard !Task.isCancelled, let self, self.owner == identity else { return }
        self.catalogsBySlug[slug] = catalog
        self.viewModel.catalogs = self.catalogsBySlug
      }
    }
  }

  private func submitDecision(actionId: String, choice: String, duration: String?) {
    guard !viewModel.submitting,
      let identity = owner,
      let session, session.validateApprovalSession(identity),
      let currentView = viewsById[actionId.lowercased()]
    else { return }

    let reviewedPolicy: String? =
      (choice == "approve" && currentView.actionType == "remote.access")
      ? currentView.approveOption?.durations.joined(separator: ",")
      : nil
    let client = DesktopApprovalClient(api: api, tokenProvider: tokenProvider)

    viewModel.submitting = true
    viewModel.errorMessage = nil
    decisionTask?.cancel()
    decisionTask = Task { [weak self] in
      guard let self else { return }
      defer { self.viewModel.submitting = false }
      do {
        var result = try await client.submitChoice(
          actionId: actionId, choice: choice, duration: duration, reviewedPolicy: reviewedPolicy)
        try Task.checkCancellation()
        if case .reverificationRequired = result {
          NSApplication.shared.activate(ignoringOtherApps: true)
          try await self.reverify(identity)
          try Task.checkCancellation()
          result = try await client.submitChoice(
            actionId: actionId, choice: choice, duration: duration, reviewedPolicy: reviewedPolicy,
            forceRefreshToken: true)
          try Task.checkCancellation()
        }
        guard self.owner == identity, session.validateApprovalSession(identity) else { return }
        switch result {
        case .decided(let updated):
          self.viewsById[actionId.lowercased()] = updated
          if self.currentPending?.actionId == actionId.lowercased() {
            self.viewModel.view = updated
          }
          self.scheduleAutoDismiss(actionId: actionId.lowercased())
        case .handoff(let url):
          NSWorkspace.shared.open(url)
        case .changed:
          self.viewModel.errorMessage = "Options changed. Review before approving."
          if let item = self.pending.first(where: { $0.actionId == actionId.lowercased() }) {
            self.fetchView(for: item, identity: identity, showWhenLoaded: true)
          }
        case .expired:
          self.resolve(actionId: actionId)
        case .reverificationRequired:
          self.viewModel.errorMessage = "Verification required before approving."
        case .failed(let message):
          self.viewModel.errorMessage = message
        }
      } catch is CancellationError {
      } catch {
        self.viewModel.errorMessage = error.localizedDescription
      }
    }
  }

  private func scheduleAutoDismiss(actionId: String) {
    autoDismissTask?.cancel()
    autoDismissTask = Task { [weak self] in
      do { try await Task.sleep(for: .milliseconds(850)) } catch { return }
      guard let self, !Task.isCancelled else { return }
      self.resolve(actionId: actionId)
    }
  }

  private func presentActiveIfAllowed() {
    guard !dismissed, let item = currentPending, let view = viewsById[item.actionId] else {
      return
    }
    syncQueueMeta()
    viewModel.errorMessage = nil
    viewModel.catalogs = catalogsBySlug
    viewModel.view = view
    panel.showNonActivating()
  }

  private func syncQueueMeta() {
    viewModel.queueCount = pending.count
    viewModel.queueIndex = activeIndex
  }

  private func pruneExpired() {
    let now = Date()
    let expiredIds = pending.filter { $0.expiresAt <= now }.map(\.actionId)
    guard !expiredIds.isEmpty else { return }
    let expiredSet = Set(expiredIds)
    let activeExpired = currentPending.map { expiredSet.contains($0.actionId) } ?? false
    pending.removeAll { expiredSet.contains($0.actionId) }
    for id in expiredIds {
      loadTasks[id]?.cancel()
      loadTasks[id] = nil
      viewsById[id] = nil
    }
    if pending.isEmpty {
      activeIndex = 0
      closePanelOnly()
    } else {
      activeIndex = min(activeIndex, pending.count - 1)
      if activeExpired {
        presentActiveIfAllowed()
      } else {
        syncQueueMeta()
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

  private func closePanelOnly() {
    autoDismissTask?.cancel()
    autoDismissTask = nil
    decisionTask?.cancel()
    decisionTask = nil
    viewModel.submitting = false
    viewModel.errorMessage = nil
    viewModel.selectedDuration = nil
    viewModel.view = nil
    panel.dismissPanel()
  }

  func stop() {
    expiryTask?.cancel()
    expiryTask = nil
    for task in loadTasks.values { task.cancel() }
    loadTasks.removeAll()
    for task in catalogTasks.values { task.cancel() }
    catalogTasks.removeAll()
    closePanelOnly()
    let hadPending = !pending.isEmpty
    pending.removeAll()
    viewsById.removeAll()
    catalogsBySlug.removeAll()
    viewModel.catalogs = [:]
    activeIndex = 0
    owner = nil
    session = nil
    dismissed = false
    if hadPending {
      onChange?()
    }
  }
}
