import ApplicationServices
import CoreImage
import Foundation
import Darwin
import ScreenCaptureKit
import VideoToolbox

// The signed helper only talks to its parent on stdin/stdout. It never asks
// for privacy permissions or opens a listener.
@main
enum ScreenHelper {
  static func main() async throws {
    guard CGPreflightScreenCaptureAccess(), AXIsProcessTrusted() else { return }
    let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
    guard let display = content.displays.first(where: { $0.displayID == CGMainDisplayID() }) else {
      return
    }
    let bounds = CGDisplayBounds(display.displayID)
    let pixelWidth = CGFloat(CGDisplayCopyDisplayMode(display.displayID)?.pixelWidth ?? display.width)
    let scale = min(pixelWidth / bounds.width, 1920 / bounds.width, 1080 / bounds.height)
    let width = max(2, Int(bounds.width * scale) & ~1)
    let height = max(2, Int(bounds.height * scale) & ~1)
    let config = SCStreamConfiguration()
    config.width = width
    config.height = height
    config.pixelFormat = kCVPixelFormatType_32BGRA
    config.minimumFrameInterval = CMTime(value: 1, timescale: 60)
    config.queueDepth = 3
    config.showsCursor = true
    let filter = SCContentFilter(display: display, excludingWindows: [])
    let input = Input(bounds: bounds, width: width, height: height)
    signal(SIGPIPE, SIG_IGN)
    try FileHandle.standardOutput.write(
      contentsOf: Data([UInt8(width >> 8), UInt8(width & 255), UInt8(height >> 8), UInt8(height & 255)]))
    guard let mode = readLine() else { return }
    let capture = Capture(width: width, height: height, h264: mode == "H", input: input)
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
          } catch {
            config.showsCursor = !show
          }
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

private final class Capture: NSObject, SCStreamDelegate, SCStreamOutput {
  private let queue = DispatchQueue(label: "encode")
  private let context = CIContext()
  private var encoder: VTCompressionSession?
  private let lock = NSLock()
  private var busy = false
  private var latest: CMSampleBuffer?
  private var pendingBitRate: Int?

  func setBitRate(_ target: Int) {
    lock.lock()
    pendingBitRate = target
    lock.unlock()
  }

  private let input: Input

  init(width: Int, height: Int, h264: Bool, input: Input) {
    self.input = input
    super.init()
    guard h264 else { return }
    let spec = [kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder: true]
    var session: VTCompressionSession?
    guard VTCompressionSessionCreate(
      allocator: nil, width: Int32(width), height: Int32(height), codecType: kCMVideoCodecType_H264,
      encoderSpecification: spec as CFDictionary, imageBufferAttributes: nil,
      compressedDataAllocator: nil, outputCallback: nil, refcon: nil,
      compressionSessionOut: &session) == noErr, let session else { return }
    let properties: [CFString: Any] = [
      kVTCompressionPropertyKey_RealTime: true,
      kVTCompressionPropertyKey_AllowFrameReordering: false,
      kVTCompressionPropertyKey_ProfileLevel: kVTProfileLevel_H264_ConstrainedBaseline_AutoLevel,
      kVTCompressionPropertyKey_ExpectedFrameRate: 60,
      kVTCompressionPropertyKey_MaxKeyFrameInterval: 120,
      kVTCompressionPropertyKey_AverageBitRate: 6_000_000,
    ]
    guard VTSessionSetProperties(session, propertyDictionary: properties as CFDictionary) == noErr,
      VTCompressionSessionPrepareToEncodeFrames(session) == noErr
    else { return }
    encoder = session
  }

  func stream(_ stream: SCStream, didStopWithError error: Error) {
    // Shutdown the input loop as well if the display or permission goes away.
    input.release()
    exit(1)
  }

  func stream(_ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer,
              of type: SCStreamOutputType) {
    guard type == .screen, sample.isValid, sample.imageBuffer != nil,
      let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false)
        as? [[SCStreamFrameInfo: Any]],
      let raw = attachments.first?[.status] as? Int,
      SCFrameStatus(rawValue: raw) == .complete
    else { return }
    lock.lock()
    latest = sample
    if !busy {
      busy = true
      queue.async { self.drain() }
    }
    lock.unlock()
  }

  // Keep at most one pending raw frame. Waiting on the output pipe must
  // neither block input nor queue stale pictures on a slow relay.
  private func drain() {
    while true {
      lock.lock()
      guard let sample = latest, let image = sample.imageBuffer else {
        busy = false
        lock.unlock()
        return
      }
      latest = nil
      let bitRate = pendingBitRate
      pendingBitRate = nil
      lock.unlock()
      autoreleasepool {
        if let encoder {
          // Apply changes between frames without blocking the input loop or
          // queuing work behind a potentially long-running drain.
          if let bitRate {
            VTSessionSetProperty(encoder, key: kVTCompressionPropertyKey_AverageBitRate,
                                 value: NSNumber(value: bitRate))
          }
          let status = VTCompressionSessionEncodeFrame(
            encoder, imageBuffer: image, presentationTimeStamp: sample.presentationTimeStamp,
            duration: .invalid, frameProperties: nil, infoFlagsOut: nil
          ) { status, _, buffer in
            if status == noErr, let buffer, let data = Self.annexB(buffer) {
              Self.write(50, data)
            } else {
              self.encoder = nil
              self.jpeg(image)
            }
          }
          // Serialize callbacks, including the initial key frame.
          if status == noErr {
            VTCompressionSessionCompleteFrames(encoder, untilPresentationTimeStamp: .invalid)
            return
          }
          self.encoder = nil
        }
        jpeg(image)
      }
    }
  }

  private func jpeg(_ image: CVPixelBuffer) {
    if let data = context.jpegRepresentation(
      of: CIImage(cvPixelBuffer: image), colorSpace: CGColorSpaceCreateDeviceRGB())
    {
      Self.write(21, data)
    }
  }

  private static func write(_ format: UInt8, _ data: Data) {
    var size = UInt32(data.count).bigEndian
    var header = Data([format])
    withUnsafeBytes(of: &size) { header.append(contentsOf: $0) }
    try? FileHandle.standardOutput.write(contentsOf: header)
    try? FileHandle.standardOutput.write(contentsOf: data)
  }

  // Convert length-prefixed VideoToolbox NAL units to Annex B, with the
  // decoder configuration preceding each key frame. noVNC expects one slice.
  private static func annexB(_ sample: CMSampleBuffer) -> Data? {
    guard let block = sample.dataBuffer, let format = sample.formatDescription else { return nil }
    let start: [UInt8] = [0, 0, 0, 1]
    var result = Data()
    let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false)
      as? [[CFString: Any]]
    if attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool != true {
      for index in 0...1 {
        var bytes: UnsafePointer<UInt8>?
        var size = 0
        var prefix: Int32 = 0
        guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
          format, parameterSetIndex: index, parameterSetPointerOut: &bytes,
          parameterSetSizeOut: &size, parameterSetCountOut: nil, nalUnitHeaderLengthOut: &prefix
        ) == noErr, let bytes, prefix == 4 else { return nil }
        result.append(contentsOf: start)
        result.append(bytes, count: size)
      }
    }
    let count = CMBlockBufferGetDataLength(block)
    var bytes = [UInt8](repeating: 0, count: count)
    guard CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: count, destination: &bytes)
      == noErr else { return nil }
    var offset = 0
    var slices = 0
    while offset + 4 <= count {
      let length = bytes[offset..<(offset + 4)].reduce(0) { ($0 << 8) | Int($1) }
      offset += 4
      guard length > 0, offset + length <= count else { return nil }
      let type = bytes[offset] & 31
      if type == 1 || type == 5 { slices += 1 }
      result.append(contentsOf: start)
      result.append(contentsOf: bytes[offset..<(offset + length)])
      offset += length
    }
    return offset == count && slices == 1 ? result : nil
  }
}
