import OSLog
import QuartzCore
import UIKit

/// Measurement-only probe for a device A/B comparison. It is never merged.
/// Every line starts with OKPERF so device logs can be filtered after the session.
@MainActor
final class PerfProbe: NSObject {
  static let shared = PerfProbe()

  private let log = Logger(subsystem: "ai.okou.ios", category: "PerfProbe")
  private var link: CADisplayLink?
  private weak var scrollView: UIScrollView?
  private var openStart: CFTimeInterval?
  private var lastOpen: CFTimeInterval = 0
  private var lastTick: CFTimeInterval = 0
  private var inBurst = false
  private var burstStart: CFTimeInterval = 0
  private var frames = 0
  private var gaps33 = 0
  private var gaps50 = 0
  private var maxGap: Double = 0
  private var hitchTime: Double = 0
  private var burstAdopted = 0
  private var burstCold = 0
  private var burstOffscreen = 0
  private var totalAdopted = 0
  private var totalCold = 0

  func emit(_ message: String) {
    log.notice("OKPERF \(message, privacy: .public)")
  }

  private func sinceOpen() -> Int {
    lastOpen > 0 ? Int((CACurrentMediaTime() - lastOpen) * 1000) : -1
  }

  func markOpen() {
    let now = CACurrentMediaTime()
    openStart = now
    lastOpen = now
    totalAdopted = 0
    totalCold = 0
    emit("open-start")
  }

  func attach(_ scrollView: UIScrollView) {
    self.scrollView = scrollView
    emit("collection-load since=\(sinceOpen())")
    guard link == nil else { return }
    let link = CADisplayLink(target: self, selector: #selector(tick(_:)))
    link.preferredFrameRateRange = CAFrameRateRange(minimum: 60, maximum: 60, preferred: 60)
    link.add(to: .main, forMode: .common)
    self.link = link
  }

  func markPresented(rows: Int) {
    let first = openStart != nil
    openStart = nil
    emit(
      "rows-presented since=\(sinceOpen()) first=\(first ? 1 : 0) rows=\(rows)"
        + " adopted=\(totalAdopted) cold=\(totalCold)")
  }

  func measured(
    missing: Int, keyed: Int, diskHits: Int, offscreen: Int, settled: Bool, started: CFTimeInterval
  ) {
    burstOffscreen += offscreen
    let elapsed = Int((CACurrentMediaTime() - started) * 1000)
    emit(
      "prepare since=\(sinceOpen()) ms=\(elapsed) missing=\(missing) keyed=\(keyed)"
        + " diskHits=\(diskHits) offscreen=\(offscreen) settled=\(settled ? 1 : 0)")
  }

  func configured(adopted: Bool) {
    if adopted {
      burstAdopted += 1
      totalAdopted += 1
    } else {
      burstCold += 1
      totalCold += 1
    }
  }

  @objc private func tick(_ link: CADisplayLink) {
    let now = CACurrentMediaTime()
    defer { lastTick = now }
    let scrolling = scrollView.map { $0.isTracking || $0.isDragging || $0.isDecelerating } ?? false
    if scrolling, !inBurst {
      inBurst = true
      burstStart = now
      frames = 0
      gaps33 = 0
      gaps50 = 0
      maxGap = 0
      hitchTime = 0
      burstAdopted = 0
      burstCold = 0
      burstOffscreen = 0
      return
    }
    guard inBurst, lastTick > 0 else { return }
    let gap = (now - lastTick) * 1000
    frames += 1
    if gap > 33.33 { gaps33 += 1 }
    if gap > 50 { gaps50 += 1 }
    if gap > 25 { hitchTime += gap - 16.67 }
    maxGap = max(maxGap, gap)
    guard !scrolling else { return }
    inBurst = false
    let duration = Int((now - burstStart) * 1000)
    emit(
      "scroll ms=\(duration) frames=\(frames) gaps33=\(gaps33) gaps50=\(gaps50)"
        + " maxGap=\(Int(maxGap)) hitchMs=\(Int(hitchTime)) adopted=\(burstAdopted)"
        + " cold=\(burstCold) offscreen=\(burstOffscreen)")
  }
}
