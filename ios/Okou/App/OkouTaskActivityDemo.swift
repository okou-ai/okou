#if DEBUG
  import ActivityKit
  import Foundation
  import OSLog

  /// `--live-activity-demo <scenario>` replaces any tasks Live Activity with sample content, so
  /// its Lock Screen and Dynamic Island layouts can be reviewed on a simulator without running
  /// real tasks. Scenarios: working, needs, queued, done, failed, stopped, stale, multi (one task
  /// waits on the user) and busy (several work, none waits). Its workspace never matches a
  /// signed-in one, so a tap opens the App without opening a chat. Debug builds only.
  enum OkouTaskActivityDemo {
    private static let log = Logger(subsystem: "ai.okou.ios", category: "LiveActivity")

    static var scenario: String? {
      let arguments = ProcessInfo.processInfo.arguments
      guard let flag = arguments.firstIndex(of: "--live-activity-demo") else { return nil }
      let next = arguments.index(after: flag)
      return next < arguments.endIndex ? arguments[next] : "working"
    }

    static func start(_ scenario: String) async {
      for activity in Activity<OkouTaskActivityAttributes>.activities {
        await activity.end(nil, dismissalPolicy: .immediate)
      }
      let now = Date.now
      // A stale demo was last updated eleven minutes ago. The system draws staleness only when
      // content arrives, so it is updated once with a stale date that has already passed.
      let isStale = scenario == "stale"
      let state = OkouTaskActivityAttributes.ContentState(
        tasks: tasks(scenario, now: now),
        updatedAt: isStale ? now.addingTimeInterval(-660) : now)
      do {
        let activity = try Activity.request(
          attributes: OkouTaskActivityAttributes(workspaceID: "live-activity-demo"),
          content: ActivityContent(state: state, staleDate: nil))
        if isStale {
          await activity.update(ActivityContent(state: state, staleDate: now))
        }
      } catch {
        let failure = error as NSError
        log.error(
          "event=live_activity.demo.request.failed error_domain=\(failure.domain, privacy: .public) error_code=\(failure.code)"
        )
      }
    }

    private typealias Item = OkouTaskActivityAttributes.Item

    private static func tasks(_ scenario: String, now: Date) -> [Item] {
      let report = Item(
        id: "demo-report", title: "Summarize the Q4 pipeline", emoji: "📊", state: .working,
        startedAt: now.addingTimeInterval(-252), endedAt: nil,
        detail: "Pulling open opportunities from Salesforce")
      let reply = Item(
        id: "demo-mail", title: "Reply to Acme's pricing question", emoji: "✉️",
        state: .needsYou, startedAt: now.addingTimeInterval(-610), endedAt: nil,
        detail: "Allow Okou to send this reply from Gmail?")
      let triage = Item(
        id: "demo-tests", title: "Triage the failing CI on main", emoji: "🛠️", state: .working,
        startedAt: now.addingTimeInterval(-48), endedAt: nil,
        detail: "Reading logs from 4 failed jobs")
      let brief = Item(
        id: "demo-brief", title: "Draft the launch brief", emoji: "📝", state: .queued,
        startedAt: now.addingTimeInterval(-20), endedAt: nil,
        detail: "Starts when the pipeline summary finishes")
      switch scenario {
      case "needs":
        return [reply]
      case "queued":
        return [brief]
      case "done":
        return [
          Item(
            id: report.id, title: report.title, emoji: report.emoji, state: .finished,
            startedAt: now.addingTimeInterval(-728), endedAt: now,
            detail: "Summary ready, with 3 charts in Google Drive")
        ]
      case "failed":
        return [
          Item(
            id: report.id, title: report.title, emoji: report.emoji, state: .failed,
            startedAt: now.addingTimeInterval(-310), endedAt: now,
            detail: "Salesforce sign-in expired. Reconnect to try again.")
        ]
      case "stopped":
        return [
          Item(
            id: triage.id, title: triage.title, emoji: triage.emoji, state: .stopped,
            startedAt: now.addingTimeInterval(-140), endedAt: now,
            detail: "After reading 2 of 4 job logs")
        ]
      case "multi":
        return [report, reply, triage, brief]
      case "busy":
        return [report, triage, brief]
      default:
        return [report]
      }
    }
  }
#endif
