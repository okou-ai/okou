import AppKit

#if SWIFT_PACKAGE
  import OkouCore
#endif

@MainActor
final class PrivacyPoster: NSView {
  private let style: PrivacyScreen
  private let illustration: NSImage?
  private let wordmark: NSImage?
  private let resources: Bundle?

  init(style: PrivacyScreen, resources: Bundle?) {
    self.style = style
    self.resources = resources
    illustration = resources.flatMap { style.illustration(in: $0) }
    wordmark = resources?.url(forResource: "wordmark", withExtension: "png")
      .flatMap { NSImage(contentsOf: $0) }
    super.init(frame: .zero)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError() }

  override var isOpaque: Bool { true }
  override var isFlipped: Bool { true }

  override func draw(_ dirtyRect: NSRect) {
    style.background.setFill()
    bounds.fill()
    guard style.enabled, style != .black else { return }
    let portrait = bounds.height > bounds.width
    let unit = min(bounds.width, bounds.height * (portrait ? 0.75 : 16 / 9)) / 100
    let width = unit * 100
    let height = unit * (portrait ? 132 : 56.25)
    let origin = CGPoint(x: bounds.midX - width / 2, y: bounds.midY - height / 2)

    func place(_ image: NSImage?, x: CGFloat, y: CGFloat, w: CGFloat, h: CGFloat) {
      guard let image, image.size.width > 0, image.size.height > 0 else { return }
      let scale = min(w / image.size.width, h / image.size.height) * unit
      let size = CGSize(width: image.size.width * scale, height: image.size.height * scale)
      let rect = NSRect(
        x: origin.x + (x + w / 2) * unit - size.width / 2,
        y: origin.y + (y + h / 2) * unit - size.height / 2,
        width: size.width, height: size.height)
      image.draw(
        in: rect, from: .zero, operation: .sourceOver, fraction: 1, respectFlipped: true, hints: nil)
    }

    func text(_ source: String, y: CGFloat, size: CGFloat, weight: NSFont.Weight) {
      let string = resources?.localizedString(forKey: source, value: source, table: nil) ?? source
      let font = NSFont.systemFont(ofSize: size * unit, weight: weight)
      let ink = NSColor(srgbRed: 0.145, green: 0.129, blue: 0.129, alpha: 1)
      (string as NSString).draw(
        in: CGRect(
          x: origin.x + 7.4 * unit, y: origin.y + y * unit,
          width: (portrait ? 86 : 41.5) * unit, height: 3 * size * unit),
        withAttributes: [.font: font, .foregroundColor: ink])
    }

    let headline: String
    switch style {
    case .work: headline = "Out of office.\nStill at work."
    case .cloud: headline = "In the cloud.\nSeat’s taken."
    case .peek: headline = "Shh…\nNo peeking."
    case .black, .off: return
    }
    place(wordmark, x: 7.4, y: 5.5, w: 12.5, h: 3.2)
    if portrait {
      place(illustration, x: 10, y: 57, w: 80, h: 58)
    } else {
      place(illustration, x: 49, y: 5, w: 46, h: 46)
    }
    text(headline, y: portrait ? 15 : 17, size: portrait ? 10 : 6, weight: .bold)
    text(
      "Remote session in progress.\nPlease don’t use the keyboard or mouse.",
      y: portrait ? 43 : 34, size: portrait ? 3.7 : 2.02, weight: .medium)
    text(
      "Press ⌃ ⌥ P to lock and exit privacy mode", y: portrait ? 121 : 49,
      size: portrait ? 3.4 : 1.85, weight: .medium)
  }
}
