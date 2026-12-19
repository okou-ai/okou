import AppKit
import ApplicationServices
import CoreServices
import Darwin
import Foundation
import ScreenCaptureKit
import VideoToolbox

// The signed helper only talks to its parent on stdin/stdout. It never asks
// for privacy permissions or opens a listener.
@main
enum ScreenHelper {
  static func main() async throws {
    let operation = CommandLine.arguments.dropFirst().first
    if operation == "--register-host" || operation == "--check-host" {
      let app = URL(fileURLWithPath: CommandLine.arguments[0])
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .resolvingSymlinksInPath()
      guard let identifier = Bundle(url: app)?.bundleIdentifier else { exit(1) }
      if operation == "--register-host" {
        _ = LSRegisterURL(app as CFURL, true)
      }
      // Registration can return success for a temporary location that
      // Launch Services will not resolve when Privacy & Security needs it.
      let registered = NSWorkspace.shared.urlForApplication(withBundleIdentifier: identifier)
      guard registered?.resolvingSymlinksInPath().path == app.path else { exit(1) }
      return
    }
    if operation == "--diagnose" {
      let session = CGSessionCopyCurrentDictionary() as? [String: Any]
      let console = (session?["kCGSSessionUserIDKey"] as? NSNumber)?.uint32Value == getuid()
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
    let fast = flags & 4 != 0
    let fps = fast ? 120 : 60
    let bounds = CGDisplayBounds(display.displayID)
    let pixelWidth = CGFloat(
      CGDisplayCopyDisplayMode(display.displayID)?.pixelWidth ?? display.width)
    let limit: CGFloat
    switch flags >> 3 {
    case 0: limit = fast ? 2160 : 1080
    case 1: limit = 1080
    case 2: limit = 1440
    case 3: limit = 2160
    default: return
    }
    let scale = min(
      pixelWidth / bounds.width, (limit * 16 / 9) / bounds.width, limit / bounds.height)
    let width = max(2, Int(bounds.width * scale) & ~1)
    let height = max(2, Int(bounds.height * scale) & ~1)
    let config = SCStreamConfiguration()
    config.width = width
    config.height = height
    config.pixelFormat = kCVPixelFormatType_32BGRA
    config.minimumFrameInterval = CMTime(value: 1, timescale: Int32(fps))
    config.queueDepth = 3
    config.showsCursor = true
    let filter = SCContentFilter(display: display, excludingWindows: [])
    let input = Input(bounds: bounds, width: width, height: height)
    signal(SIGPIPE, SIG_IGN)
    guard let capture = Capture(width: width, height: height, flags: flags, fps: fps, input: input)
    else { return }
    try FileHandle.standardOutput.write(
      contentsOf: Data([
        UInt8(width >> 8), UInt8(width & 255), UInt8(height >> 8), UInt8(height & 255),
        capture.codec,
      ]))
    guard let mode = readLine() else { return }
    capture.paced = mode == "V"
    if mode == "D" {
      capture.setBitRate(width * height > 1920 * 1080 ? 50_000_000 : 16_000_000)
    } else {
      config.minimumFrameInterval = CMTime(value: 1, timescale: 60)
    }
    let cursor = Cursor()
    let polling = Task { @MainActor in
      while !Task.isCancelled {
        if let shape = cursor.changedShape() { capture.write(3, shape) }
        try await Task.sleep(for: .milliseconds(33))
      }
    }
    defer { polling.cancel() }
    let stream = SCStream(filter: filter, configuration: config, delegate: capture)
    try stream.addStreamOutput(capture, type: .screen, sampleHandlerQueue: .init(label: "screen"))
    try await stream.startCapture()
    await Task.detached {
      while let line = readLine() {
        if line == "C 1" || line == "C 0" {
          let show = line == "C 0"
          guard config.showsCursor != show else { continue }
          config.showsCursor = show
          do {
            try await stream.updateConfiguration(config)
            await cursor.enable(!show)
          } catch {
            config.showsCursor = !show
          }
        } else if line == "I" {
          capture.requestKeyFrame()
        } else if line == "G" {
          capture.grantFrame()
        } else if line.hasPrefix("B "), let target = Int(line.dropFirst(2)) {
          capture.setBitRate(target)
        } else {
          input.apply(line)
        }
      }
      input.release()
    }.value
    try await stream.stopCapture()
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
  var paced = false
  private var ready = true
  private var busy = false
  private var latest: CMSampleBuffer?
  private var pendingBitRate: Int?
  private var forceKey = false
  private let outputLock = NSLock()
  let codec: UInt8

  func requestKeyFrame() {
    lock.lock()
    forceKey = true
    lock.unlock()
  }

  func setBitRate(_ target: Int) {
    lock.lock()
    pendingBitRate = target
    lock.unlock()
  }

  private let input: Input

  init?(width: Int, height: Int, flags: Int, fps: Int, input: Input) {
    self.input = input
    if flags & 2 != 0, let session = Self.prepare(width, height, fps, hevc: true) {
      encoder = session
      codec = 2
    } else if flags & 1 != 0, let session = Self.prepare(width, height, fps, hevc: false) {
      encoder = session
      codec = 1
    } else {
      return nil
    }
    super.init()
  }

  private static func prepare(_ width: Int, _ height: Int, _ fps: Int, hevc: Bool)
    -> VTCompressionSession?
  {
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
      kVTCompressionPropertyKey_MaxKeyFrameInterval: fps * 2,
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
    // Shutdown the input loop as well if the display or permission goes away.
    input.release()
    exit(1)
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
    guard ready, !busy, latest != nil else { return }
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
      ready = !paced
      let keyFrame = forceKey
      forceKey = false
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
        let options = [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary
        let status = VTCompressionSessionEncodeFrame(
          encoder, imageBuffer: image, presentationTimeStamp: sample.presentationTimeStamp,
          duration: .invalid, frameProperties: keyFrame ? options : nil, infoFlagsOut: nil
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
    var size = UInt32(data.count).bigEndian
    var header = Data([format])
    withUnsafeBytes(of: &size) { header.append(contentsOf: $0) }
    do {
      try FileHandle.standardOutput.write(contentsOf: header)
      try FileHandle.standardOutput.write(contentsOf: data)
    } catch {
      input.release()
      exit(1)
    }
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
