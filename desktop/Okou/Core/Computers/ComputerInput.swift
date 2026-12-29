import AppKit
import ImageIO
import Observation

/// Input and decode acknowledgements must stay in order on the same OKS2 stream.
@MainActor @Observable
public final class ComputerInput {
  enum Change: Sendable { case unchanged, paused, start }

  private enum Packet {
    case command(Data)
    case key(UInt32, Bool)
    case pointer(UInt8, Data, move: Bool)
    case scroll(Data, Int16, Int16)
    case release
  }

  public private(set) var format: DesktopFormat
  public private(set) var displays: ComputerDisplays?
  public let clipboard: ViewerClipboard?
  public private(set) var privacyScreen: PrivacyScreen?
  public private(set) var pendingPrivacy: PrivacyScreen?
  public private(set) var privacyNotice: String?
  public private(set) var lastPrivacyScreen: PrivacyScreen = .work
  private let privacyKey: String?
  private let defaults: UserDefaults
  private var quality: DesktopQuality
  public private(set) var controlling = false {
    didSet {
      guard oldValue != controlling else { return }
      if controlling {
        clipboard?.pause()
      } else {
        trackCursor(nil)
        clipboard?.close()
      }
    }
  }
  public private(set) var hasVideo = false
  public private(set) var selecting = false
  public internal(set) var escapeProgress: ClosedRange<Date>?
  @ObservationIgnored var keyboard = Keyboard()
  @ObservationIgnored private var wantsControl: Bool
  @ObservationIgnored private var showCursor: ((NSCursor?) -> Void)?
  @ObservationIgnored private var closed = false
  @ObservationIgnored private var pending: [Packet] = []
  @ObservationIgnored private var sending: Task<Void, Never>?
  @ObservationIgnored private var pressed: [UInt32] = []
  @ObservationIgnored private var drag: Data?
  private let write: @Sendable (Data) async throws -> Void
  private let disconnected: @MainActor @Sendable () -> Void

  init(
    format: DesktopFormat, control: Bool, clipboard: ViewerClipboard? = nil,
    quality: DesktopQuality = .fullHD, privacyHost: String? = nil, inherited: PrivacyScreen? = nil,
    defaults: UserDefaults = .standard,
    write: @escaping @Sendable (Data) async throws -> Void,
    disconnected: @escaping @MainActor @Sendable () -> Void
  ) {
    self.format = format
    self.clipboard = clipboard
    self.quality = quality
    self.defaults = defaults
    privacyKey = privacyHost.map { "viewer.privacyScreen.\($0)" }
    wantsControl = control || inherited != nil
    self.write = write
    self.disconnected = disconnected
    if let privacyKey {
      privacyScreen = inherited ?? .off
      if inherited == nil, let value = UInt8(exactly: defaults.integer(forKey: privacyKey)),
        let saved = PrivacyScreen(rawValue: value), saved.enabled
      {
        setPrivacyScreen(saved)
      }
    }
  }

  public func setPrivacyScreen(_ style: PrivacyScreen) {
    guard !closed, let privacyScreen, pendingPrivacy == nil, privacyScreen != style else { return }
    privacyNotice = nil
    pendingPrivacy = style
    enqueue(.command(Data([8, style.rawValue])))
  }

  /// Only the host can confirm coverage. Local overrides never change the next connection.
  func receivePrivacy(_ data: Data) throws {
    guard let privacyKey, data.count == 2,
      let actual = PrivacyScreen(rawValue: data[data.startIndex]),
      let event = PrivacyScreenEvent(rawValue: data[data.startIndex + 1])
    else { throw ComputerFailure.invalidVideo }
    guard !closed else { return }
    switch event {
    case .applied:
      guard pendingPrivacy == actual else { throw ComputerFailure.invalidVideo }
      defaults.set(Int(actual.rawValue), forKey: privacyKey)
      if actual.enabled { lastPrivacyScreen = actual }
      pendingPrivacy = nil
      privacyNotice = nil
    case .unavailable:
      pendingPrivacy = nil
      privacyNotice = "Couldn’t change Privacy screen on the remote Mac."
    case .locked:
      wantsControl = false
      controlling = false
      release()
      privacyNotice = "The remote Mac was locked locally. Privacy screen is off."
    case .lockFailed:
      privacyNotice = "Couldn’t lock the remote Mac. Privacy screen is still on."
    }
    privacyScreen = actual
  }

  /// Keep the host helper (and its windows) alive across a video restart.
  public func changeQuality(_ next: DesktopQuality) {
    guard !closed, privacyScreen != nil, !selecting, displays != nil else { return }
    quality = next
    wantsControl = false
    beginSelection(Data([9, next.rawValue]))
  }

  public func control(_ enabled: Bool) {
    guard !closed, hasVideo else { return }
    wantsControl = enabled
    controlling = enabled
    if !enabled { release() }
  }

  /// Control can stay granted while the canvas has released keyboard and pointer input.
  public func setClipboardFocus(_ focused: Bool) {
    guard controlling else { return }
    clipboard?.setFocused(focused)
  }

  /// Drop queued gestures, but release anything that could already be on the host.
  public func release() {
    resetKeyboard()
    pending.removeAll {
      switch $0 {
      case .command, .release: false
      default: true
      }
    }
    if case .release = pending.last { return }
    enqueue(.release)
  }

  public func select(_ id: Int) {
    guard !closed, !selecting, let displays, displays.active != id,
      displays.displays.contains(where: { $0.id == id })
    else { return }
    beginSelection(Data([4]) + networkBytes(UInt32(id)))
  }

  private func beginSelection(_ command: Data) {
    release()
    controlling = false
    hasVideo = false
    selecting = true
    enqueue(.command(command))
  }

  func configure(_ next: ComputerDisplays) throws -> Change {
    let expected = (displays?.selection ?? 0) + (selecting ? 1 : 0)
    if next.selection < expected { return .unchanged }
    guard next.selection == expected,
      next.active == 0 || quality.accepts(width: next.width, height: next.height)
    else { throw ComputerFailure.invalidVideo }
    if let old = displays {
      if old.epoch == next.epoch {
        guard old.active == next.active, old.selection == next.selection,
          old.width == next.width, old.height == next.height
        else { throw ComputerFailure.invalidVideo }
        displays = next
        return .unchanged
      }
      guard next.epoch > old.epoch else { throw ComputerFailure.invalidVideo }
      release()
    }
    controlling = false
    selecting = false
    hasVideo = false
    displays = next
    guard next.active != 0 else {
      wantsControl = false
      return .paused
    }
    format = DesktopFormat(
      width: next.width, height: next.height, codec: format.codec, pixelScroll: format.pixelScroll,
      localCursor: format.localCursor)
    enqueue(.command(Data([6]) + networkBytes(UInt32(next.epoch))))
    return .start
  }

  func present() {
    guard !closed, !selecting, !hasVideo, displays?.active != 0 else { return }
    hasVideo = true
    controlling = wantsControl
  }

  public func close() {
    resetKeyboard()
    closed = true
    controlling = false
    hasVideo = false
    pending.removeAll()
    sending?.cancel()
  }

  func acknowledge() { enqueue(.command(Data([0]))) }

  /// While the canvas handles pointer events the host can omit the cursor from video.
  public func trackCursor(_ show: ((NSCursor?) -> Void)?) {
    guard format.localCursor else { return }
    let enabled = controlling && show != nil
    guard enabled != (showCursor != nil) else { return }
    if !enabled { showCursor?(nil) }
    showCursor = enabled ? show : nil
    enqueue(.command(Data([1, enabled ? 1 : 0])))
  }

  func receiveCursor(_ shape: Data) {
    guard let showCursor else { return }
    // Both helpers send at most 128 logical pixels per side. Check before decoding.
    guard shape.count > 2,
      let source = CGImageSourceCreateWithData(shape.dropFirst(2) as CFData, nil),
      CGImageSourceGetType(source) as String? == "public.png",
      let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any],
      let width = properties[kCGImagePropertyPixelWidth as String] as? Int,
      let height = properties[kCGImagePropertyPixelHeight as String] as? Int,
      (1...128).contains(width), (1...128).contains(height),
      Int(shape[0]) < width, Int(shape[1]) < height,
      let image = CGImageSourceCreateImageAtIndex(source, 0, nil)
    else {
      showCursor(.arrow)
      return
    }
    let size = NSSize(width: width, height: height)
    let hotSpot = NSPoint(x: Int(shape[0]), y: Int(shape[1]))
    showCursor(NSCursor(image: NSImage(cgImage: image, size: size), hotSpot: hotSpot))
  }

  public func key(_ symbol: UInt32, down: Bool) {
    guard controlling else { return }
    enqueue(.key(symbol, down))
  }

  public func pointer(x: Int, y: Int, buttons: UInt8, move: Bool) {
    guard controlling, let position = position(x: x, y: y) else { return }
    enqueue(.pointer(buttons & 7, position, move: move))
  }

  public func scroll(x: Int, y: Int, dx: Int, dy: Int) {
    guard controlling, dx != 0 || dy != 0, let point = position(x: x, y: y) else { return }
    if format.pixelScroll {
      enqueue(.scroll(point, Int16(clamping: dx), Int16(clamping: dy)))
    } else {
      let vertical: UInt8 = dy < 0 ? 8 : (dy > 0 ? 16 : 0)
      let horizontal: UInt8 = dx < 0 ? 32 : (dx > 0 ? 64 : 0)
      enqueue(.pointer(vertical | horizontal, point, move: false))
      enqueue(.pointer(0, point, move: false))
    }
  }

  private func position(x: Int, y: Int) -> Data? {
    guard (0..<format.width).contains(x), (0..<format.height).contains(y) else { return nil }
    return networkBytes(UInt16(x)) + networkBytes(UInt16(y))
  }

  private func enqueue(_ packet: Packet) {
    guard !closed else { return }
    switch (pending.last, packet) {
    case (.pointer(let a, _, true), .pointer(let b, _, true)) where a == b:
      pending[pending.count - 1] = packet
      return
    case (.scroll(_, let x, let y), .scroll(let point, let dx, let dy)):
      if let sumX = Int16(exactly: Int(x) + Int(dx)), let sumY = Int16(exactly: Int(y) + Int(dy)) {
        pending[pending.count - 1] = .scroll(point, sumX, sumY)
        return
      }
    default: break
    }
    guard pending.count < 128 else {
      close()
      disconnected()
      return
    }
    pending.append(packet)
    if sending == nil { sending = Task { [weak self] in await self?.drain() } }
  }

  private func drain() async {
    defer { sending = nil }
    do {
      while !pending.isEmpty {
        let payload = bytes(pending.removeFirst())
        if !payload.isEmpty { try await write(payload) }
      }
    } catch {
      if !closed {
        close()
        disconnected()
      }
    }
  }

  func flush() async { await sending?.value }

  private func bytes(_ packet: Packet) -> Data {
    func keyPacket(_ symbol: UInt32, _ down: Bool) -> Data {
      Data([2, down ? 1 : 0]) + networkBytes(symbol)
    }
    switch packet {
    case .command(let data): return data
    case .key(let key, let down):
      if down {
        if !pressed.contains(key) { pressed.append(key) }
      } else {
        guard let index = pressed.firstIndex(of: key) else { return Data() }
        pressed.remove(at: index)
      }
      return keyPacket(key, down)
    case .pointer(let buttons, let point, _):
      drag = buttons & 7 == 0 ? nil : point
      return Data([3, buttons]) + point
    case .scroll(let point, let dx, let dy):
      return Data([5]) + point + networkBytes(dx) + networkBytes(dy)
    case .release:
      var result = drag.map { Data([3, 0]) + $0 } ?? Data()
      for key in pressed.reversed() { result.append(keyPacket(key, false)) }
      pressed.removeAll()
      drag = nil
      return result
    }
  }
}

private func networkBytes(_ value: some FixedWidthInteger) -> Data {
  withUnsafeBytes(of: value.bigEndian) { Data($0) }
}
