import AppKit

/// The OKS2 wire values are shared by the viewer and the standalone capture helper.
public enum PrivacyScreen: UInt8, CaseIterable, Sendable {
  case off = 0, work, cloud, peek, black

  public var enabled: Bool { self != .off }

  public var name: String {
    switch self {
    case .off: "Off"
    case .work: "On the clock"
    case .cloud: "In the cloud"
    case .peek: "No peeking"
    case .black: "Black screen"
    }
  }

  @MainActor public var background: NSColor {
    switch self {
    case .work: NSColor(srgbRed: 249 / 255, green: 232 / 255, blue: 64 / 255, alpha: 1)
    case .cloud: NSColor(srgbRed: 180 / 255, green: 222 / 255, blue: 245 / 255, alpha: 1)
    case .peek: NSColor(srgbRed: 1, green: 198 / 255, blue: 226 / 255, alpha: 1)
    case .black, .off: .black
    }
  }

  @MainActor public func illustration(in bundle: Bundle) -> NSImage? {
    let asset: String
    switch self {
    case .work: asset = "privacy-work"
    case .cloud: asset = "privacy-cloud"
    case .peek: asset = "privacy-peek"
    case .black, .off: return nil
    }
    guard let url = bundle.url(forResource: asset, withExtension: "webp") else { return nil }
    return NSImage(contentsOf: url)
  }
}

public enum PrivacyScreenEvent: UInt8, Sendable {
  case applied = 0, unavailable, locked, lockFailed
}
