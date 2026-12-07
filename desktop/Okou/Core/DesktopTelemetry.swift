import Foundation
import OSLog
import Sentry

public enum DesktopTelemetry {
  public static func start(
    dsn: String?, version: String?, environment: String, cacheDirectory: URL
  ) {
    guard let dsn, !dsn.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
      Logger(subsystem: "ai.okou.desktop", category: "telemetry").error(
        "Desktop error reporting is disabled because the Sentry DSN is missing")
      return
    }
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
      options.beforeSend = { event in
        // HostRuntime owns correlated failure/recovery episodes for these requests.
        // Do not emit another SDK HTTPClientError for every retry.
        if event.exceptions?.contains(where: { $0.type == "HTTPClientError" }) == true,
          event.request?.method == "POST", let value = event.request?.url,
          let url = URL(string: value)
        {
          let parts = url.path.split(separator: "/")
          if parts.count >= 5, parts[0] == "api", parts[1] == "computer-use",
            parts[2] == "hosts", UUID(uuidString: String(parts[3])) != nil,
            ["heartbeat", "state", "commands/wait"].contains(parts.dropFirst(4).joined(separator: "/"))
          {
            return nil
          }
        }
        return event
      }
      options.enableUncaughtNSExceptionReporting = true
      options.appHangTimeoutInterval = 5
      options.initialScope = { scope in
        scope.setTag(value: "desktop", key: "app")
        scope.setTag(value: "desktop-main", key: "component")
        return scope
      }
    }
  }

  public static func captureStartupFailure() {
    // Startup errors can contain local paths, provider responses, or account information.
    let event = Event(level: .error)
    event.message = SentryMessage(formatted: "Desktop startup failed")
    event.fingerprint = ["desktop-startup"]
    SentrySDK.capture(event: event)
  }

  static func captureHostRequestEpisode(
    request: HostRequestDiagnostics.Request, id: String, outcome: HostRequestDiagnostics.Outcome,
    reachedServer: Bool, level: SentryLevel = .info, context: [String: Any]
  ) {
    let event = Event(level: level)
    let key = request == .heartbeat ? "heartbeat" : "hostRequest"
    event.message = SentryMessage(formatted: "Desktop host \(request.label) \(outcome.rawValue)")
    event.fingerprint = request == .heartbeat ? ["desktop-host-heartbeat"] : ["desktop-host-request", request.rawValue]
    // "false" marks an episode whose failed attempts never got an HTTP response from the API.
    event.tags = [
      "\(key)Outcome": outcome.rawValue, "\(key)EpisodeId": id,
      "\(key)ReachedServer": String(reachedServer),
    ]
    var diagnostics = context
    diagnostics["method"] = "POST"
    diagnostics["pathTemplate"] = "/api/computer-use/hosts/:hostId/\(request.rawValue)"
    event.context = [key: diagnostics]
    SentrySDK.capture(event: event)
  }

  public static func close() { SentrySDK.close() }
}
