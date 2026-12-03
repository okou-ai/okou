import ActivityKit
import ChatData
import Foundation
import OSLog

/// Adapts ActivityKit for the tasks Live Activity. A chat sent from this phone starts the activity,
/// or joins the one already running for the workspace, and the activity's push token goes to the
/// API with the chats it follows. From then on the API updates and ends the activity with pushes.
@MainActor
final class LiveActivityService {
  /// Where the API is reached for one signed-in workspace.
  struct Context {
    let client: APIClient
    let workspaceID: String
    let installationID: String
    let environment: String
  }

  /// The API keeps every chat an activity followed; this process names the ones it sent.
  private var followed: [String: [String]] = [:]
  private var observers: [String: [Task<Void, Never>]] = [:]
  private let log = Logger(subsystem: "ai.okou.ios", category: "LiveActivity")

  /// Follows a chat that was just sent from this phone.
  func follow(threadID: String, title: (emoji: String?, text: String), context: Context) {
    guard ActivityAuthorizationInfo().areActivitiesEnabled else { return }
    let activities = Activity<OkouTaskActivityAttributes>.activities
    let activity: Activity<OkouTaskActivityAttributes>
    if let running = activities.first(where: {
      $0.activityState == .active && $0.attributes.workspaceID == context.workspaceID
    }) {
      activity = running
    } else {
      // One activity at a time: an earlier workspace's, or an ended one still on screen, goes.
      let replaced = activities.map(\.id)
      Task { await Self.end(replaced) }
      let now = Date.now
      let task = OkouTaskActivityAttributes.Item(
        id: threadID, title: title.text, emoji: title.emoji, state: .working, startedAt: now,
        endedAt: nil, detail: nil)
      do {
        activity = try Activity.request(
          attributes: OkouTaskActivityAttributes(workspaceID: context.workspaceID),
          content: ActivityContent(
            state: .init(tasks: [task], updatedAt: now),
            // Without the API's first update the activity soon reads as out of date.
            staleDate: now.addingTimeInterval(5 * 60)),
          pushType: .token)
      } catch {
        let failure = error as NSError
        log.error(
          "event=live_activity.request.failed error_domain=\(failure.domain, privacy: .public) error_code=\(failure.code)"
        )
        return
      }
    }
    var threads = followed[activity.id] ?? []
    threads.removeAll { $0 == threadID }
    threads.append(threadID)
    followed = [activity.id: threads]
    observe(activity, context: context)
    if let token = activity.pushToken {
      let id = activity.id
      Task { await register(id, token: token, context: context) }
    }
  }

  /// Ends every activity now: on sign-out, or when the user turns Live Activities off.
  func endAll(context: Context?) async {
    for task in observers.values.joined() { task.cancel() }
    observers = [:]
    followed = [:]
    let ids = Activity<OkouTaskActivityAttributes>.activities.map(\.id)
    await Self.end(ids)
    guard let context else { return }
    for id in ids { await unregister(id, context: context) }
  }

  nonisolated private static func end(_ ids: [String]) async {
    let activities = Activity<OkouTaskActivityAttributes>.activities
    for activity in activities where ids.contains(activity.id) {
      await activity.end(nil, dismissalPolicy: .immediate)
    }
  }

  /// Sends every new push token, and tells the API once the activity is gone.
  private func observe(_ activity: Activity<OkouTaskActivityAttributes>, context: Context) {
    let id = activity.id
    guard observers[id] == nil else { return }
    let tokens = Task { [weak self] in
      for await token in activity.pushTokenUpdates {
        await self?.register(id, token: token, context: context)
      }
    }
    let states = Task { [weak self] in
      for await state in activity.activityStateUpdates
      where state == .ended || state == .dismissed {
        await self?.unregister(id, context: context)
        break
      }
    }
    observers[id] = [tokens, states]
  }

  private struct Registration: Encodable {
    let installationId: String
    let activityId: String
    let pushToken: String
    let environment: String
    let threadIds: [String]
  }

  private struct Unregistration: Encodable {
    let installationId: String
    let activityId: String
  }

  private func register(_ activityID: String, token: Data, context: Context) async {
    guard let threads = followed[activityID], !threads.isEmpty else { return }
    let body = Registration(
      installationId: context.installationID, activityId: activityID,
      pushToken: token.map { String(format: "%02x", $0) }.joined(),
      environment: context.environment, threadIds: Array(threads.suffix(20)))
    do {
      _ = try await context.client.data(
        "/api/ios-live-activities", method: "POST", body: JSONEncoder().encode(body))
    } catch {
      let status = (error as? APIClientError)?.statusCode
      log.error(
        "event=live_activity.register.failed status=\(status ?? 0) error=\(error.localizedDescription, privacy: .private)"
      )
      // An API without Live Activities, or with them off, never updates this one.
      if status == 403 || status == 404 { await Self.end([activityID]) }
    }
  }

  private func unregister(_ activityID: String, context: Context) async {
    followed[activityID] = nil
    let body = Unregistration(installationId: context.installationID, activityId: activityID)
    do {
      _ = try await context.client.data(
        "/api/ios-live-activities", method: "DELETE", body: JSONEncoder().encode(body))
    } catch {
      log.info(
        "event=live_activity.end.failed error=\(error.localizedDescription, privacy: .private)")
    }
    // The state observer may be the caller, so its request finishes first.
    for task in observers.removeValue(forKey: activityID) ?? [] { task.cancel() }
  }
}
