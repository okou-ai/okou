import ChatData
import ClerkKit
import Foundation
import OSLog

@MainActor
final class NotificationExtensionSession {
  private let authentication: ExtensionAuthentication
  let apiURL: URL
  let version: String
  let directory: URL
  let session: URLSession

  init(clerk: Clerk, apiURL: URL, version: String, directory: URL, session: URLSession = .shared) {
    authentication = ExtensionAuthentication(clerk: clerk)
    self.apiURL = apiURL
    self.version = version
    self.directory = directory
    self.session = session
  }

  static func live() -> NotificationExtensionSession? {
    let bundle = Bundle.main
    guard let directory = PushConfiguration.directory(),
      let key = bundle.object(forInfoDictionaryKey: "ClerkPublishableKey") as? String,
      key.hasPrefix("pk_live_") || key.hasPrefix("pk_test_"),
      let api = bundle.object(forInfoDictionaryKey: "APIBaseURL") as? String,
      let apiURL = URL(string: api), apiURL.scheme == "https",
      let version = bundle.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String
    else { return nil }
    let clerk = Clerk.configure(
      publishableKey: key,
      options: .init(telemetryEnabled: false, keychainConfig: PushConfiguration.keychain()))
    return NotificationExtensionSession(
      clerk: clerk, apiURL: apiURL, version: version, directory: directory)
  }

  func synchronize(_ destination: NotificationDestination) async throws {
    let scope = try await authentication.authenticate()
    guard scope.userID == destination.userId, scope.workspaceID == destination.workspaceId
    else { throw ExtensionAuthentication.SessionError.unavailable }
    let client = APIClient(
      baseURL: apiURL, clientVersion: version, session: session,
      distribution: { await InstallationDistribution.shared.current() },
      bearerToken: { [authentication] in try await authentication.token(for: scope) }
    )
    let cache = ChatCache(
      scope: ChatCacheScope(
        apiBaseURL: apiURL,
        userID: destination.userId, workspaceID: destination.workspaceId), directory: directory)
    let sync = ChatSync(client: client, cache: cache)
    do {
      try await sync.prefetchNotification(threadID: destination.threadId, tailOnly: true)
      try Task.checkCancellation()
      await cache.close()
    } catch {
      await cache.close()
      Logger(subsystem: "ai.okou.ios", category: "NotificationExtension")
        .error(
          "event=notifications.prefetch.failed notification_id=\(destination.notificationId, privacy: .private) error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code) error=\(error.localizedDescription, privacy: .private)"
        )
      throw error
    }
  }

}
