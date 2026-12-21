import UIKit
import UniformTypeIdentifiers

final class ShareViewController: UIViewController {
  private let status = UILabel()
  private let action = UIButton(type: .system)
  private var saved = false

  override func viewDidLoad() {
    super.viewDidLoad()
    view.backgroundColor = .systemBackground
    status.numberOfLines = 0
    status.textAlignment = .center
    status.font = .preferredFont(forTextStyle: .body)
    status.adjustsFontForContentSizeCategory = true
    status.text = String(localized: "Saving to Okou…")
    action.setTitle(String(localized: "Cancel"), for: .normal)
    action.addTarget(self, action: #selector(close), for: .touchUpInside)
    let stack = UIStackView(arrangedSubviews: [status, action])
    stack.axis = .vertical
    stack.spacing = 16
    stack.translatesAutoresizingMaskIntoConstraints = false
    view.addSubview(stack)
    NSLayoutConstraint.activate([
      stack.centerYAnchor.constraint(equalTo: view.safeAreaLayoutGuide.centerYAnchor),
      stack.leadingAnchor.constraint(equalTo: view.layoutMarginsGuide.leadingAnchor),
      stack.trailingAnchor.constraint(equalTo: view.layoutMarginsGuide.trailingAnchor)
    ])
    let items = extensionContext?.inputItems as? [NSExtensionItem] ?? []
    let providers = items.flatMap { $0.attachments ?? [] }
    do {
      guard let inbox = ShareInbox.device, (1...10).contains(providers.count) else {
        throw CocoaError(.fileReadUnknown)
      }
      save(providers[...], inbox: inbox, folder: try inbox.stage())
    } catch { fail() }
  }

  private var closed = false

  @objc private func close() {
    closed = true
    if saved {
      extensionContext?.completeRequest(returningItems: nil)
    } else {
      extensionContext?.cancelRequest(withError: CocoaError(.userCancelled))
    }
  }

  private func save(_ remaining: ArraySlice<NSItemProvider>, inbox: ShareInbox, folder: URL) {
    guard !closed else {
      try? FileManager.default.removeItem(at: folder)
      return
    }
    guard let provider = remaining.first else {
      do {
        try inbox.publish(folder)
        saved = true
        status.text = String(
          localized: "Saved on this device. Open a chat in Okou within 24 hours and tap Add.")
        action.setTitle(String(localized: "Done"), for: .normal)
      } catch { fail(folder) }
      return
    }
    guard
      let type = provider.registeredTypeIdentifiers.first(where: {
        guard let type = UTType($0) else { return false }
        return type.conforms(to: .data) && !type.conforms(to: .url)
      })
    else {
      fail(folder)
      return
    }
    let index = remaining.startIndex
    let advance: @MainActor @Sendable (Bool) -> Void = { success in
      if success {
        self.save(remaining.dropFirst(), inbox: inbox, folder: folder)
      } else {
        self.fail(folder)
      }
    }
    // Provider URLs expire as soon as this callback returns.
    provider.loadFileRepresentation(forTypeIdentifier: type) { url, _ in
      do {
        guard let url else { throw CocoaError(.fileReadUnknown) }
        try ShareInbox.copy(url, to: folder, index: index)
        DispatchQueue.main.async { advance(true) }
      } catch {
        DispatchQueue.main.async { advance(false) }
      }
    }
  }

  private func fail(_ folder: URL? = nil) {
    if let folder { try? FileManager.default.removeItem(at: folder) }
    status.text = String(
      localized: "Could not save to Okou. Choose up to 10 files of 512 MB or less each.")
    action.setTitle(String(localized: "Close"), for: .normal)
  }
}
