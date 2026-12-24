import AppKit
import OkouCore
import QuartzCore

@MainActor
final class ChromeSetupPanel: NSPanel {
  private enum Page: Equatable {
    case address, developer, load, folder, help
    case connected(ChromeProfile)
  }

  private let pasteboard: NSPasteboard
  private let revealFolder: () throws -> Void
  private var profiles: [ChromeProfile]
  private var previousIDs: Set<String>
  private var page: Page = .address
  private let illustration = NSImageView()
  private let drag = NSImageView(frame: NSRect(x: 230, y: 45, width: 52, height: 52))
  private let progress = NSProgressIndicator()
  private let step = NSTextField(labelWithString: "")
  private let heading = NSTextField(labelWithString: "")
  private let detail = NSTextField(wrappingLabelWithString: "")
  private let actions = NSStackView()

  init(
    profiles: [ChromeProfile], pasteboard: NSPasteboard = .general,
    revealFolder: @escaping () throws -> Void
  ) {
    self.profiles = profiles
    self.previousIDs = Set(profiles.map(\.id))
    self.pasteboard = pasteboard
    self.revealFolder = revealFolder
    super.init(
      contentRect: NSRect(x: 0, y: 0, width: 404, height: 376),
      styleMask: [.titled, .closable, .nonactivatingPanel], backing: .buffered, defer: false)
    isReleasedWhenClosed = false
    isFloatingPanel = true
    level = .floating
    hidesOnDeactivate = false
    isMovableByWindowBackground = true
    collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
    layoutGuide()
    show(.address)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { return nil }

  func present() {
    if !isVisible, let screen = NSApp.mainWindow?.screen ?? NSScreen.main {
      let bounds = screen.visibleFrame
      setFrameOrigin(NSPoint(x: bounds.maxX - frame.width - 24, y: bounds.midY - frame.height / 2))
    }
    makeKeyAndOrderFront(nil)
  }

  override func cancelOperation(_ sender: Any?) { close() }

  func update(profiles: [ChromeProfile]) {
    self.profiles = profiles
    guard isVisible else { return }
    switch page {
    case .address, .developer, .load:
      // Opening Chrome can reconnect existing profiles before the folder is loaded.
      previousIDs.formUnion(profiles.map(\.id))
    case .folder, .help, .connected:
      if let profile = profiles.first(where: { $0.compatible && !previousIDs.contains($0.id) }) {
        if page != .connected(profile) { show(.connected(profile)) }
      } else if case .connected = page {
        show(.folder)
      }
    }
  }

  private func layoutGuide() {
    guard let contentView else { return }
    progress.isIndeterminate = false
    progress.maxValue = 4
    progress.controlSize = .small
    step.font = .systemFont(ofSize: 12)
    step.textColor = .secondaryLabelColor
    let header = NSStackView(views: [progress, step])
    header.orientation = .horizontal
    header.spacing = 12
    header.alignment = .centerY
    step.setContentHuggingPriority(.required, for: .horizontal)
    heading.font = .systemFont(ofSize: 20, weight: .semibold)
    heading.lineBreakMode = .byTruncatingTail
    detail.font = .systemFont(ofSize: 14)
    detail.textColor = .secondaryLabelColor
    detail.preferredMaxLayoutWidth = 360
    illustration.imageScaling = .scaleProportionallyUpOrDown
    illustration.setAccessibilityElement(false)
    drag.image = artwork("drag")
    illustration.addSubview(drag)
    actions.orientation = .horizontal
    actions.alignment = .centerY
    actions.spacing = 10
    for view in [header, illustration, heading, detail, actions] {
      contentView.addSubview(view)
      view.translatesAutoresizingMaskIntoConstraints = false
      view.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 22).isActive =
        true
      view.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -22).isActive =
        true
    }
    NSLayoutConstraint.activate([
      header.topAnchor.constraint(equalTo: contentView.topAnchor, constant: 14),
      illustration.topAnchor.constraint(equalTo: header.bottomAnchor, constant: 14),
      illustration.heightAnchor.constraint(equalToConstant: 176),
      heading.topAnchor.constraint(equalTo: illustration.bottomAnchor, constant: 17),
      detail.topAnchor.constraint(equalTo: heading.bottomAnchor, constant: 6),
      actions.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -18),
      actions.heightAnchor.constraint(equalToConstant: 32),
    ])
  }

  private func artwork(_ name: String) -> NSImage? {
    #if SWIFT_PACKAGE
      let bundle = Bundle.module
    #else
      let bundle = Bundle.main
    #endif
    return bundle.url(forResource: "chrome-\(name)@2x", withExtension: "png")
      .flatMap { NSImage(contentsOf: $0) }
  }

  private func show(_ page: Page) {
    self.page = page
    for view in actions.arrangedSubviews { view.removeFromSuperview() }
    drag.layer?.removeAllAnimations()
    drag.isHidden = true
    title = previousIDs.isEmpty ? "Chrome setup" : "Add a Chrome profile"

    switch page {
    case .address:
      display(
        1, "address", "Open the Extensions page",
        "In the Chrome profile you want to connect, paste chrome://extensions and press Return."
      )
      button("Copy address", #selector(copyAddress))
      primary("Next", #selector(next))
    case .developer:
      display(
        2, "developer", "Turn on Developer mode",
        "Use the switch at the top right. Leave it on after setup.")
      button("Back", #selector(back))
      primary("Next", #selector(next))
    case .load:
      display(
        3, "load", "Click Load unpacked",
        "When Chrome opens the folder picker, click Show in Finder below.")
      button("Back", #selector(back))
      primary("Show in Finder", #selector(reveal))
    case .folder:
      display(
        4, "folder", "Select the folder",
        "Drag ChromeExtension from Finder into the folder picker, then click Open.")
      animateDrag()
      button("Back", #selector(back))
      button("Having trouble?", #selector(help))
      primary("Show in Finder", #selector(reveal))
      step.stringValue = "4 of 4 · Waiting for Chrome…"
    case .help:
      display(
        4, "developer", "Still waiting for Chrome",
        "In chrome://extensions, enable Okou and click Reload. If it’s missing, load the folder again."
      )
      button("Load the folder again", #selector(back))
      primary("Check again", #selector(checkAgain))
    case .connected(let profile):
      title = "Chrome setup"
      step.stringValue = "Connected"
      heading.stringValue = "\(profile.name) connected"
      detail.stringValue = "Open the Okou side panel in Chrome to view or stop tasks."
      let icon = NSImage(systemSymbolName: "checkmark.circle.fill", accessibilityDescription: nil)
      illustration.image = icon?.withSymbolConfiguration(.init(paletteColors: [.systemGreen]))
      button("Add another profile", #selector(addProfile))
      primary("Done", #selector(performClose(_:)))
    }
  }

  private func display(_ number: Int, _ image: String, _ text: String, _ instructions: String) {
    progress.doubleValue = Double(number)
    step.stringValue = "\(number) of 4"
    illustration.image = artwork(image)
    heading.stringValue = text
    detail.stringValue = instructions
  }

  private func animateDrag() {
    drag.isHidden = false
    guard !NSWorkspace.shared.accessibilityDisplayShouldReduceMotion else { return }
    drag.wantsLayer = true
    let motion = CAKeyframeAnimation(keyPath: "transform.translation.x")
    motion.values = [-135, -135, 0, 0]
    motion.keyTimes = [0, 0.15, 0.7, 1]
    motion.duration = 3
    motion.repeatCount = .infinity
    drag.layer?.add(motion, forKey: "drag")
  }

  private func button(_ text: String, _ action: Selector) {
    let control = NSButton(title: text, target: self, action: action)
    control.controlSize = .regular
    actions.addArrangedSubview(control)
  }

  private func primary(_ text: String, _ action: Selector) {
    actions.addArrangedSubview(NSView())
    button(text, action)
    (actions.arrangedSubviews.last as? NSButton)?.keyEquivalent = "\r"
  }

  @objc private func copyAddress(_ sender: NSButton) {
    pasteboard.clearContents()
    if pasteboard.setString("chrome://extensions", forType: .string) {
      sender.title = "Copied"
    } else {
      sender.title = "Copy failed"
    }
  }

  @objc private func next() { show(page == .address ? .developer : .load) }

  @objc private func back() {
    switch page {
    case .developer: show(.address)
    case .load: show(.developer)
    case .folder, .help: show(.load)
    default: break
    }
  }

  @objc private func reveal() {
    do {
      try revealFolder()
      show(.folder)
    } catch {
      detail.stringValue = error.localizedDescription
    }
  }

  @objc private func help() { show(.help) }
  @objc private func checkAgain() { show(.folder) }

  @objc private func addProfile() {
    previousIDs = Set(profiles.map(\.id))
    show(.address)
  }
}
