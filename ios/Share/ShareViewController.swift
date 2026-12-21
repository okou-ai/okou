import CCStateSwiftUI
import ChatData
import CoreText
import SwiftUI
import UIKit

final class ShareViewController: UIViewController {
  private var preparation: Task<Void, Never>?
  private var draft: ShareChatStore?
  private var hosting: UIViewController?
  private var closed = false

  override func viewDidLoad() {
    super.viewDidLoad()
    guard preparation == nil, !closed else { return }
    for name in ["Geist", "GeistMono"] {
      let url = Bundle.main.bundleURL.appendingPathComponent(name + ".ttf")
      CTFontManagerRegisterFontsForURL(url as CFURL, .process, nil)
    }
    show(SharePreparationView(cancel: { [weak self] in self?.cancel() }))
    let items = extensionContext?.inputItems as? [NSExtensionItem] ?? []
    let providers = items.flatMap { $0.attachments ?? [] }
    preparation = Task { [weak self] in
      guard let self else { return }
      do {
        let selection = try await ShareAttachmentSelection.load(providers)
        let configuration = try AppConfiguration()
        let authentication = try ExtensionAuthentication.live()
        let scope = try await authentication.authenticate()
        try Task.checkCancellation()
        guard !closed else { return }
        let client = APIClient(
          baseURL: configuration.apiURL, clientVersion: configuration.appVersion,
          member: WorkspaceMemberID(userID: scope.userID, workspaceID: scope.workspaceID),
          distribution: { await InstallationDistribution.shared.current() },
          bearerToken: { try await authentication.token(for: scope) })
        let draft = ShareChatStore(
          client: client, selection: selection,
          allowsSharing: { [weak self] in
            guard let self, !closed else { return false }
            return await AIDataSharingDisclosure.ask(from: self)
          })
        self.draft = draft
        show(
          StoreProvider(draft.graph) {
            ShareChatView(
              draft: draft, cancel: { [weak self] in self?.cancel() },
              finish: { [weak self] in self?.finish() })
          })
      } catch {
        guard !closed, !Task.isCancelled else { return }
        show(
          SharePreparationView(
            error: error.localizedDescription, cancel: { [weak self] in self?.cancel() }))
      }
    }
  }

  private func show<Content: View>(_ content: Content) {
    hosting?.willMove(toParent: nil)
    hosting?.view.removeFromSuperview()
    hosting?.removeFromParent()
    let controller = UIHostingController(rootView: content)
    addChild(controller)
    controller.view.translatesAutoresizingMaskIntoConstraints = false
    view.addSubview(controller.view)
    NSLayoutConstraint.activate([
      controller.view.topAnchor.constraint(equalTo: view.topAnchor),
      controller.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
      controller.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
      controller.view.bottomAnchor.constraint(equalTo: view.bottomAnchor)
    ])
    controller.didMove(toParent: self)
    hosting = controller
  }

  private func cancel() {
    guard !closed, draft?.snapshot.canCancel != false else { return }
    close()
    extensionContext?.cancelRequest(withError: CocoaError(.userCancelled))
  }

  private func finish() {
    guard !closed else { return }
    close()
    extensionContext?.completeRequest(returningItems: nil)
  }

  private func close() {
    closed = true
    preparation?.cancel()
    draft?.close()
  }

  override func viewDidDisappear(_ animated: Bool) {
    super.viewDidDisappear(animated)
    if isBeingDismissed || navigationController?.isBeingDismissed == true { close() }
  }

  isolated deinit {
    preparation?.cancel()
    draft?.close()
  }
}
