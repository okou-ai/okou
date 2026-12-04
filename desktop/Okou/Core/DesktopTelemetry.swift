import Foundation
import OSLog
import Sentry

public enum DesktopTelemetry {
  struct HelperTimeout {
    let operation: String
    let intent: NativeProcess.RequestIntent
    let budget: TimeInterval
    let elapsed: TimeInterval
    let awakeElapsed: TimeInterval
    // Locate a stall: never handed to the helper, never answered, or answered
    // but not processed in time. Byte counts start when the request was created.
    let requestWritten: Bool
    let stdoutBytes: Int
    let stdoutBytesProcessed: Int
  }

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

  static func captureHelperFailure(
    _ reason: NativeHelperFailure, purpose: NativeProcess.Purpose, generation: Int,
    pendingRequests: Int, stderrBytes: Int,
    responseBytes: Int? = nil, termination: NativeHelperTermination? = nil,
    attachments: NativeHelperDiagnostics? = nil, timeout: HelperTimeout? = nil,
    interruption: DesktopFailure.Interruption? = nil, duringAppTermination: Bool = false
  ) {
    let suspendedPermissionCheck =
      interruption == .suspendedPermissionRefresh || interruption == .suspendedCommandPreflight
    // macOS can signal the helper while Desktop is still draining its host on quit.
    // That SIGTERM is session teardown, not a helper crash; other exits stay errors.
    let terminatedWithApp =
      duringAppTermination && reason == .unexpectedExit
      && termination?.reason == "uncaught_signal" && termination?.status == SIGTERM
    let event = Event(level: (suspendedPermissionCheck || terminatedWithApp) ? .info : .error)
    event.message = SentryMessage(
      formatted: suspendedPermissionCheck
        ? "Native permission check expired during system suspension"
        : terminatedWithApp
          ? "Native helper received SIGTERM while Desktop was quitting"
          : "Native helper failure: \(reason.rawValue)")
    event.fingerprint = [
      "desktop-native-helper",
      suspendedPermissionCheck
        ? "permission-check-system-suspension"
        : terminatedWithApp ? "helper-sigterm-during-app-termination" : reason.rawValue,
    ]
    event.tags = ["nativeHelperFailure": reason.rawValue]
    var diagnostics: [String: Any] = [
      "purpose": purpose.rawValue, "generation": generation,
      "pendingRequests": pendingRequests, "stderrBytes": stderrBytes,
      "stderrSaturated": stderrBytes == 65_536, "duringAppTermination": duringAppTermination,
    ]
    if let responseBytes { diagnostics["responseBytes"] = responseBytes }
    if let termination {
      diagnostics["exitStatus"] = termination.status
      diagnostics["terminationReason"] = termination.reason
    }
    if let timeout {
      diagnostics["operation"] = timeout.operation
      diagnostics["requestIntent"] = timeout.intent.rawValue
      if suspendedPermissionCheck { diagnostics["outcome"] = "expired_during_system_suspension" }
      diagnostics["timeoutMs"] = timeout.budget * 1000
      diagnostics["elapsedMs"] = timeout.elapsed * 1000
      diagnostics["awakeElapsedMs"] = timeout.awakeElapsed * 1000
      diagnostics["systemSuspendedMs"] = max(0, timeout.elapsed * 1000 - timeout.awakeElapsed * 1000)
      diagnostics["requestWritten"] = timeout.requestWritten
      diagnostics["stdoutBytesSinceRequest"] = timeout.stdoutBytes
      diagnostics["stdoutBytesProcessedSinceRequest"] = timeout.stdoutBytesProcessed
    }
    if reason == .invalidJSON || reason == .missingRequestID {
      diagnostics["diagnosticAttachments"] = attachments == nil ? "rate_limited" : "included"
    }
    event.context = ["nativeHelper": diagnostics]
    SentrySDK.capture(event: event) { scope in
      if let attachments {
        scope.addAttachment(
          Attachment(data: attachments.response, filename: "native-helper-response.bin"))
        scope.addAttachment(
          Attachment(
            data: attachments.details, filename: "native-helper-diagnostics.txt",
            contentType: "text/plain"))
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

enum NativeHelperFailure: String {
  case launch = "launch_failed"
  case write = "write_failed"
  case invalidJSON = "invalid_json"
  case missingRequestID = "missing_request_id"
  case responseLimit = "response_limit"
  case timeout
  case permissionCheckUnresponsive = "permission_check_unresponsive"
  case unexpectedExit = "unexpected_exit"
}
