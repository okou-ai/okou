import Foundation
import Observation

/// Main-actor input events and frame acknowledgements share one ordered writer.
/// Only adjacent unsent motion may be combined across a slow network write.
@MainActor @Observable
final class ComputerDesktopInput {
  enum DisplayChange: Sendable {
    case unchanged, paused, start
  }

  enum WindowAction {
    case allWindows, showDesktop
  }

  private enum Packet {
    case acknowledgement
    case command(Data)
    case release(Data)
    case input(Data)
    case chord(Data, [DesktopModifier: DesktopModifier.Hold])
    case unlock(DesktopModifier?)
    case move(Data)
    case scroll(Data, Int, Int)

    // Track what actually reached the writer. A control change can discard
    // unsent chords, but must still release keys from an in-flight write.
    func bytes(held: inout [DesktopModifier]) -> Data {
      switch self {
      case .acknowledgement: return Data([0])
      case .command(let data), .release(let data), .input(let data), .move(let data): return data
      case .chord(let action, let modifiers):
        var data = Data()
        let added = DesktopModifier.allCases.filter { modifiers[$0] != nil && !held.contains($0) }
        for key in added {
          data.appendKey(key.rawValue, down: true)
          if modifiers[key] == .locked { held.append(key) }
        }
        data.append(action)
        for key in added.reversed() where modifiers[key] == .once {
          data.appendKey(key.rawValue, down: false)
        }
        return data
      case .unlock(let key):
        var data = Data()
        for pressed in held.reversed() where key == nil || key == pressed {
          data.appendKey(pressed.rawValue, down: false)
        }
        held.removeAll { key == nil || key == $0 }
        return data
      case .scroll(let position, let dx, let dy):
        var result = Data([5]) + position
        result.appendInteger(Int16(dx))
        result.appendInteger(Int16(dy))
        return result
      }
    }
  }

  private(set) var privacy: ComputerPrivacy?
  private var format: DesktopFormat
  private(set) var displays: ComputerDisplays?
  private var pending: (id: Int, selection: Int)?
  private(set) var hasVideo = false
  var awaitingSelection: Bool { pending != nil }
  var selected: ComputerDisplays.Monitor? {
    guard let pending else { return displays?.current }
    return displays?.displays.first { $0.id == pending.id }
  }

  private let write: @Sendable (Data) async throws -> Void
  private let disconnected: () -> Void
  @ObservationIgnored private var queue: [Packet] = []
  @ObservationIgnored private var sending: Task<Void, Never>?
  private var closed = false
  private(set) var dragging = false
  private var modifierState = ComputerModifiers()
  private var presses: [DesktopModifier: ContinuousClock.Instant] = [:]
  @ObservationIgnored private var usedPresses: Set<DesktopModifier> = []
  private var dragKeys: [DesktopModifier] = []
  var modifiers: [DesktopModifier: DesktopModifier.Hold] {
    var values = modifierState.values
    for key in presses.keys where values[key] == nil { values[key] = .once }
    return values
  }
  // A one-shot key consumed on mouse-down is still held until mouse-up.
  var feedbackModifiers: [DesktopModifier: DesktopModifier.Hold] {
    var values = modifiers
    for key in dragKeys where values[key] == nil { values[key] = .once }
    return values
  }

  @ObservationIgnored private var held: [DesktopModifier] = []
  @ObservationIgnored private var remainder = CGSize.zero
  private(set) var controlling: Bool
  @ObservationIgnored private(set) var position = CGPoint(x: 0.5, y: 0.5)
  @ObservationIgnored private var previousTouch: CGPoint?

  init(
    format: DesktopFormat, watching: Bool, privacy: ComputerPrivacy? = nil,
    write: @escaping @Sendable (Data) async throws -> Void, disconnected: @escaping () -> Void
  ) {
    self.privacy = privacy
    self.format = format
    controlling = !watching
    self.write = write
    self.disconnected = disconnected
  }

  func control(_ enabled: Bool) {
    guard !closed, enabled != controlling else { return }
    if enabled && displays != nil && !hasVideo { return }
    controlling = enabled
    if !enabled {
      // Never replay input from an earlier control period, even on a quick resume.
      queue.removeAll {
        switch $0 {
        case .acknowledgement, .release, .unlock, .command: false
        default: true
        }
      }
      endDrag()
      previousTouch = nil
      releaseModifiers()
      remainder = .zero
    }
  }

  private func command(_ kind: UInt8, _ value: Int) {
    var bytes = Data([kind])
    bytes.appendInteger(UInt32(value))
    enqueue(.command(bytes))
  }

  func setPrivacyScreen(_ style: ComputerPrivacy.Style) {
    guard !closed, !awaitingSelection, privacy?.beginChange(to: style) == true else { return }
    enqueue(.command(Data([8, style.rawValue])))
  }

  func receivePrivacy(_ data: Data) throws {
    guard !closed else { throw CancellationError() }
    guard privacy != nil else { throw ComputerConnectionFailure.invalidVideo }
    try privacy?.receive(data)
    if privacy?.event == .locked {
      control(false)
      privacy?.locked()
    }
  }

  func changeQuality(_ quality: DesktopQuality) -> Bool {
    guard !closed, let privacy, privacy.pending == nil, pending == nil,
      let displays, displays.active != 0
    else { return false }
    control(false)
    hasVideo = false
    pending = (displays.active, displays.selection + 1)
    enqueue(.command(Data([9, quality.rawValue])))
    return true
  }

  func select(_ id: Int) -> Bool {
    guard privacy?.pending == nil, let displays, id != selected?.id,
      displays.displays.contains(where: { $0.id == id })
    else { return false }
    control(false)
    hasVideo = false
    pending = (id, (pending?.selection ?? displays.selection) + 1)
    command(4, id)
    return true
  }

  /// The menu follows the latest request. Only its reply can replace the capture.
  func configure(_ next: ComputerDisplays, quality: DesktopQuality = .fullHD) throws
    -> DisplayChange
  {
    let selection = pending?.selection ?? displays?.selection ?? 0
    guard next.selection <= selection else { throw ComputerConnectionFailure.invalidVideo }
    if next.selection < selection { return .unchanged }
    // A quality change can overtake an in-flight read. Validate only its current selection.
    guard next.active == 0 || quality.accepts(width: next.width, height: next.height)
    else { throw ComputerConnectionFailure.invalidVideo }
    if let old = displays, old.epoch == next.epoch {
      guard old.active == next.active, old.width == next.width, old.height == next.height,
        old.selection == next.selection
      else { throw ComputerConnectionFailure.invalidVideo }
      displays = next
      return .unchanged
    }
    control(false)
    hasVideo = false
    pending = nil
    displays = next
    guard next.active != 0 else { return .paused }
    position = CGPoint(x: 0.5, y: 0.5)
    format = DesktopFormat(
      width: next.width, height: next.height, codec: format.codec,
      pixelScroll: format.pixelScroll)
    command(6, next.epoch)
    return .start
  }

  func present(control enabled: Bool) -> Bool {
    guard !closed, !hasVideo, pending == nil, displays?.active != 0 else { return false }
    hasVideo = true
    control(enabled)
    return true
  }

  func close() {
    closed = true
    controlling = false
    dragging = false
    // The host releases held input when the stream ends.
    modifierState = ComputerModifiers()
    presses.removeAll()
    usedPresses.removeAll()
    dragKeys.removeAll()
    held.removeAll()
    queue.removeAll()
    sending?.cancel()
    sending = nil
  }

  func acknowledge() { enqueue(.acknowledgement) }

  func flush() async {
    await sending?.value
  }

  private func enqueue(_ packet: Packet) {
    guard !closed else { return }
    switch (queue.last, packet) {
    case (.move, .move):
      queue[queue.count - 1] = packet
      return
    case (.scroll(_, let x, let y), .scroll(let location, let dx, let dy))
    where Int16(exactly: x + dx) != nil && Int16(exactly: y + dy) != nil:
      queue[queue.count - 1] = .scroll(location, x + dx, y + dy)
      return
    default: break
    }
    guard queue.count < 128 else {
      close()
      disconnected()
      return
    }
    queue.append(packet)
    guard sending == nil else { return }
    sending = Task { [weak self] in await self?.drain() }
  }

  private func drain() async {
    defer { sending = nil }
    do {
      while !queue.isEmpty {
        let data = queue.removeFirst().bytes(held: &held)
        if data.isEmpty { continue }
        try await write(data)
        try Task.checkCancellation()
      }
    } catch {
      if !closed { disconnected() }
    }
  }

  private var pixels: Data {
    var data = Data()
    data.appendInteger(UInt16(min(format.width - 1, Int(position.x * CGFloat(format.width)))))
    data.appendInteger(UInt16(min(format.height - 1, Int(position.y * CGFloat(format.height)))))
    return data
  }

  private func pointer(_ mask: UInt8) -> Data { Data([3, mask]) + pixels }

  func move(to point: CGPoint) {
    guard point.x.isFinite, point.y.isFinite else { return }
    previousTouch = nil
    position = CGPoint(x: min(1, max(0, point.x)), y: min(1, max(0, point.y)))
    if controlling {
      activatePresses()
      enqueue(.move(pointer(dragging ? 1 : 0)))
    }
  }

  func beginDrag(at point: CGPoint) {
    guard controlling, !dragging else { return }
    move(to: point)
    dragging = true
    // A one-shot chord spans the whole drag, including its mouse-up packet.
    dragKeys = DesktopModifier.allCases.filter { modifierState.values[$0] == .once }
    perform(pointer(1))
  }

  func endDrag() {
    guard dragging else { return }
    dragging = false
    enqueue(.release(pointer(0)))
    for key in dragKeys.reversed() where presses[key] == nil && modifiers[key] != .locked {
      enqueue(.unlock(key))
    }
    dragKeys.removeAll()
  }

  func tap(at point: CGPoint, secondary: Bool, repeated: Bool) {
    guard controlling, !dragging else { return }
    let target = repeated && !secondary ? previousTouch ?? point : point
    move(to: target)
    click(secondary: secondary)
    if !secondary && !repeated { previousTouch = target }
  }

  func click(secondary: Bool) {
    guard controlling, !dragging else { return }
    previousTouch = nil
    perform(pointer(secondary ? 4 : 1) + pointer(0))
  }

  func scroll(_ delta: CGSize) {
    guard controlling, !dragging, delta.width.isFinite, delta.height.isFinite else { return }
    previousTouch = nil
    let x = max(-32767, min(32767, delta.width + remainder.width))
    let y = max(-32767, min(32767, delta.height + remainder.height))
    let dx = Int(x)
    let dy = Int(y)
    remainder = CGSize(width: x - CGFloat(dx), height: y - CGFloat(dy))
    guard dx != 0 || dy != 0 else { return }
    activatePresses()
    if format.pixelScroll {
      enqueue(.scroll(pixels, dx, dy))
    } else {
      let vertical: UInt8 = dy < 0 ? 8 : (dy > 0 ? 16 : 0)
      let horizontal: UInt8 = dx < 0 ? 32 : (dx > 0 ? 64 : 0)
      enqueue(.input(pointer(vertical | horizontal) + pointer(0)))
    }
  }

  // Defer key-down until another input uses the press. A short tap alone
  // only arms the accessory and must not send a stray shortcut to the host.
  func press(_ key: DesktopModifier) {
    guard controlling else { return }
    presses[key] = .now
  }

  func lift(_ key: DesktopModifier, inside: Bool) {
    guard let start = presses.removeValue(forKey: key) else { return }
    if usedPresses.remove(key) != nil {
      if modifiers[key] != .locked && !dragKeys.contains(key) { enqueue(.unlock(key)) }
    } else if inside, ContinuousClock.now - start < .milliseconds(500) {
      tap(key)
    }
  }

  private func activatePresses() {
    guard !presses.isEmpty else { return }
    for key in DesktopModifier.allCases where presses[key] != nil {
      if usedPresses.insert(key).inserted { enqueue(.chord(Data(), [key: .locked])) }
    }
  }

  func tap(_ key: DesktopModifier, at now: ContinuousClock.Instant = .now) {
    guard controlling else { return }
    let releasing = modifiers[key] == .locked
    modifierState.tap(key, at: now)
    if releasing { enqueue(.unlock(key)) }
  }

  func lock(_ key: DesktopModifier) {
    guard controlling else { return }
    modifierState.lock(key)
  }

  func releaseModifiers() {
    guard !modifiers.isEmpty || !dragKeys.isEmpty else { return }
    let heldKeys = !usedPresses.isEmpty || modifiers.values.contains(.locked) || !dragKeys.isEmpty
    modifierState = ComputerModifiers()
    presses.removeAll()
    usedPresses.removeAll()
    dragKeys.removeAll()
    if heldKeys { enqueue(.unlock(nil)) }
  }

  private func perform(_ action: Data) {
    var chord = modifiers
    guard !chord.isEmpty else {
      enqueue(.input(action))
      return
    }
    for key in presses.keys {
      usedPresses.insert(key)
      chord[key] = .locked
    }
    for key in dragKeys { chord[key] = .locked }
    enqueue(.chord(action, chord))
    modifierState.consume()
  }

  func windowAction(_ action: WindowAction) {
    guard controlling, hasVideo, !dragging else { return }
    releaseModifiers()
    // Keep each macOS shortcut in a single droppable input packet. The Mac
    // helper maps ISO_Level5_Shift to Fn for the standard F11 binding.
    let (modifier, key): (UInt32, UInt32) =
      switch action {
      case .allWindows: (DesktopModifier.control.rawValue, 0xff52)
      case .showDesktop: (0xfe11, 0xffc8)
      }
    var data = Data()
    data.appendKey(modifier, down: true)
    data.appendStroke(key)
    data.appendKey(modifier, down: false)
    enqueue(.input(data))
  }

  func key(_ name: String) {
    let symbols: [String: UInt32] = [
      "Backspace": 0xff08, "Tab": 0xff09, "Enter": 0xff0d, "Escape": 0xff1b,
      "Home": 0xff50, "End": 0xff57, "PageUp": 0xff55, "PageDown": 0xff56,
      "ArrowLeft": 0xff51, "ArrowUp": 0xff52, "ArrowRight": 0xff53, "ArrowDown": 0xff54
    ]
    guard controlling else { return }
    var data = Data()
    if let symbol = symbols[name] {
      data.appendStroke(symbol)
    } else {
      guard !modifiers.isEmpty, name.utf8.count == 1, let code = name.utf8.first,
        (32...126).contains(code)
      else { return }
      data.appendStroke(UInt32(printableKey(code)))
    }
    perform(data)
  }

  // Match the physical keys in desktop/ScreenHelper/Input.swift. With only
  // Shift the host inserts Unicode. Other modifiers require the base key.
  private static let punctuation = Array(
    zip(#"`1234567890-=[]\;',./"#.utf8, #"~!@#$%^&*()_+{}|:"<>?"#.utf8))

  private func printableKey(_ code: UInt8) -> UInt8 {
    if modifiers[.shift] != nil {
      if (97...122).contains(code) { return code - 32 }
      if modifiers.count == 1 {
        return Self.punctuation.first { $0.0 == code }?.1 ?? code
      }
    }
    guard let pair = Self.punctuation.first(where: { $0.1 == code }) else { return code }
    if modifiers[.shift] == nil { modifierState.values[.shift] = .once }
    return pair.0
  }

  func text(_ text: String) {
    guard controlling, !text.isEmpty else { return }
    // IME commits, dictation and paste are text, even if they contain one letter.
    releaseModifiers()
    var batch = Data()
    for scalar in text.unicodeScalars {
      let code = scalar.value
      switch code {
      case 8, 127: batch.appendStroke(0xff08)
      case 9: batch.appendStroke(0xff09)
      case 10, 13: batch.appendStroke(0xff0d)
      case 27: batch.appendStroke(0xff1b)
      case 0...255: batch.appendStroke(code)
      default: batch.appendStroke(0x0100_0000 | code)
      }
      if batch.count >= 256 * 12 {
        enqueue(.input(batch))
        if closed { return }
        batch = Data()
      }
    }
    if !batch.isEmpty { enqueue(.input(batch)) }
  }
}

extension Data {
  fileprivate mutating func appendInteger(_ value: some FixedWidthInteger) {
    Swift.withUnsafeBytes(of: value.bigEndian) { append(contentsOf: $0) }
  }

  fileprivate mutating func appendKey(_ symbol: UInt32, down: Bool) {
    append(contentsOf: [2, down ? 1 : 0])
    appendInteger(symbol)
  }

  fileprivate mutating func appendStroke(_ symbol: UInt32) {
    appendKey(symbol, down: true)
    appendKey(symbol, down: false)
  }
}
