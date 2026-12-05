import Foundation
#if DEBUG || STAGING
  import OSLog
  import QuartzCore
#endif

/// Low-overhead performance tracing facade; compiles to no-ops in Release builds.
enum PerfTrace {
  #if DEBUG || STAGING
    typealias Token = StagingPerfProbe.SpanToken
  #else
    struct Token: Sendable {}
  #endif

  @MainActor
  static func startIfEnabled() {
    #if DEBUG || STAGING
      StagingPerfProbe.shared.startIfEnabled()
    #endif
  }

  @MainActor
  static func setPhase(_ phase: String) {
    #if DEBUG || STAGING
      StagingPerfProbe.shared.setPhase(phase)
    #endif
  }

  @MainActor
  static func beginThreadSwitch() {
    #if DEBUG || STAGING
      StagingPerfProbe.shared.beginThreadSwitch()
    #endif
  }

  @MainActor
  static func begin(_ name: String) -> Token? {
    #if DEBUG || STAGING
      return StagingPerfProbe.shared.beginSpan(name)
    #else
      return nil
    #endif
  }

  @MainActor
  static func end(_ token: Token?, count: Int = 0) {
    #if DEBUG || STAGING
      StagingPerfProbe.shared.endSpan(token, extraCount: count)
    #endif
  }

  @MainActor
  static func finishSnapshot(_ token: Token?, rowCount: Int) {
    #if DEBUG || STAGING
      StagingPerfProbe.shared.endSpan(token, extraCount: rowCount)
      StagingPerfProbe.shared.endThreadSwitch(rowCount: rowCount)
      StagingPerfProbe.shared.logApply(rowCount: rowCount)
    #endif
  }

  @MainActor
  static func finishNavigation(_ token: Token?, phase: String) {
    #if DEBUG || STAGING
      StagingPerfProbe.shared.endSpan(token)
      StagingPerfProbe.shared.setPhase(phase)
      StagingPerfProbe.shared.emitSummary(reason: "nav_\(phase)")
    #endif
  }

  static func measure<T>(_ name: String, count: Int = 0, _ body: () -> T) -> T {
    #if DEBUG || STAGING
      let start = CFAbsoluteTimeGetCurrent()
      let result = body()
      StagingPerfProbe.recordIfMainThread(name, startAbsoluteTime: start, extraCount: count)
      return result
    #else
      return body()
    #endif
  }

  /// Measurement-only: logs `event=perf.<message>` with the current switch index.
  @MainActor
  static func note(_ message: @autoclosure () -> String) {
    #if DEBUG || STAGING
      StagingPerfProbe.shared.note(message())
    #endif
  }
}

#if DEBUG || STAGING
  /// Opt-in frame-pacing, main-thread RunLoop blocking, and hot-path span probe for QA builds.
  @MainActor
  final class StagingPerfProbe: NSObject {
    static let shared = StagingPerfProbe()

    struct SpanToken: Sendable {
      let name: String
      let startTime: CFTimeInterval
      let signpostID: OSSignpostID
      let signpostState: OSSignpostIntervalState
    }

    private struct SpanStats {
      var calls = 0
      var totalMs = 0.0
      var maxMs = 0.0
      var over8Ms = 0
      var over16Ms = 0
      var lastCount = 0
    }

    private struct SwitchWindow {
      let startTime: CFTimeInterval
      let startFrames: Int
      let startOver8: Int
      let startOver16: Int
      let startHitchMs: Double
      let startTbt8Ms: Double
      let startTbt16Ms: Double
      let startBlocks16: Int
      var maxBlockMs = 0.0
      var maxFrameMs = 0.0
    }

    private let log = Logger(subsystem: "ai.okou.ios", category: "Performance")
    private let signposter = OSSignposter(subsystem: "ai.okou.ios", category: "Performance")
    private var enabled = false
    private var displayLink: CADisplayLink?
    private var runLoopObserver: CFRunLoopObserver?
    private var startedAt: CFTimeInterval = 0
    private var lastReportAt: CFTimeInterval = 0
    private var lastFrameTimestamp: CFTimeInterval?
    private var lastExpectedMs = 8.33
    private var activePhase = "launch"
    private var activeTurnStart: CFTimeInterval?
    private var switchWindow: SwitchWindow?
    /// Measurement-only: stays open after the first apply so later applies can be timed.
    private var openWindow: SwitchWindow?
    private var switchIndex = 0
    private var frameCount = 0
    private var hitchCount = 0
    private var over8MsFrames = 0
    private var over16MsFrames = 0
    private var over33MsFrames = 0
    private var over100MsFrames = 0
    private var hitchMsTotal = 0.0
    private var maxFrameMs = 0.0
    private var recentFrameMs: [Double] = []
    private var turnCount = 0
    private var block8Ms = 0
    private var block16Ms = 0
    private var block50Ms = 0
    private var block100Ms = 0
    private var tbt8Ms = 0.0
    private var tbt16Ms = 0.0
    private var maxBlockMs = 0.0
    private var spans: [String: SpanStats] = [:]

    func startIfEnabled(
      environment: [String: String] = ProcessInfo.processInfo.environment
    ) {
      guard !enabled, environment["OKOU_PERF_PROBE"] == "1" else { return }
      enabled = true
      let now = CACurrentMediaTime()
      startedAt = now
      lastReportAt = now
      installDisplayLink()
      installRunLoopObserver()
      log.notice("event=perf.probe.started")
    }

    func setPhase(_ phase: String) {
      guard enabled else { return }
      activePhase = phase
    }

    func beginThreadSwitch() {
      guard enabled else { return }
      switchIndex += 1
      switchWindow = SwitchWindow(
        startTime: CACurrentMediaTime(),
        startFrames: frameCount,
        startOver8: over8MsFrames,
        startOver16: over16MsFrames,
        startHitchMs: hitchMsTotal,
        startTbt8Ms: tbt8Ms,
        startTbt16Ms: tbt16Ms,
        startBlocks16: block16Ms
      )
      openWindow = switchWindow
      activePhase = "thread_switch"
    }

    /// Measurement-only: logs one detail line, timed from the last thread switch start.
    func note(_ message: String) {
      guard enabled else { return }
      let now = CACurrentMediaTime()
      let sinceMs = openWindow.map { (now - $0.startTime) * 1000.0 } ?? -1
      let tMs = (now - startedAt) * 1000.0
      log.notice(
        "event=perf.\(message, privacy: .public) idx=\(self.switchIndex, privacy: .public) since_switch_ms=\(Self.fmt(sinceMs), privacy: .public) t_ms=\(Self.fmt(tMs), privacy: .public)"
      )
    }

    /// Measurement-only: logs every snapshot apply since the last thread switch began.
    func logApply(rowCount: Int) {
      guard enabled, let window = openWindow else { return }
      let sinceMs = (CACurrentMediaTime() - window.startTime) * 1000.0
      let frames = frameCount - window.startFrames
      let over16 = over16MsFrames - window.startOver16
      let hitchMs = hitchMsTotal - window.startHitchMs
      let blocks16 = block16Ms - window.startBlocks16
      let tbt16 = tbt16Ms - window.startTbt16Ms
      log.notice(
        "event=perf.apply idx=\(self.switchIndex, privacy: .public) rows=\(rowCount, privacy: .public) since_switch_ms=\(Self.fmt(sinceMs), privacy: .public) frames=\(frames, privacy: .public) over16=\(over16, privacy: .public) hitch_ms=\(Self.fmt(hitchMs), privacy: .public) blocks16=\(blocks16, privacy: .public) tbt16_ms=\(Self.fmt(tbt16), privacy: .public) max_block_ms=\(Self.fmt(window.maxBlockMs), privacy: .public) max_frame_ms=\(Self.fmt(window.maxFrameMs), privacy: .public)"
      )
    }

    func endThreadSwitch(rowCount: Int) {
      guard enabled, let window = switchWindow else { return }
      switchWindow = nil
      let durationMs = (CACurrentMediaTime() - window.startTime) * 1000.0
      recordSpan("thread.switch", durationMs: durationMs, extraCount: rowCount)
      let frames = frameCount - window.startFrames
      let over8 = over8MsFrames - window.startOver8
      let over16 = over16MsFrames - window.startOver16
      let hitchMs = hitchMsTotal - window.startHitchMs
      let dTbt8 = tbt8Ms - window.startTbt8Ms
      let dTbt16 = tbt16Ms - window.startTbt16Ms
      let dBlocks16 = block16Ms - window.startBlocks16
      log.notice(
        "event=perf.thread_switch idx=\(self.switchIndex, privacy: .public) duration_ms=\(Self.fmt(durationMs), privacy: .public) rows=\(rowCount, privacy: .public) frames=\(frames, privacy: .public) over8=\(over8, privacy: .public) over16=\(over16, privacy: .public) max_frame_ms=\(Self.fmt(window.maxFrameMs), privacy: .public) hitch_ms=\(Self.fmt(hitchMs), privacy: .public) blocks16=\(dBlocks16, privacy: .public) tbt8_ms=\(Self.fmt(dTbt8), privacy: .public) tbt16_ms=\(Self.fmt(dTbt16), privacy: .public) max_block_ms=\(Self.fmt(window.maxBlockMs), privacy: .public)"
      )
      activePhase = "chat_detail"
      emitSummary(reason: "thread_switch")
    }

    func beginSpan(_ name: String) -> SpanToken? {
      guard enabled else { return nil }
      let signpostID = signposter.makeSignpostID()
      let state = signposter.beginInterval("PerfSpan", id: signpostID, "\(name, privacy: .public)")
      return SpanToken(
        name: name,
        startTime: CACurrentMediaTime(),
        signpostID: signpostID,
        signpostState: state
      )
    }

    func endSpan(_ token: SpanToken?, extraCount: Int = 0) {
      guard enabled, let token else { return }
      signposter.endInterval("PerfSpan", token.signpostState)
      let durationMs = (CACurrentMediaTime() - token.startTime) * 1000.0
      recordSpan(token.name, durationMs: durationMs, extraCount: extraCount)
    }

    func recordSpan(_ name: String, durationMs: Double, extraCount: Int = 0) {
      guard enabled else { return }
      var stat = spans[name] ?? SpanStats()
      stat.calls += 1
      stat.totalMs += durationMs
      if durationMs > stat.maxMs { stat.maxMs = durationMs }
      if durationMs >= 8.33 { stat.over8Ms += 1 }
      if durationMs >= 16.67 { stat.over16Ms += 1 }
      stat.lastCount = extraCount
      spans[name] = stat
      if durationMs >= 8.33 {
        log.notice(
          "event=perf.span name=\(name, privacy: .public) duration_ms=\(Self.fmt(durationMs), privacy: .public) count=\(extraCount, privacy: .public) phase=\(self.activePhase, privacy: .public)"
        )
      }
    }

    nonisolated static func recordIfMainThread(
      _ name: String,
      startAbsoluteTime: CFAbsoluteTime,
      extraCount: Int = 0
    ) {
      guard Thread.isMainThread else { return }
      let durationMs = (CFAbsoluteTimeGetCurrent() - startAbsoluteTime) * 1000.0
      MainActor.assumeIsolated {
        StagingPerfProbe.shared.recordSpan(name, durationMs: durationMs, extraCount: extraCount)
      }
    }

    func emitSummary(reason: String = "periodic") {
      guard enabled else { return }
      let now = CACurrentMediaTime()
      lastReportAt = now
      let elapsed = max(0.001, now - startedAt)
      let hitchRatio = hitchMsTotal / elapsed
      let sorted = recentFrameMs.sorted()
      let p50 = percentile(sorted, 0.50)
      let p90 = percentile(sorted, 0.90)
      let p95 = percentile(sorted, 0.95)
      let p99 = percentile(sorted, 0.99)
      let avgFps = Double(frameCount) / elapsed
      log.notice(
        "event=perf.summary reason=\(reason, privacy: .public) phase=\(self.activePhase, privacy: .public) elapsed_s=\(Self.fmt1(elapsed), privacy: .public) frames=\(self.frameCount, privacy: .public) expected_ms=\(Self.fmt(self.lastExpectedMs), privacy: .public) fps=\(Self.fmt1(avgFps), privacy: .public) p50_ms=\(Self.fmt(p50), privacy: .public) p90_ms=\(Self.fmt(p90), privacy: .public) p95_ms=\(Self.fmt(p95), privacy: .public) p99_ms=\(Self.fmt(p99), privacy: .public) max_frame_ms=\(Self.fmt(self.maxFrameMs), privacy: .public) over8=\(self.over8MsFrames, privacy: .public) over16=\(self.over16MsFrames, privacy: .public) over33=\(self.over33MsFrames, privacy: .public) over100=\(self.over100MsFrames, privacy: .public) hitches=\(self.hitchCount, privacy: .public) hitch_ms=\(Self.fmt1(self.hitchMsTotal), privacy: .public) hitch_ratio=\(Self.fmt(hitchRatio), privacy: .public)"
      )
      log.notice(
        "event=perf.blocks reason=\(reason, privacy: .public) turns=\(self.turnCount, privacy: .public) b8=\(self.block8Ms, privacy: .public) b16=\(self.block16Ms, privacy: .public) b50=\(self.block50Ms, privacy: .public) b100=\(self.block100Ms, privacy: .public) tbt8_ms=\(Self.fmt1(self.tbt8Ms), privacy: .public) tbt16_ms=\(Self.fmt1(self.tbt16Ms), privacy: .public) max_block_ms=\(Self.fmt(self.maxBlockMs), privacy: .public)"
      )
      for name in spans.keys.sorted() {
        guard let stat = spans[name], stat.calls > 0 else { continue }
        let avg = stat.totalMs / Double(stat.calls)
        log.notice(
          "event=perf.span_summary name=\(name, privacy: .public) calls=\(stat.calls, privacy: .public) total_ms=\(Self.fmt1(stat.totalMs), privacy: .public) avg_ms=\(Self.fmt(avg), privacy: .public) max_ms=\(Self.fmt(stat.maxMs), privacy: .public) over8=\(stat.over8Ms, privacy: .public) over16=\(stat.over16Ms, privacy: .public) last_count=\(stat.lastCount, privacy: .public)"
        )
      }
    }

    private func installDisplayLink() {
      let link = CADisplayLink(target: self, selector: #selector(handleFrame(_:)))
      link.add(to: .main, forMode: .common)
      displayLink = link
    }

    private func installRunLoopObserver() {
      let activities: CFRunLoopActivity = [.beforeSources, .afterWaiting, .beforeWaiting]
      let observer = CFRunLoopObserverCreateWithHandler(
        kCFAllocatorDefault,
        activities.rawValue,
        true,
        0
      ) { _, activity in
        MainActor.assumeIsolated {
          StagingPerfProbe.shared.handleRunLoopActivity(activity)
        }
      }
      if let observer {
        CFRunLoopAddObserver(CFRunLoopGetMain(), observer, .commonModes)
        runLoopObserver = observer
      }
    }

    private func handleRunLoopActivity(_ activity: CFRunLoopActivity) {
      let now = CACurrentMediaTime()
      if activity.contains(.beforeSources) || activity.contains(.afterWaiting) {
        if activeTurnStart == nil { activeTurnStart = now }
      } else if activity.contains(.beforeWaiting), let start = activeTurnStart {
        activeTurnStart = nil
        recordRunLoopTurn((now - start) * 1000.0)
      }
    }

    private func recordRunLoopTurn(_ durationMs: Double) {
      turnCount += 1
      if durationMs > maxBlockMs { maxBlockMs = durationMs }
      if var window = switchWindow, durationMs > window.maxBlockMs {
        window.maxBlockMs = durationMs
        switchWindow = window
      }
      if var window = openWindow, durationMs > window.maxBlockMs {
        window.maxBlockMs = durationMs
        openWindow = window
      }
      if durationMs >= 8.33 {
        block8Ms += 1
        tbt8Ms += durationMs - 8.33
      }
      if durationMs >= 16.67 {
        block16Ms += 1
        tbt16Ms += durationMs - 16.67
        if durationMs >= 50.0 { block50Ms += 1 }
        if durationMs >= 100.0 { block100Ms += 1 }
        let tMs = (CACurrentMediaTime() - startedAt) * 1000.0
        log.notice(
          "event=perf.main_block phase=\(self.activePhase, privacy: .public) duration_ms=\(Self.fmt(durationMs), privacy: .public) t_ms=\(Self.fmt(tMs), privacy: .public)"
        )
      }
    }

    @objc private func handleFrame(_ link: CADisplayLink) {
      let now = link.timestamp
      let expectedMs = max(1.0, (link.targetTimestamp - now) * 1000.0)
      lastExpectedMs = expectedMs
      if let previous = lastFrameTimestamp {
        recordFrameDelta((now - previous) * 1000.0, expectedMs: expectedMs)
      }
      lastFrameTimestamp = now
      if CACurrentMediaTime() - lastReportAt >= 2.0 {
        emitSummary(reason: "periodic")
      }
    }

    private func recordFrameDelta(_ deltaMs: Double, expectedMs: Double) {
      guard deltaMs > 0 && deltaMs < 2000.0 else { return }
      frameCount += 1
      if deltaMs > maxFrameMs { maxFrameMs = deltaMs }
      if var window = switchWindow, deltaMs > window.maxFrameMs {
        window.maxFrameMs = deltaMs
        switchWindow = window
      }
      if var window = openWindow, deltaMs > window.maxFrameMs {
        window.maxFrameMs = deltaMs
        openWindow = window
      }
      if deltaMs > 8.8 { over8MsFrames += 1 }
      if deltaMs > 17.5 { over16MsFrames += 1 }
      if deltaMs > 34.0 { over33MsFrames += 1 }
      if deltaMs > 100.0 { over100MsFrames += 1 }
      if deltaMs > expectedMs * 1.5 {
        hitchCount += 1
        hitchMsTotal += deltaMs - expectedMs
      }
      if recentFrameMs.count >= 2000 { recentFrameMs.removeFirst(500) }
      recentFrameMs.append(deltaMs)
    }

    private func percentile(_ sorted: [Double], _ ratio: Double) -> Double {
      guard !sorted.isEmpty else { return 0.0 }
      let index = min(sorted.count - 1, max(0, Int(Double(sorted.count - 1) * ratio)))
      return sorted[index]
    }

    private static func fmt(_ value: Double) -> String {
      String(format: "%.2f", value)
    }

    private static func fmt1(_ value: Double) -> String {
      String(format: "%.1f", value)
    }
  }

  /// Measurement-only: splits one hosted row measurement into mounting, frame waits and
  /// sizing, per pass and in total.
  @MainActor
  final class HostedMeasureProbe {
    private let id = String(UUID().uuidString.prefix(6))
    private let rows: Int
    private let start = CACurrentMediaTime()
    private var passes = 0
    private var maxLive = 0
    private var live = 0
    private var mounted = 0
    private var mountMs = 0.0
    private var waitMs = 0.0
    private var sizeMs = 0.0
    private var passStart = 0.0
    private var waitStart = 0.0
    private var sizeStart = 0.0

    init(rows: Int, label: String) {
      self.rows = rows
      PerfTrace.note("measure_begin m=\(id) rows=\(rows) label=\(label)")
    }

    func passStarted() { passStart = CACurrentMediaTime() }

    func waitStarted(live: Int, mounted: Int) {
      waitStart = CACurrentMediaTime()
      self.live = live
      self.mounted = mounted
      maxLive = max(maxLive, live)
    }

    func sizeStarted() { sizeStart = CACurrentMediaTime() }

    func passEnded(retired: Int, queued: Int) {
      let end = CACurrentMediaTime()
      let mount = (waitStart - passStart) * 1000
      let wait = (sizeStart - waitStart) * 1000
      let size = (end - sizeStart) * 1000
      passes += 1
      mountMs += mount
      waitMs += wait
      sizeMs += size
      PerfTrace.note(
        "measure_pass m=\(id) pass=\(passes) live=\(live) mounted=\(mounted) retired=\(retired) queued=\(queued) mount_ms=\(Self.ms(mount)) wait_ms=\(Self.ms(wait)) size_ms=\(Self.ms(size))"
      )
    }

    func finish(unsettled: Int, outcome: String) {
      let total = (CACurrentMediaTime() - start) * 1000
      PerfTrace.note(
        "measure_hosted m=\(id) rows=\(rows) passes=\(passes) max_live=\(maxLive) total_ms=\(Self.ms(total)) mount_ms=\(Self.ms(mountMs)) wait_ms=\(Self.ms(waitMs)) size_ms=\(Self.ms(sizeMs)) unsettled=\(unsettled) outcome=\(outcome)"
      )
    }

    private static func ms(_ value: Double) -> String { String(format: "%.2f", value) }
  }
#endif
