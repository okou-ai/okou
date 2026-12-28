import Foundation
import OSLog
import Sentry

/// Fixed startup steps reported with a failed launch.
public enum DesktopStartupPhase: String, Sendable {
  case configuration
  case profile
  case instanceLock = "instance_lock"
  case updater
}

public enum DesktopTelemetry {
  @MainActor public private(set) static var hangs: DesktopHangDiagnostics?

  /// `tags` must contain only finite, non-identifying values; every event carries them.
  @MainActor public static func start(
    dsn: String?, version: String?, environment: String, cacheDirectory: URL,
    tags: [String: String] = [:], appActive: Bool = false
  ) {
    guard let dsn, !dsn.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
      Logger(subsystem: "ai.okou.desktop", category: "telemetry").error(
        "Desktop error reporting is disabled because the Sentry DSN is missing")
      return
    }
    let diagnostics = DesktopHangDiagnostics(appActive: appActive)
    SentrySDK.start { options in
      options.dsn = dsn
      options.releaseName = version.map { "okou-desktop@\($0)" }
      options.environment = environment
      options.cacheDirectoryPath = cacheDirectory.path
      options.maxAttachmentSize = 5 * 1024 * 1024
      options.sendDefaultPii = false
      options.tracesSampleRate = 0
      options.enableAutoPerformanceTracing = false
      options.enableAutoBreadcrumbTracking = false
      options.enableNetworkTracking = false
      options.enableNetworkBreadcrumbs = false
      options.beforeSend = { @Sendable event in
        // HostRuntime owns correlated failure/recovery episodes for these requests.
        // Do not emit another SDK HTTPClientError for every retry.
        if event.exceptions?.contains(where: { $0.type == "HTTPClientError" }) == true,
          event.request?.method == "POST", let value = event.request?.url,
          let url = URL(string: value)
        {
          let parts = url.path.split(separator: "/")
          if parts.count == 5, parts[0] == "api", parts[1] == "computer-use",
            parts[2] == "hosts", UUID(uuidString: String(parts[3])) != nil,
            parts[4] == "state"
          {
            return nil
          }
        }
        diagnostics.annotate(event)
        return event
      }
      options.enableUncaughtNSExceptionReporting = true
      options.appHangTimeoutInterval = DesktopHangDiagnostics.timeout
      options.initialScope = { @Sendable scope in
        scope.setTag(value: "desktop", key: "app")
        scope.setTag(value: "desktop-main", key: "component")
        for (key, value) in tags { scope.setTag(value: value, key: key) }
        return scope
      }
    }
    hangs = diagnostics
    diagnostics.start()
  }

  /// Reports a failed launch with its fixed phase and a finite failure code.
  public static func captureStartupFailure(_ error: Error, phase: DesktopStartupPhase) {
    // Startup error descriptions can contain local paths, provider responses, or account
    // information, so only the DesktopFailure code or the error domain and number are sent.
    let code = startupFailureCode(error)
    let event = Event(level: .error)
    event.message = SentryMessage(formatted: "Desktop startup failed (\(phase.rawValue): \(code))")
    event.fingerprint = ["desktop-startup"]
    event.tags = ["startupPhase": phase.rawValue, "startupFailureCode": code]
    SentrySDK.capture(event: event)
  }

  /// Reports a launch that found another live copy of Okou holding the profile lock. This is the
  /// single-instance guard working as intended, so it stays at info level.
  public static func captureStartupFoundRunningCopy(
    otherCopyVersion: String?, otherCopyReadOnlyVolume: Bool
  ) {
    let event = Event(level: .info)
    event.message = SentryMessage(formatted: "Desktop startup found another running copy")
    event.fingerprint = ["desktop-startup-running-copy"]
    var tags = [
      "startupPhase": DesktopStartupPhase.instanceLock.rawValue,
      "startupFailureCode": "already_running",
      "otherCopyReadOnlyVolume": String(otherCopyReadOnlyVolume),
    ]
    if let otherCopyVersion, DesktopVersion(otherCopyVersion) != nil {
      tags["otherCopyVersion"] = otherCopyVersion
    }
    event.tags = tags
    SentrySDK.capture(event: event)
  }

  static func startupFailureCode(_ error: Error) -> String {
    if let failure = error as? DesktopFailure { return failure.code }
    let error = error as NSError
    return "\(error.domain)#\(error.code)"
  }

  static func captureHostRequestEpisode(
    id: String, outcome: HostRequestDiagnostics.Outcome,
    reachedServer: Bool, level: SentryLevel = .info, context: [String: Any]
  ) {
    let event = Event(level: level)
    let key = "hostRequest"
    event.message = SentryMessage(formatted: "Desktop host state synchronization \(outcome.rawValue)")
    event.fingerprint = ["desktop-host-request", "state"]
    // "false" marks an episode whose failed attempts never got an HTTP response from the API.
    event.tags = [
      "\(key)Outcome": outcome.rawValue, "\(key)EpisodeId": id,
      "\(key)ReachedServer": String(reachedServer),
    ]
    var diagnostics = context
    diagnostics["method"] = "POST"
    diagnostics["pathTemplate"] = ApiRoutes.nodeV3State.path
    event.context = [key: diagnostics]
    SentrySDK.capture(event: event)
  }

  @MainActor public static func close() {
    hangs?.stop()
    hangs = nil
    SentrySDK.close()
  }
}
