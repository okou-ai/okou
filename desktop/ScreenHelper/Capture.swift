import AppKit
import ApplicationServices
import CoreServices
import Darwin
import Foundation
import ScreenCaptureKit
import VideoToolbox

// The signed helper only talks to its parent over stdio. It never asks
// for privacy permissions or opens a listener.
@main
enum ScreenHelper {
  @MainActor static func main() async throws {
    let operation = CommandLine.arguments.dropFirst().first
    if operation == "--register-host" || operation == "--check-host" {
      let app = URL(fileURLWithPath: CommandLine.arguments[0])
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .resolvingSymlinksInPath()
      guard let identifier = Bundle(url: app)?.bundleIdentifier else {
        FileHandle.standardError.write(Data("Cannot read the host bundle identifier\n".utf8))
        exit(1)
      }
      let status: OSStatus? =
        operation == "--register-host" ? LSRegisterURL(app as CFURL, true) : nil
      // Registration can return success for a temporary location that
      // Launch Services will not resolve when Privacy & Security needs it.
      let registered = NSWorkspace.shared.urlForApplication(withBundleIdentifier: identifier)
      guard registered?.resolvingSymlinksInPath().path == app.path else {
        let reason = registered == nil ? "found no app" : "resolved a different app"
        let detail = status.map { " (LSRegisterURL status \($0))" } ?? ""
        let message = "Launch Services \(reason) for the host bundle ID\(detail)\n"
        FileHandle.standardError.write(Data(message.utf8))
        exit(1)
      }
      return
    }
    if operation == "--watch-permissions" {
      let events = PermissionEvents {
        FileHandle.standardOutput.write(Data([1]))
      }
      guard let events else { exit(1) }
      // Close the startup race after registration. EOF means the parent exited.
      FileHandle.standardOutput.write(Data([1]))
      await Task.detached { _ = readLine() }.value
      events.stop()
      return
    }
    if operation == "--diagnose" {
      let session = CGSessionCopyCurrentDictionary() as? [String: Any]
      let console =
        (session?["kCGSSessionUserIDKey"] as? NSNumber)?.uint32Value == getuid()
        && session?["kCGSessionLoginDoneKey"] as? Bool == true
        && session?["kCGSSessionOnConsoleKey"] as? Bool == true
      let state = [
        "console": console,
        "locked": session?["CGSSessionScreenIsLocked"] as? Bool ?? false,
        "accessibility": AXIsProcessTrusted(),
        "recording": CGPreflightScreenCaptureAccess(),
      ]
      FileHandle.standardOutput.write(try JSONEncoder().encode(state))
      return
    }
    guard CGPreflightScreenCaptureAccess(), AXIsProcessTrusted() else { return }
    if operation == "--clipboard" {
      guard CommandLine.arguments.count == 3 else { return }
      try DesktopClipboard(staging: URL(fileURLWithPath: CommandLine.arguments[2])).run()
      return
    }
    guard let line = readLine(), let flags = Int(line) else { return }
    if flags & 32 != 0 {
      runApplication(flags: flags)
    } else {
      try await desktop(flags: flags)
    }
  }

  // The screen helper needs an AppKit event loop for display changes and the
  // registered exit shortcut. It never becomes the foreground application.
  @MainActor
  private static func runApplication(flags: Int) {
    let app = NSApplication.shared
    app.setActivationPolicy(.accessory)
    Task { @MainActor in
      do {
        try await desktop(flags: flags)
        exit(0)
      } catch {
        exit(1)
      }
    }
    app.run()
  }

  @MainActor
  private static func desktop(flags: Int) async throws {
    try await DisplayPower().withAwakeDisplay(find: {
      let content = try await SCShareableContent.excludingDesktopWindows(
        false, onScreenWindowsOnly: true)
      return content.displays.first { $0.displayID == CGMainDisplayID() }
    }) { display in
      try await capture(display, flags: flags)
    }
  }

  @MainActor
  private static func capture(_ display: SCDisplay, flags: Int) async throws {
    signal(SIGPIPE, SIG_IGN)
    let session = DesktopSession(flags: flags)
    try await session.run(initial: display)
  }
}

extension DisplaySource {
  fileprivate static func active() throws -> [DisplaySource] {
    var ids = [CGDirectDisplayID](repeating: 0, count: 64)
    var count: UInt32 = 0
    guard CGGetActiveDisplayList(UInt32(ids.count), &ids, &count) == .success else {
      throw CocoaError(.fileReadUnknown)
    }
    return ids.prefix(Int(count)).compactMap { id in
      let bounds = CGDisplayBounds(id)
      guard CGDisplayMirrorsDisplay(id) == kCGNullDirectDisplay, !bounds.isEmpty else {
        return nil
      }
      return DisplaySource(
        id: id, bounds: bounds,
        pixelWidth: CGDisplayCopyDisplayMode(id)?.pixelWidth ?? Int(bounds.width),
        rotation: CGDisplayRotation(id))
    }
  }
}

@MainActor
private final class DesktopSession {
  private enum Event {
    case command(String)
    case refresh
    case localExit
    case failed(UInt32, Error)
    case closed
  }

  private var flags: Int
  private lazy var privacy = PrivacyOverlay { [weak self] in
    self?.events.continuation.yield(.localExit)
  }
  // Keep the verified process for quality/display restarts while the cover is on.
  private var privacyOwner: SCRunningApplication?
  private var inheritedActivation = false
  private var enablingPrivacy: Bool { privacy.style.enabled && privacyOwner == nil }
  private var switching: Bool { flags & 32 != 0 }
  private let cursor = Cursor()
  private var localCursor = false
  private var catalog = DisplayCatalog()
  private var recovery = CaptureRecovery()
  private var codec: UInt8 = 0
  private var stream: SCStream?
  private var config: SCStreamConfiguration?
  private var capture: Capture?
  private let events = AsyncStream.makeStream(of: Event.self)

  init(flags: Int) {
    self.flags = flags
  }

  func run(initial: SCDisplay) async throws {
    _ = catalog.update(try DisplaySource.active(), primary: initial.displayID)
    guard let source = catalog.current else { return }
    let (first, header) = try prepareViewer(source)
    try FileHandle.standardOutput.write(contentsOf: header)
    guard readLine() == "V" else { return }
    if switching {
      first.write(4, catalog.packet(flags: flags))
    } else {
      try await start(initial, source: source, capture: first)
    }
    let continuation = events.continuation
    let polling = Task { @MainActor in
      var ticks = 0
      while !Task.isCancelled {
        if let shape = cursor.changedShape() { capture?.write(3, shape) }
        ticks += 1
        if switching && ticks.isMultiple(of: 15) { continuation.yield(.refresh) }
        try await Task.sleep(for: .milliseconds(33))
      }
    }
    DispatchQueue.global().async {
      while let line = readLine() { continuation.yield(.command(line)) }
      continuation.yield(.closed)
    }
    defer {
      continuation.finish()
      polling.cancel()
      privacy.stop()
      capture?.input.release()
    }
    for await event in events.stream {
      switch event {
      case .closed:
        await stop()
        return
      case .refresh:
        try await refresh()
      case .localExit:
        guard privacy.style.enabled else { continue }
        capture?.input.release()
        let result = try await PrivacyLock().exit { privacy.stop() }
        if result == .locked {
          if privacyOwner == nil { try reportPrivacy(.unavailable) }
          privacyOwner = nil
        }
        try reportPrivacy(result)
      case .failed(let epoch, let error):
        try await recover(epoch, after: error)
      case .command(let line):
        try await command(line)
      }
    }
  }

  private func prepareViewer(_ source: DisplaySource) throws -> (Capture, Data) {
    let (width, height) = source.size(flags: flags)
    let first = try prepare(source)
    codec = first.codec
    return (
      first,
      Data([
        UInt8(width >> 8), UInt8(width & 255), UInt8(height >> 8), UInt8(height & 255), codec,
      ])
    )
  }

  private func handoff(_ capabilities: Int) async throws {
    // Drain old pictures and release input, but never tear down the local cover.
    await stop()
    flags = capabilities
    codec = 0
    localCursor = false
    inheritedActivation = enablingPrivacy
    _ = catalog.update(try DisplaySource.active(), primary: CGMainDisplayID())
    catalog.handoff()
    guard let source = catalog.current else { throw CocoaError(.fileReadUnknown) }
    let (first, header) = try prepareViewer(source)
    first.write(7, Data([privacy.style.rawValue]) + header)
    first.write(4, catalog.packet(flags: flags))
  }

  private func prepare(_ source: DisplaySource) throws -> Capture {
    let (width, height) = source.size(flags: flags)
    let input = Input(
      bounds: source.bounds, width: width, height: height,
      doubleClickInterval: NSEvent.doubleClickInterval)
    let epoch = catalog.epoch
    let continuation = events.continuation
    guard
      let next = Capture(
        width: width, height: height, flags: codec == 0 ? flags : (flags & 64) | Int(codec),
        fps: flags & 4 != 0 ? 120 : 60, input: input,
        failed: { continuation.yield(.failed(epoch, $0)) })
    else { throw CocoaError(.fileReadUnknown) }
    capture = next
    return next
  }

  private func start(
    _ display: SCDisplay, source: DisplaySource, capture: Capture,
    excluding owner: SCRunningApplication? = nil
  ) async throws {
    let (width, height) = source.size(flags: flags)
    let config = SCStreamConfiguration()
    config.width = width
    config.height = height
    config.pixelFormat = kCVPixelFormatType_32BGRA
    config.minimumFrameInterval = CMTime(value: 1, timescale: 60)
    config.queueDepth = 3
    config.showsCursor = !localCursor
    let filter: SCContentFilter
    if let owner {
      // Excluding the process also covers windows added on other displays.
      filter = SCContentFilter(
        display: display, excludingApplications: [owner], exceptingWindows: [])
    } else {
      filter = SCContentFilter(display: display, excludingWindows: [])
    }
    let stream = SCStream(filter: filter, configuration: config, delegate: capture)
    try stream.addStreamOutput(capture, type: .screen, sampleHandlerQueue: .init(label: "screen"))
    self.stream = stream
    self.config = config
    cursor.enable(localCursor)
    try await stream.startCapture()
  }

  private func stop() async {
    cursor.enable(false)
    capture?.input.release()
    if let stream { try? await stream.stopCapture() }
    capture?.finish()
    stream = nil
    config = nil
    capture = nil
  }

  private func recover(_ epoch: UInt32, after error: Error) async throws {
    guard catalog.epoch == epoch else { return }
    guard switching, CGPreflightScreenCaptureAccess(), AXIsProcessTrusted() else { throw error }
    let delay = try recovery.delay(after: error)
    await stop()
    try await Task.sleep(for: delay)
    // Retire the decoder even if the display is unchanged. Only the viewer's
    // matching READY can start the replacement stream and accept input again.
    try await refresh(restarting: true)
  }

  private func refresh(requested: UInt32? = nil, restarting: Bool = false) async throws {
    let epoch = catalog.epoch
    guard
      catalog.update(
        try DisplaySource.active(), primary: CGMainDisplayID(), requested: requested,
        restarting: restarting)
    else { return }
    if catalog.epoch != epoch && capture != nil { await stop() }
    if catalog.current == nil && enablingPrivacy {
      privacy.stop()
      try reportPrivacy(.unavailable)
    }
    try send(4, catalog.packet(flags: flags))
  }

  private func send(_ kind: UInt8, _ packet: Data) throws {
    if let capture {
      capture.write(kind, packet)
    } else {
      try Capture.send(kind, packet)
    }
  }

  private func reportPrivacy(_ event: PrivacyScreenEvent) throws {
    try send(6, Data([privacy.style.rawValue, event.rawValue]))
  }

  private func setPrivacy(_ style: PrivacyScreen) async throws {
    // Drain the unfiltered producer before presenting the first cover. The
    // replacement stream starts only after the viewer accepts its new epoch.
    inheritedActivation = false
    let enabling = style.enabled && !privacy.style.enabled
    guard !enabling || catalog.current != nil else {
      try reportPrivacy(.unavailable)
      return
    }
    let restart = enabling && stream != nil
    if restart { await stop() }
    if !style.enabled { privacyOwner = nil }
    if !privacy.show(style) {
      try reportPrivacy(.unavailable)
    } else if !enablingPrivacy {
      // Only an in-place poster change or turning the cover off is synchronous.
      try reportPrivacy(.applied)
    }
    if restart {
      catalog.restart()
      try send(4, catalog.packet(flags: flags))
    }
  }

  private func resume(_ source: DisplaySource) async throws {
    guard CGPreflightScreenCaptureAccess(), AXIsProcessTrusted() else {
      throw CocoaError(.fileReadNoPermission)
    }
    let epoch = catalog.epoch
    let activating = enablingPrivacy

    // Use the same ScreenCaptureKit snapshot for the display and the owner.
    // A restored preference takes this path on the very first video epoch.
    @MainActor func startStream() async throws -> SCRunningApplication? {
      let content = try await SCShareableContent.excludingDesktopWindows(
        false, onScreenWindowsOnly: true)
      let owner: SCRunningApplication?
      if activating {
        guard let app = content.applications.first(where: { $0.processID == getpid() }) else {
          return nil
        }
        owner = app
      } else {
        owner = privacyOwner
      }
      try await refresh()
      guard catalog.epoch == epoch else { return owner }
      guard let display = content.displays.first(where: { $0.displayID == source.id }) else {
        throw SCStreamError(.noCaptureSource)
      }
      let next = try capture ?? prepare(source)
      try await start(display, source: source, capture: next, excluding: owner)
      return owner
    }

    guard activating else {
      do {
        _ = try await startStream()
      } catch {
        try await recover(epoch, after: error)
      }
      return
    }
    let owner = try await PrivacyActivation().start(
      covered: { privacy.coversAllScreens }, startFilteredStream: startStream)
    // A newer catalog will get its own R. Never confirm a superseded stream.
    guard catalog.epoch == epoch else { return }
    if let owner {
      privacyOwner = owner
      if !inheritedActivation { try reportPrivacy(.applied) }
    } else {
      // Discard partial output and late failure events before restarting video.
      await stop()
      privacy.stop()
      try reportPrivacy(.unavailable)
      catalog.restart()
      try send(4, catalog.packet(flags: flags))
    }
  }

  private func command(_ line: String) async throws {
    if switching, line.hasPrefix("H "), let next = Int(line.dropFirst(2)), next & 32 != 0 {
      try await handoff(next)
    } else if switching, line.hasPrefix("M "), let value = UInt8(line.dropFirst(2)),
      let style = PrivacyScreen(rawValue: value)
    {
      try await setPrivacy(style)
    } else if switching, line.hasPrefix("Q "), let quality = Int(line.dropFirst(2)),
      (1...3).contains(quality)
    {
      flags = (flags & ~0x18) | (quality << 3)
      try await refresh(requested: catalog.active)
    } else if switching, line.hasPrefix("S "), let id = UInt32(line.dropFirst(2)) {
      try await refresh(requested: id)
    } else if switching, line == "R \(catalog.epoch)", stream == nil, let source = catalog.current {
      try await resume(source)
    } else if line == "C 1" || line == "C 0" {
      localCursor = line == "C 1"
      guard let stream, let config, config.showsCursor == localCursor else { return }
      config.showsCursor = !localCursor
      do {
        try await stream.updateConfiguration(config)
        cursor.enable(localCursor)
      } catch {
        config.showsCursor = localCursor
      }
    } else if let capture, stream != nil {
      if line == "G" {
        capture.grantFrame()
      } else if line.hasPrefix("B "), let target = Int(line.dropFirst(2)) {
        capture.setBitRate(target)
      } else if let source = catalog.current {
        if switching
          && (CGDisplayIsActive(source.id) == 0
            || CGDisplayBounds(source.id) != source.bounds
            || CGDisplayRotation(source.id) != source.rotation)
        {
          try await refresh()
          return
        }
        capture.input.apply(line)
      }
    }
  }
}

// Send a cursor image and its hot spot only when the shape changes. The
// browser moves it locally. Observers keep the system cursor in the video.
@MainActor
private final class Cursor {
  private var enabled = false
  private var previous: NSCursor?

  func enable(_ value: Bool) {
    enabled = value
    previous = nil
  }

  func changedShape() -> Data? {
    guard enabled, let cursor = NSCursor.currentSystem, cursor != previous else { return nil }
    previous = cursor
    let image = cursor.image
    let width = Int(image.size.width)
    let height = Int(image.size.height)
    guard (1...128).contains(width), (1...128).contains(height),
      let bitmap = NSBitmapImageRep(
        bitmapDataPlanes: nil, pixelsWide: width, pixelsHigh: height,
        bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
        colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0),
      let context = NSGraphicsContext(bitmapImageRep: bitmap)
    else { return Data([0]) }
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = context
    image.draw(in: CGRect(origin: .zero, size: image.size))
    NSGraphicsContext.restoreGraphicsState()
    guard let png = bitmap.representation(using: .png, properties: [:]), png.count <= 65534
    else { return Data([0]) }
    return Data([UInt8(clamping: Int(cursor.hotSpot.x)), UInt8(clamping: Int(cursor.hotSpot.y))])
      + png
  }
}

private final class Capture: NSObject, SCStreamDelegate, SCStreamOutput {
  private let queue = DispatchQueue(label: "encode")
  private let encoder: VTCompressionSession
  private let lock = NSLock()
  private var ready = true
  private var busy = false
  private var latest: CMSampleBuffer?
  private var pendingBitRate: Int?
  private let outputLock = NSLock()
  let codec: UInt8

  func setBitRate(_ target: Int) {
    lock.lock()
    pendingBitRate = target
    lock.unlock()
  }

  let input: Input
  private let failed: (Error) -> Void
  private var closed = false

  init?(
    width: Int, height: Int, flags: Int, fps: Int, input: Input, failed: @escaping (Error) -> Void
  ) {
    self.failed = failed
    self.input = input
    let interval = fps * (flags & 64 != 0 ? 30 : 2)
    if flags & 2 != 0, let session = Self.prepare(width, height, fps, interval, hevc: true) {
      encoder = session
      codec = 2
    } else if flags & 1 != 0, let session = Self.prepare(width, height, fps, interval, hevc: false) {
      encoder = session
      codec = 1
    } else {
      return nil
    }
    super.init()
  }

  private static func prepare(
    _ width: Int, _ height: Int, _ fps: Int, _ interval: Int, hevc: Bool
  ) -> VTCompressionSession? {
    let spec = [kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder: true]
    var session: VTCompressionSession?
    guard
      VTCompressionSessionCreate(
        allocator: nil, width: Int32(width), height: Int32(height),
        codecType: hevc ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264,
        encoderSpecification: spec as CFDictionary, imageBufferAttributes: nil,
        compressedDataAllocator: nil, outputCallback: nil, refcon: nil,
        compressionSessionOut: &session) == noErr, let session
    else { return nil }
    let properties: [CFString: Any] = [
      kVTCompressionPropertyKey_RealTime: true,
      kVTCompressionPropertyKey_AllowFrameReordering: false,
      kVTCompressionPropertyKey_ProfileLevel: hevc
        ? kVTProfileLevel_HEVC_Main_AutoLevel : kVTProfileLevel_H264_ConstrainedBaseline_AutoLevel,
      kVTCompressionPropertyKey_ExpectedFrameRate: fps,
      kVTCompressionPropertyKey_MaxKeyFrameInterval: interval,
      kVTCompressionPropertyKey_AverageBitRate: 6_000_000,
    ]
    guard VTSessionSetProperties(session, propertyDictionary: properties as CFDictionary) == noErr,
      VTCompressionSessionPrepareToEncodeFrames(session) == noErr
    else {
      VTCompressionSessionInvalidate(session)
      return nil
    }
    return session
  }

  func stream(_ stream: SCStream, didStopWithError error: Error) {
    input.release()
    failed(error)
  }

  // Drain the last access unit before the next catalog packet. A late
  // ScreenCaptureKit callback must never enter the replacement decoder.
  func finish() {
    lock.lock()
    closed = true
    latest = nil
    lock.unlock()
    queue.sync { VTCompressionSessionInvalidate(encoder) }
  }

  func stream(
    _ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer,
    of type: SCStreamOutputType
  ) {
    guard type == .screen, sample.isValid, sample.imageBuffer != nil,
      let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false)
        as? [[SCStreamFrameInfo: Any]],
      let raw = attachments.first?[.status] as? Int,
      SCFrameStatus(rawValue: raw) == .complete
    else { return }
    lock.lock()
    latest = sample
    scheduleIfReady()
    lock.unlock()
  }

  func grantFrame() {
    lock.lock()
    ready = true
    scheduleIfReady()
    lock.unlock()
  }

  private func scheduleIfReady() {
    guard !closed, ready, !busy, latest != nil else { return }
    busy = true
    queue.async { self.drain() }
  }

  // Keep at most one pending raw frame. Waiting on the output pipe must
  // neither block input nor queue stale pictures on a slow relay.
  private func drain() {
    while true {
      lock.lock()
      guard ready, let sample = latest, let image = sample.imageBuffer else {
        busy = false
        lock.unlock()
        return
      }
      latest = nil
      ready = false
      let bitRate = pendingBitRate
      pendingBitRate = nil
      lock.unlock()
      autoreleasepool {
        // Apply changes between frames without blocking the input loop or
        // queuing work behind a potentially long-running drain.
        if let bitRate {
          VTSessionSetProperty(
            encoder, key: kVTCompressionPropertyKey_AverageBitRate,
            value: NSNumber(value: bitRate))
        }
        let status = VTCompressionSessionEncodeFrame(
          encoder, imageBuffer: image, presentationTimeStamp: sample.presentationTimeStamp,
          duration: .invalid, frameProperties: nil, infoFlagsOut: nil
        ) { status, _, buffer in
          guard status == noErr, let buffer, let (kind, data) = self.annexB(buffer) else {
            self.input.release()
            exit(1)
          }
          self.write(kind, data)
        }
        // Keep one frame in the encoder and never mix codecs mid-session.
        guard status == noErr,
          VTCompressionSessionCompleteFrames(encoder, untilPresentationTimeStamp: .invalid)
            == noErr
        else {
          input.release()
          exit(1)
        }
      }
    }
  }

  func write(_ format: UInt8, _ data: Data) {
    outputLock.lock()
    defer { outputLock.unlock() }
    do {
      try Self.send(format, data)
    } catch {
      input.release()
      exit(1)
    }
  }

  static func send(_ format: UInt8, _ data: Data) throws {
    var size = UInt32(data.count).bigEndian
    var header = Data([format])
    withUnsafeBytes(of: &size) { header.append(contentsOf: $0) }
    try FileHandle.standardOutput.write(contentsOf: header)
    try FileHandle.standardOutput.write(contentsOf: data)
  }

  // Convert length-prefixed VideoToolbox NAL units to Annex B, with the
  // decoder configuration preceding each key frame.
  private func annexB(_ sample: CMSampleBuffer) -> (UInt8, Data)? {
    guard let block = sample.dataBuffer, let format = sample.formatDescription else { return nil }
    let start: [UInt8] = [0, 0, 0, 1]
    var result = Data()
    let attachments =
      CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false)
      as? [[CFString: Any]]
    let key = attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool != true
    if key {
      for index in 0..<(codec == 2 ? 3 : 2) {
        var bytes: UnsafePointer<UInt8>?
        var size = 0
        var prefix: Int32 = 0
        let status: OSStatus
        if codec == 2 {
          status = CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(
            format, parameterSetIndex: index, parameterSetPointerOut: &bytes,
            parameterSetSizeOut: &size, parameterSetCountOut: nil, nalUnitHeaderLengthOut: &prefix)
        } else {
          status = CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
            format, parameterSetIndex: index, parameterSetPointerOut: &bytes,
            parameterSetSizeOut: &size, parameterSetCountOut: nil, nalUnitHeaderLengthOut: &prefix
          )
        }
        guard status == noErr, let bytes, prefix == 4 else { return nil }
        result.append(contentsOf: start)
        result.append(bytes, count: size)
      }
    }
    let count = CMBlockBufferGetDataLength(block)
    var bytes = [UInt8](repeating: 0, count: count)
    guard
      CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: count, destination: &bytes)
        == noErr
    else { return nil }
    var offset = 0
    while offset + 4 <= count {
      let length = bytes[offset..<(offset + 4)].reduce(0) { ($0 << 8) | Int($1) }
      offset += 4
      guard length > 0, offset + length <= count else { return nil }
      result.append(contentsOf: start)
      result.append(contentsOf: bytes[offset..<(offset + length)])
      offset += length
    }
    return offset == count && count > 0 ? (key ? 1 : 2, result) : nil
  }
}
