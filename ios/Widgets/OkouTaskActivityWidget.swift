import ActivityKit
import SwiftUI
import WidgetKit

/// The tasks Live Activity. Okou's avatar carries the state wherever the system shows it, and
/// open-ended work shows a running clock rather than a progress bar.
///
/// The expanded Island is the compact one enlarged, as Apple's guidance and the call-style
/// activities have it: the avatar and the task's one or two actions level with the camera, the
/// task and its status in two lines below. Lists of tasks belong to the Lock Screen, which has
/// the room for them.
struct OkouTaskActivityWidget: Widget {
  var body: some WidgetConfiguration {
    ActivityConfiguration(for: OkouTaskActivityAttributes.self) { context in
      OkouTaskLockScreen(
        state: context.state, isStale: context.isStale,
        workspaceID: context.attributes.workspaceID
      )
      .widgetURL(OkouTaskActivityLink.lead(context))
      // The Lock Screen draws Live Activities dark; Okou's card keeps its warm light ground.
      .environment(\.colorScheme, .light)
      .activityBackgroundTint(OkouColor.brandOffWhite)
      .activitySystemActionForegroundColor(OkouColor.brandCharcoal)
    } dynamicIsland: { context in
      let state = context.state
      let lead = state.lead
      let isStale = context.isStale
      return DynamicIsland {
        DynamicIslandExpandedRegion(.leading) {
          if let lead {
            OkouTaskAvatar(state: lead.state, size: 40, isStale: isStale)
              .overlay(alignment: .topTrailing) {
                OkouTaskCountBadge(state: state, isStale: isStale, size: 11)
              }
              .padding(.leading, 4)
          }
        }
        DynamicIslandExpandedRegion(.trailing) {
          if let lead {
            OkouTaskActions(
              item: lead, isStale: isStale, workspaceID: context.attributes.workspaceID
            )
            .padding(.trailing, 4)
          }
        }
        DynamicIslandExpandedRegion(.bottom) {
          if let lead {
            VStack(alignment: .leading, spacing: 2) {
              OkouTaskHeadline(item: lead, isStale: isStale, size: 15)
              OkouTaskStatusLine(
                item: lead, updatedAt: state.updatedAt, isStale: isStale, size: 13)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 4)
          }
        }
      } compactLeading: {
        OkouTaskAvatar(state: lead?.state, size: 24, isStale: isStale)
      } compactTrailing: {
        OkouTaskCompactStatus(state: state, isStale: isStale)
      } minimal: {
        OkouTaskAvatar(state: lead?.state, size: 22, isStale: isStale)
          .overlay(alignment: .topTrailing) {
            OkouTaskCountBadge(state: state, isStale: isStale, size: 9)
          }
      }
      .widgetURL(OkouTaskActivityLink.lead(context))
      .keylineTint(isStale ? OkouColor.mutedForeground : OkouTaskTone.color(lead?.state))
    }
  }
}

// MARK: - Shared pieces

typealias OkouTaskState = OkouTaskActivityAttributes.Item.State

enum OkouTaskTone {
  static func color(_ state: OkouTaskState?) -> Color {
    switch state {
    case .needsYou: OkouStatusColor.warning
    case .working, nil: OkouStatusColor.running
    case .finished: OkouStatusColor.success
    case .failed: OkouColor.destructive
    case .queued, .stopped: OkouColor.mutedForeground
    }
  }

  /// The avatar's mood for each state, chosen from the rig's upright frames so the face reads
  /// at 24 pt.
  static func avatar(_ state: OkouTaskState?) -> String {
    switch state {
    case .needsYou: "LiveAvatar-please"
    case .working: "LiveAvatar-focus"
    case .queued, nil: "LiveAvatar-idle"
    case .finished: "LiveAvatar-party"
    case .failed: "LiveAvatar-sweat"
    case .stopped: "LiveAvatar-nod"
    }
  }

  static func label(_ state: OkouTaskState) -> String {
    switch state {
    case .needsYou: String(localized: "Needs you", table: "LiveActivity")
    case .working: String(localized: "Working", table: "LiveActivity")
    case .queued: String(localized: "Queued", table: "LiveActivity")
    case .finished: String(localized: "Done", table: "LiveActivity")
    case .failed: String(localized: "Failed", table: "LiveActivity")
    case .stopped: String(localized: "Stopped", table: "LiveActivity")
    }
  }
}

enum OkouTaskActivityLink {
  static func lead(_ context: ActivityViewContext<OkouTaskActivityAttributes>) -> URL? {
    guard let lead = context.state.lead else { return nil }
    return OkouWidgetLink.chat(id: lead.id, workspaceID: context.attributes.workspaceID)
  }
}

/// Okou's avatar as the App draws it, rendered from the native rig in the state's mood and cut
/// to a circle. Stale content greys it, so a frozen state never reads as live.
struct OkouTaskAvatar: View {
  let state: OkouTaskState?
  let size: CGFloat
  var isStale = false

  var body: some View {
    Image(OkouTaskTone.avatar(state))
      .resizable()
      .scaledToFit()
      .frame(width: size, height: size)
      .clipShape(Circle())
      .grayscale(isStale ? 1 : 0)
      .opacity(isStale ? 0.6 : 1)
      .accessibilityLabel(state.map(OkouTaskTone.label) ?? "Okou")
  }
}

/// How many tasks the activity follows, on the avatar's corner when there are several.
struct OkouTaskCountBadge: View {
  let state: OkouTaskActivityAttributes.ContentState
  let isStale: Bool
  let size: CGFloat

  var body: some View {
    if state.total > 1 {
      Text("\(state.total)")
        .font(.okouWidget(size, weight: .bold, mono: true))
        .foregroundStyle(OkouColor.brandCharcoal)
        .padding(.horizontal, size * 0.35)
        .background(
          isStale ? OkouColor.mutedForeground : OkouTaskTone.color(state.lead?.state),
          in: Capsule()
        )
        .offset(x: size * 0.5, y: -size * 0.4)
    }
  }
}

struct OkouTaskTitle: View {
  let item: OkouTaskActivityAttributes.Item
  let size: CGFloat

  var body: some View {
    Text(item.emoji.map { "\($0) \(item.title)" } ?? item.title)
      .font(.okouWidget(size, weight: .semibold, relativeTo: .headline))
      .foregroundStyle(OkouColor.foreground)
      .lineLimit(1)
  }
}

/// A task's title, with its clock at the far end while it works.
struct OkouTaskHeadline: View {
  let item: OkouTaskActivityAttributes.Item
  let isStale: Bool
  let size: CGFloat

  var body: some View {
    HStack(spacing: 8) {
      OkouTaskTitle(item: item, size: size)
        .frame(maxWidth: .infinity, alignment: .leading)
      if item.state == .working && !isStale {
        OkouTaskClock(since: item.startedAt, size: size - 1)
          .foregroundStyle(OkouStatusColor.running)
          .multilineTextAlignment(.trailing)
          .frame(maxWidth: 64, alignment: .trailing)
      }
    }
  }
}

/// Elapsed time since a task started, counted by the system so it needs no updates. The range
/// ends at the twelve hours a Live Activity can last: the text is sized for its longest value,
/// so an open end would make it immeasurably wide.
struct OkouTaskClock: View {
  let since: Date
  let size: CGFloat

  var body: some View {
    Text(timerInterval: since...since.addingTimeInterval(12 * 3600), countsDown: false)
      .font(.okouWidget(size, weight: .medium, mono: true))
      .monospacedDigit()
      .lineLimit(1)
  }
}

struct OkouTaskGlyph: View {
  let state: OkouTaskState
  var size: CGFloat = 16

  var body: some View {
    switch state {
    case .needsYou: OkouGlyph(name: "shield-alert", size: size)
    case .queued: OkouGlyph(name: "clock", size: size)
    case .finished: OkouGlyph(name: "check", size: size)
    case .failed: OkouGlyph(name: "circle-alert", size: size)
    case .working:
      Circle().frame(width: size * 0.5, height: size * 0.5).frame(width: size, height: size)
    // The working dot at rest: a square here would read as the Stop button.
    case .stopped:
      Circle().strokeBorder(lineWidth: 1.5).frame(width: size * 0.5, height: size * 0.5)
        .frame(width: size, height: size)
    }
  }
}

/// The second line under a task's title: what it does, the question it waits on, or how it
/// ended. Stale content says when it was last updated instead.
struct OkouTaskStatusLine: View {
  let item: OkouTaskActivityAttributes.Item
  let updatedAt: Date
  let isStale: Bool
  let size: CGFloat

  var body: some View {
    Group {
      if isStale {
        Text(
          "\(String(localized: "May be out of date", table: "LiveActivity")) · \(OkouTaskTime.lastUpdate(updatedAt))"
        )
        .foregroundStyle(OkouColor.mutedForeground)
      } else {
        switch item.state {
        case .working:
          Text(item.detail ?? OkouTaskTone.label(.working))
            .foregroundStyle(OkouColor.mutedForeground)
        case .needsYou:
          Text(item.detail ?? OkouTaskTone.label(.needsYou))
            .foregroundStyle(OkouStatusColor.warning)
        case .finished:
          Text(OkouTaskTime.ended(item, label: OkouTaskTone.label(.finished)))
            .foregroundStyle(OkouStatusColor.success)
        case .queued, .failed, .stopped:
          Text(
            item.detail.map { "\(OkouTaskTone.label(item.state)) · \($0)" }
              ?? OkouTaskTone.label(item.state)
          )
          .foregroundStyle(OkouTaskTone.color(item.state))
        }
      }
    }
    .font(.okouWidget(size))
    .lineLimit(1)
  }
}

enum OkouTaskTime {
  /// "Done · Took 12m 8s".
  static func ended(_ item: OkouTaskActivityAttributes.Item, label: String) -> String {
    guard let ended = item.endedAt else { return label }
    let duration = Duration.seconds(max(0, ended.timeIntervalSince(item.startedAt)))
    let formatted = duration.formatted(
      .units(allowed: [.hours, .minutes, .seconds], width: .narrow))
    return "\(label) · \(String(localized: "Took \(formatted)", table: "LiveActivity"))"
  }

  static func lastUpdate(_ date: Date) -> String {
    String(
      localized: "Last update \(date.formatted(date: .omitted, time: .shortened))",
      table: "LiveActivity")
  }
}

enum OkouTaskSummary {
  /// "1 needs you · 2 working · 1 queued · 1 ended", omitting zero counts.
  static func text(_ state: OkouTaskActivityAttributes.ContentState) -> String {
    var parts: [String] = []
    if state.needsYou > 0 {
      parts.append(String(localized: "\(state.needsYou) needs you", table: "LiveActivity"))
    }
    if state.working > 0 {
      parts.append(String(localized: "\(state.working) working", table: "LiveActivity"))
    }
    if state.queued > 0 {
      parts.append(String(localized: "\(state.queued) queued", table: "LiveActivity"))
    }
    if state.ended > 0 {
      parts.append(String(localized: "\(state.ended) ended", table: "LiveActivity"))
    }
    return parts.joined(separator: " · ")
  }
}

// MARK: - Dynamic Island

/// The compact trailing edge: the leading task's clock, or its state as a mark. When several
/// tasks need the user, their count follows the mark.
struct OkouTaskCompactStatus: View {
  let state: OkouTaskActivityAttributes.ContentState
  let isStale: Bool

  var body: some View {
    if isStale {
      OkouGlyph(name: "hourglass", size: 16)
        .foregroundStyle(OkouColor.mutedForeground)
    } else if let lead = state.lead {
      switch lead.state {
      case .working:
        OkouTaskClock(since: lead.startedAt, size: 14)
          .foregroundStyle(OkouStatusColor.running)
          .multilineTextAlignment(.trailing)
          .frame(maxWidth: 52, alignment: .trailing)
      case .needsYou:
        HStack(spacing: 3) {
          OkouTaskGlyph(state: .needsYou, size: 16)
          if state.needsYou > 1 {
            Text("\(state.needsYou)").font(.okouWidget(14, weight: .semibold, mono: true))
          }
        }
        .foregroundStyle(OkouStatusColor.warning)
      case .queued, .finished, .failed:
        OkouTaskGlyph(state: lead.state, size: 16)
          .foregroundStyle(OkouTaskTone.color(lead.state))
      case .stopped:
        Text(OkouTaskTone.label(.stopped))
          .font(.okouWidget(13, weight: .semibold))
          .foregroundStyle(OkouColor.mutedForeground)
          .lineLimit(1)
          .fixedSize()
      }
    }
  }
}

/// The expanded Island's right side: what can be done about the leading task, as round
/// buttons; a finished task gets its check, and a stopped one nothing, since its status line
/// already says so. They open its chat for now; acting from the Island
/// needs App Intents and, on the Lock Screen, an unlocked device.
struct OkouTaskActions: View {
  let item: OkouTaskActivityAttributes.Item
  let isStale: Bool
  let workspaceID: String

  var body: some View {
    let link = OkouWidgetLink.chat(id: item.id, workspaceID: workspaceID)
    HStack(spacing: 10) {
      if isStale {
        mark("hourglass", OkouColor.mutedForeground)
      } else {
        switch item.state {
        case .working:
          button("square", label: String(localized: "Stop", table: "LiveActivity"), link: link)
        case .needsYou:
          button("x", label: String(localized: "Deny", table: "LiveActivity"), link: link)
          button(
            "check", label: String(localized: "Allow", table: "LiveActivity"), link: link,
            primary: true)
        case .queued:
          button("x", label: String(localized: "Cancel", table: "LiveActivity"), link: link)
        case .failed:
          button("refresh-cw", label: String(localized: "Retry", table: "LiveActivity"), link: link)
        case .finished:
          mark("check", OkouStatusColor.success)
        case .stopped:
          EmptyView()
        }
      }
    }
  }

  private func button(
    _ glyph: String, label: String, link: URL, primary: Bool = false
  ) -> some View {
    Link(destination: link) {
      OkouGlyph(name: glyph, size: 18)
        .foregroundStyle(primary ? OkouColor.brandCharcoal : OkouColor.foreground)
        .frame(width: 40, height: 40)
        .background(
          primary ? OkouStatusColor.warning : OkouColor.foreground.opacity(0.16), in: Circle())
    }
    .accessibilityLabel(label)
  }

  private func mark(_ glyph: String, _ color: Color) -> some View {
    OkouGlyph(name: glyph, size: 20)
      .foregroundStyle(color)
      .frame(width: 40, height: 40)
      .accessibilityHidden(true)
  }
}

// MARK: - Lock Screen

/// What a task waiting on the user asks for. These open the chat for now; approving from the
/// Lock Screen needs an App Intent and an unlocked device.
struct OkouTaskDecision: View {
  let item: OkouTaskActivityAttributes.Item
  let workspaceID: String

  var body: some View {
    let link = OkouWidgetLink.chat(id: item.id, workspaceID: workspaceID)
    HStack(spacing: 8) {
      Link(destination: link) {
        Text("View", tableName: "LiveActivity")
          .frame(maxWidth: .infinity)
          .padding(.vertical, 6)
          .foregroundStyle(OkouColor.foreground)
          .background(OkouColor.foreground.opacity(0.1), in: Capsule())
      }
      Link(destination: link) {
        Text("Allow", tableName: "LiveActivity")
          .frame(maxWidth: .infinity)
          .padding(.vertical, 6)
          .foregroundStyle(OkouColor.brandCharcoal)
          .background(OkouStatusColor.warning, in: Capsule())
      }
    }
    .font(.okouWidget(14, weight: .semibold))
  }
}

/// One task in the Lock Screen list: state mark, title, and its clock or state.
struct OkouTaskRow: View {
  let item: OkouTaskActivityAttributes.Item
  let workspaceID: String

  var body: some View {
    Link(destination: OkouWidgetLink.chat(id: item.id, workspaceID: workspaceID)) {
      HStack(spacing: 8) {
        OkouTaskGlyph(state: item.state, size: 14)
          .foregroundStyle(OkouTaskTone.color(item.state))
        OkouTaskTitle(item: item, size: 14)
          .frame(maxWidth: .infinity, alignment: .leading)
        if item.state == .working {
          OkouTaskClock(since: item.startedAt, size: 13)
            .foregroundStyle(OkouStatusColor.running)
            .multilineTextAlignment(.trailing)
            .frame(maxWidth: 64, alignment: .trailing)
        } else {
          Text(OkouTaskTone.label(item.state))
            .font(.okouWidget(12, weight: .semibold))
            .foregroundStyle(OkouTaskTone.color(item.state))
            .fixedSize()
        }
      }
    }
  }
}

/// On Okou's warm background: the most urgent task with its avatar and status line, the
/// decision when it waits, then the other tasks and a count. The card has 160 pt, so a decision
/// takes the room the other tasks' rows would, and they fold into the count.
struct OkouTaskLockScreen: View {
  let state: OkouTaskActivityAttributes.ContentState
  let isStale: Bool
  let workspaceID: String

  var body: some View {
    VStack(alignment: .leading, spacing: 8) {
      if let lead = state.lead {
        HStack(alignment: .center, spacing: 12) {
          OkouTaskAvatar(state: lead.state, size: 44, isStale: isStale)
          VStack(alignment: .leading, spacing: 2) {
            OkouTaskHeadline(item: lead, isStale: isStale, size: 16)
            OkouTaskStatusLine(
              item: lead, updatedAt: state.updatedAt, isStale: isStale, size: 13)
          }
          .frame(maxWidth: .infinity, alignment: .leading)
        }
        let decides = lead.state == .needsYou && !isStale
        if decides {
          OkouTaskDecision(item: lead, workspaceID: workspaceID)
        } else if state.items.count > 1 {
          Divider()
          VStack(alignment: .leading, spacing: 6) {
            ForEach(state.items.dropFirst()) { item in
              OkouTaskRow(item: item, workspaceID: workspaceID)
            }
          }
        }
        if state.total > (decides ? 1 : state.items.count) {
          HStack {
            Text("Okou")
            Spacer()
            Text(OkouTaskSummary.text(state))
          }
          .font(.okouWidget(12))
          .foregroundStyle(OkouColor.mutedForeground)
        }
      }
    }
    .padding(14)
  }
}
