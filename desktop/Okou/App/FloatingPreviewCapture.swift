import CoreGraphics
import CoreMedia
import CoreVideo
import Foundation
import IOSurface
import OkouCore
@preconcurrency import ScreenCaptureKit

/// Wraps an `IOSurfaceRef` for handoff from ScreenCaptureKit's output queue to `MainActor`.
/// `IOSurfaceRef` is a reference-counted, thread-safe kernel GPU surface handle.
final class SendableSurface: @unchecked Sendable {
  let surface: IOSurfaceRef
  let pixelSize: CGSize

  init(surface: IOSurfaceRef, pixelSize: CGSize) {
    self.surface = surface
    self.pixelSize = pixelSize
  }
}

/// Captures a single macOS window (including background / occluded windows) via
/// ScreenCaptureKit and streams zero-copy `IOSurface` frames plus throttled
/// top-right luminance samples for adaptive hover-control contrast.
@MainActor
final class FloatingPreviewCapture {
  private final class StreamOutputRelay: NSObject, SCStreamOutput, SCStreamDelegate,
    @unchecked Sendable
  {
    private let onFrame: @Sendable (SendableSurface, Double?) -> Void
    private let onStopped: @Sendable () -> Void
    private let lock = NSLock()
    private var lastLuminanceSampleUptime: TimeInterval = 0

    init(
      onFrame: @escaping @Sendable (SendableSurface, Double?) -> Void,
      onStopped: @escaping @Sendable () -> Void
    ) {
      self.onFrame = onFrame
      self.onStopped = onStopped
    }

    func stream(
      _ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer,
      of type: SCStreamOutputType
    ) {
      guard type == .screen, sampleBuffer.isValid else { return }
      guard
        let attachments = CMSampleBufferGetSampleAttachmentsArray(
          sampleBuffer, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]],
        let statusRaw = attachments.first?[.status] as? Int,
        let status = SCFrameStatus(rawValue: statusRaw),
        status == .complete
      else { return }

      guard let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer),
        let unmanagedSurface = CVPixelBufferGetIOSurface(pixelBuffer)
      else { return }
      let surface = unmanagedSurface.takeUnretainedValue()
      let width = CVPixelBufferGetWidth(pixelBuffer)
      let height = CVPixelBufferGetHeight(pixelBuffer)
      guard width > 0, height > 0 else { return }

      let luminance = sampleControlRegionLuminanceIfDue(pixelBuffer)
      onFrame(
        SendableSurface(surface: surface, pixelSize: CGSize(width: width, height: height)),
        luminance)
    }

    func stream(_ stream: SCStream, didStopWithError error: any Error) {
      onStopped()
    }

    private func sampleControlRegionLuminanceIfDue(_ pixelBuffer: CVPixelBuffer) -> Double? {
      let now = ProcessInfo.processInfo.systemUptime
      lock.lock()
      let shouldSample = now - lastLuminanceSampleUptime >= 0.45
      if shouldSample { lastLuminanceSampleUptime = now }
      lock.unlock()
      guard shouldSample else { return nil }

      guard CVPixelBufferGetPixelFormatType(pixelBuffer) == kCVPixelFormatType_32BGRA,
        CVPixelBufferLockBaseAddress(pixelBuffer, .readOnly) == kCVReturnSuccess
      else { return nil }
      defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, .readOnly) }

      guard let base = CVPixelBufferGetBaseAddress(pixelBuffer) else { return nil }
      let width = CVPixelBufferGetWidth(pixelBuffer)
      let height = CVPixelBufferGetHeight(pixelBuffer)
      let bytesPerRow = CVPixelBufferGetBytesPerRow(pixelBuffer)
      guard width >= 8, height >= 8 else { return nil }

      // Sample a small grid in the top-right corner behind the hover control icons.
      let startX = Int(Double(width) * 0.68)
      let endX = max(startX + 1, width - 4)
      let startY = 4
      let endY = max(startY + 1, Int(Double(height) * 0.22))
      let stepX = max(1, (endX - startX) / 6)
      let stepY = max(1, (endY - startY) / 4)

      var sum = 0.0
      var count = 0
      let bytes = base.assumingMemoryBound(to: UInt8.self)
      var y = startY
      while y < endY {
        let rowOffset = y * bytesPerRow
        var x = startX
        while x < endX {
          let offset = rowOffset + x * 4
          let b = Double(bytes[offset]) / 255.0
          let g = Double(bytes[offset + 1]) / 255.0
          let r = Double(bytes[offset + 2]) / 255.0
          sum += 0.2126 * r + 0.7152 * g + 0.0722 * b
          count += 1
          x += stepX
        }
        y += stepY
      }
      return count > 0 ? sum / Double(count) : nil
    }
  }

  private let queue = DispatchQueue(
    label: "ai.okou.desktop.floating-preview.capture", qos: .userInteractive)
  private var stream: SCStream?
  private var relay: StreamOutputRelay?
  private var startTask: Task<Void, Never>?
  private var currentTarget: AgentDesktopWindowTarget?
  private var currentWindowFrame: CGRect = .zero
  private var desiredDisplaySize: CGSize = CGSize(width: 340, height: 220)
  private var backingScale: CGFloat = 2.0
  private var generation = 0

  var onFrame: ((SendableSurface, Double?) -> Void)?
  var onWindowAspectChanged: ((CGSize) -> Void)?

  func start(
    target: AgentDesktopWindowTarget, displaySize: CGSize, backingScale: CGFloat
  ) {
    self.desiredDisplaySize = displaySize
    self.backingScale = max(1, backingScale)
    if currentTarget == target, stream != nil || startTask != nil { return }
    stop()
    currentTarget = target
    generation += 1
    let activeGeneration = generation

    startTask = Task { [weak self] in
      guard let self else { return }
      await self.beginCapture(target: target, generation: activeGeneration)
    }
  }

  func updateDisplaySize(_ displaySize: CGSize, backingScale: CGFloat) {
    self.desiredDisplaySize = displaySize
    self.backingScale = max(1, backingScale)
    guard let stream, currentWindowFrame.width > 0, currentWindowFrame.height > 0 else { return }
    let config = makeConfiguration(windowFrame: currentWindowFrame)
    Task { try? await stream.updateConfiguration(config) }
  }

  func stop() {
    generation += 1
    startTask?.cancel()
    startTask = nil
    currentTarget = nil
    currentWindowFrame = .zero
    let activeStream = stream
    stream = nil
    relay = nil
    if let activeStream {
      Task { try? await activeStream.stopCapture() }
    }
  }

  private func beginCapture(target: AgentDesktopWindowTarget, generation activeGeneration: Int)
    async
  {
    guard CGPreflightScreenCaptureAccess() else { return }
    do {
      let content = try await SCShareableContent.excludingDesktopWindows(
        false, onScreenWindowsOnly: false)
      guard !Task.isCancelled, self.generation == activeGeneration else { return }

      let targetId = CGWindowID(target.windowNumber)
      let matched =
        content.windows.first(where: { $0.windowID == targetId })
        ?? content.windows.first(where: {
          $0.owningApplication?.processID == target.pid
            && $0.windowLayer == 0
            && $0.frame.width >= 80 && $0.frame.height >= 80
        })
      guard let window = matched, window.frame.width > 0, window.frame.height > 0 else { return }

      currentWindowFrame = window.frame
      onWindowAspectChanged?(window.frame.size)

      let filter = SCContentFilter(desktopIndependentWindow: window)
      let config = makeConfiguration(windowFrame: window.frame)
      let relay = StreamOutputRelay(
        onFrame: { [weak self] surface, luminance in
          Task { @MainActor [weak self] in
            guard let self, self.generation == activeGeneration else { return }
            self.onFrame?(surface, luminance)
          }
        },
        onStopped: { [weak self] in
          Task { @MainActor [weak self] in
            guard let self, self.generation == activeGeneration else { return }
            self.stream = nil
            self.relay = nil
          }
        })
      let stream = SCStream(filter: filter, configuration: config, delegate: relay)
      try stream.addStreamOutput(relay, type: .screen, sampleHandlerQueue: queue)
      try await stream.startCapture()
      guard !Task.isCancelled, self.generation == activeGeneration else {
        try? await stream.stopCapture()
        return
      }
      self.relay = relay
      self.stream = stream
    } catch {
      // Transient capture errors (e.g. off-Space or closing window) fail gracefully
      // without interrupting Desktop Shell automation.
    }
  }

  private func makeConfiguration(windowFrame: CGRect) -> SCStreamConfiguration {
    let config = SCStreamConfiguration()
    let aspect = max(0.35, min(3.0, windowFrame.width / max(1, windowFrame.height)))
    let targetWidthPx = min(
      max(320, Int((desiredDisplaySize.width * backingScale).rounded())),
      Int((windowFrame.width * backingScale).rounded()))
    let clampedWidth = max(320, min(1440, targetWidthPx))
    let clampedHeight = max(200, min(1440, Int((Double(clampedWidth) / Double(aspect)).rounded())))
    config.width = clampedWidth
    config.height = clampedHeight
    config.pixelFormat = kCVPixelFormatType_32BGRA
    config.showsCursor = false
    config.scalesToFit = true
    config.capturesAudio = false
    config.queueDepth = 3
    config.minimumFrameInterval = CMTime(value: 1, timescale: 30)
    return config
  }
}
