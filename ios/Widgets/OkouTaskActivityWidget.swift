import ActivityKit
import SwiftUI
import WidgetKit

/// The tasks Live Activity. Okou's avatar carries the state wherever the system shows it, and
/// open-ended work shows a running clock rather than a progress bar.
///
/// The expanded Island follows the call-style activities: the avatar with a short time and
/// the task's actions flank the camera, and the task reads below them. Lists of tasks belong to
/// the Lock Screen, which has the room for them.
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
      let workspaceID = context.attributes.workspaceID
      // As the call-style activities do, the avatar with a short value and the task's actions
      // flank the camera, so the band beside it carries content; the task itself reads below at
      // the Island's full width.
      return DynamicIsland {
        DynamicIslandExpandedRegion(.leading) {
          if let lead {
            OkouTaskIslandLead(item: lead, state: state, isStale: isStale)
              .padding(.leading, 6)
          }
        }
        DynamicIslandExpandedRegion(.trailing) {
          if let lead {
            OkouTaskActions(item: lead, isStale: isStale, workspaceID: workspaceID)
              .padding(.trailing, 6)
          }
        }
        DynamicIslandExpandedRegion(.bottom) {
          if let lead {
            VStack(alignment: .leading, spacing: 3) {
              OkouTaskTitle(item: lead, size: 16)
              OkouTaskIslandDetail(item: lead, isStale: isStale)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 6)
            .padding(.top, 4)
          }
        }
      } compactLeading: {
        OkouTaskAvatar(state: lead?.state, size: 24, isStale: isStale)
      } compactTrailing: {
        OkouTaskCompactStatus(state: state, isStale: isStale)
      } minimal: {
        OkouTaskAvatar(state: lead?.state, size: 22, isStale: isStale)
          .okouTaskCountBadge(state, isStale: isStale, avatar: 22)
      }
      .widgetURL(OkouTaskActivityLink.lead(context))
      .keylineTint(isStale ? OkouColor.mutedForeground : OkouTaskTone.color(lead?.state))
    }
  }
}

// MARK: - Shared pieces

typealias OkouTaskState = OkouTaskActivityAttributes.Item.State

enum OkouTaskTone {
  /// A state's colour for marks, fills and the Island's keyline. A task waiting on the user
  /// takes Okou's brand orange.
  static func color(_ state: OkouTaskState?) -> Color {
    switch state {
    case .needsYou: OkouColor.primary
    case .working, nil: OkouStatusColor.running
    case .finished: OkouStatusColor.success
    case .failed: OkouColor.destructive
    case .queued, .stopped: OkouColor.mutedForeground
    }
  }

  /// A state's colour for text. The brand orange is too light to read as text on the Lock
  /// Screen's warm white, so waiting text takes the brand's text orange, which is the brand
  /// orange itself on the Island's black.
  static func text(_ state: OkouTaskState?) -> Color {
    state == .needsYou ? OkouColor.brandText : color(state)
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

extension View {
  /// The number of tasks the activity follows, when there are several, on the avatar's rim.
  func okouTaskCountBadge(
    _ state: OkouTaskActivityAttributes.ContentState, isStale: Bool, avatar: CGFloat
  ) -> some View {
    overlay(alignment: .topLeading) {
      OkouTaskCountBadge(state: state, isStale: isStale, avatar: avatar)
    }
  }
}

/// A round count in the leading task's colour, ringed in white and centred on the avatar's
/// rim at its upper right, so half of it sits on the face and half outside.
struct OkouTaskCountBadge: View {
  let state: OkouTaskActivityAttributes.ContentState
  let isStale: Bool
  let avatar: CGFloat

  var body: some View {
    if state.total > 1 {
      let diameter = (avatar * 0.42).rounded()
      let stroke = max(1.5, diameter * 0.1)
      // 45° up and right of the centre, on the circle.
      let rim = avatar / 2 + avatar / 2 * 0.7071
      Text("\(state.total)")
        .font(.okouWidget(diameter * 0.62, weight: .bold, mono: true))
        .monospacedDigit()
        .minimumScaleFactor(0.6)
        .foregroundStyle(OkouColor.brandOffWhite)
        .frame(minWidth: diameter, minHeight: diameter)
        .padding(.horizontal, state.total > 9 ? diameter * 0.15 : 0)
        .background(
          isStale ? OkouColor.mutedForeground : OkouTaskTone.color(state.lead?.state),
          in: Capsule()
        )
        .overlay(Capsule().strokeBorder(OkouColor.brandOffWhite, lineWidth: stroke))
        .fixedSize()
        .position(x: rim, y: avatar - rim)
        .accessibilityHidden(true)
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
      .minimumScaleFactor(0.88)
  }
}

/// Elapsed time since a task started, counted by the system so it needs no updates. The range
/// ends at the twelve hours a Live Activity can last: the text is sized for its longest value,
/// so an open end would make it immeasurably wide.
struct OkouTaskClock: View {
  let since: Date
  let size: CGFloat

  var body: some View {
    OkouTaskTime.clock(since)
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

/// The line under a task's title. Its lead says where the task stands, in the state's colour:
/// the running clock, the question it waits on, or how it ended; what it is doing or why
/// follows in grey. Stale content says when it was last updated instead.
struct OkouTaskStatusLine: View {
  let item: OkouTaskActivityAttributes.Item
  let updatedAt: Date
  let isStale: Bool
  let size: CGFloat
  /// The Lock Screen shows the clock at the card's edge, so its line leaves it out.
  var showsClock = true

  var body: some View {
    text
      .font(.okouWidget(size))
      .lineLimit(item.state == .needsYou && !isStale ? 2 : 1)
  }

  private var text: Text {
    let muted = OkouColor.mutedForeground
    if isStale {
      return Text(String(localized: "May be out of date", table: "LiveActivity"))
        .foregroundStyle(muted)
        + Text(verbatim: " · \(OkouTaskTime.lastUpdate(updatedAt))").foregroundStyle(muted)
    }
    let detail =
      item.detail.map { Text(verbatim: " · \($0)").foregroundStyle(muted) } ?? Text(verbatim: "")
    switch item.state {
    case .working:
      guard showsClock else {
        return Text(item.detail ?? OkouTaskTone.label(.working)).foregroundStyle(muted)
      }
      return OkouTaskTime.clock(item.startedAt).foregroundStyle(OkouStatusColor.running)
        + detail
    case .needsYou:
      return Text(item.detail ?? OkouTaskTone.label(.needsYou))
        .foregroundStyle(OkouTaskTone.text(.needsYou))
    case .finished:
      return Text(OkouTaskTime.done(item)).foregroundStyle(OkouStatusColor.success) + detail
    case .queued, .failed, .stopped:
      return Text(OkouTaskTone.label(item.state)).foregroundStyle(OkouTaskTone.color(item.state))
        + detail
    }
  }
}

enum OkouTaskTime {
  static func clock(_ since: Date) -> Text {
    Text(timerInterval: since...since.addingTimeInterval(12 * 3600), countsDown: false)
  }

  /// How long an ended task ran as a clock reads, "12:08", or "1:02:08" past an hour.
  static func elapsed(_ item: OkouTaskActivityAttributes.Item) -> String? {
    guard let ended = item.endedAt else { return nil }
    let duration = Duration.seconds(max(0, ended.timeIntervalSince(item.startedAt)))
    let pattern: Duration.TimeFormatStyle.Pattern =
      duration >= .seconds(3600) ? .hourMinuteSecond : .minuteSecond
    return duration.formatted(.time(pattern: pattern))
  }

  /// How long an ended task ran, "12m 8s".
  static func duration(_ item: OkouTaskActivityAttributes.Item) -> String? {
    guard let ended = item.endedAt else { return nil }
    return Duration.seconds(max(0, ended.timeIntervalSince(item.startedAt)))
      .formatted(.units(allowed: [.hours, .minutes, .seconds], width: .narrow))
  }

  /// "Done in 12m 8s", or "Done" before the end is known.
  static func done(_ item: OkouTaskActivityAttributes.Item) -> String {
    guard let formatted = duration(item) else { return OkouTaskTone.label(.finished) }
    return String(localized: "Done in \(formatted)", table: "LiveActivity")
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

/// The avatar with the task and its status beside it, shared by the expanded Island and
/// the Lock Screen.
struct OkouTaskSummaryRow: View {
  let item: OkouTaskActivityAttributes.Item
  let state: OkouTaskActivityAttributes.ContentState
  let isStale: Bool
  let avatar: CGFloat
  let title: CGFloat
  let status: CGFloat
  var showsClock = true

  var body: some View {
    HStack(alignment: .center, spacing: 12) {
      OkouTaskAvatar(state: item.state, size: avatar, isStale: isStale)
        .okouTaskCountBadge(state, isStale: isStale, avatar: avatar)
      VStack(alignment: .leading, spacing: 3) {
        OkouTaskTitle(item: item, size: title)
        OkouTaskStatusLine(
          item: item, updatedAt: state.updatedAt, isStale: isStale, size: status,
          showsClock: showsClock)
      }
      .frame(maxWidth: .infinity, alignment: .leading)
    }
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
        .foregroundStyle(OkouTaskTone.color(.needsYou))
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

/// Beside the camera on the left: the avatar, with a short time over a word when there
/// is one, as a call shows its timer over the caller's name — the clock while a task works, how
/// long it ran once it ends, when the content was last updated once it goes stale. The room
/// before the camera holds about five characters, so a waiting or queued task shows the avatar
/// alone and says so in the line under its title.
struct OkouTaskIslandLead: View {
  let item: OkouTaskActivityAttributes.Item
  let state: OkouTaskActivityAttributes.ContentState
  let isStale: Bool

  var body: some View {
    HStack(spacing: 10) {
      OkouTaskAvatar(state: item.state, size: 44, isStale: isStale)
        .okouTaskCountBadge(state, isStale: isStale, avatar: 44)
      if let value {
        VStack(alignment: .leading, spacing: 0) {
          value
            .font(.okouWidget(18, weight: .semibold, mono: true))
            .monospacedDigit()
            .lineLimit(1)
            .minimumScaleFactor(0.75)
          Text(label)
            .font(.okouWidget(13))
            .foregroundStyle(OkouColor.mutedForeground)
            .lineLimit(1)
            .minimumScaleFactor(0.75)
        }
      }
    }
  }

  private var value: Text? {
    if isStale {
      return Text(state.updatedAt, style: .time).foregroundStyle(OkouColor.mutedForeground)
    }
    switch item.state {
    case .working:
      return OkouTaskTime.clock(item.startedAt).foregroundStyle(OkouStatusColor.running)
    case .finished, .failed, .stopped:
      return OkouTaskTime.elapsed(item).map {
        Text($0).foregroundStyle(OkouTaskTone.color(item.state))
      }
    case .needsYou, .queued:
      return nil
    }
  }

  private var label: String {
    isStale ? String(localized: "Updated", table: "LiveActivity") : OkouTaskTone.label(item.state)
  }
}

/// Under the task's title in the Island: what it does, the question it waits on, or why it
/// ended. The state and its time already stand beside the camera.
struct OkouTaskIslandDetail: View {
  let item: OkouTaskActivityAttributes.Item
  let isStale: Bool

  var body: some View {
    Text(isStale ? String(localized: "May be out of date", table: "LiveActivity") : line)
      .font(.okouWidget(14))
      .foregroundStyle(color)
      .lineLimit(item.state == .needsYou && !isStale ? 2 : 1)
  }

  /// A queued task's state has no room beside the camera, so its line names it.
  private var line: String {
    guard item.state == .queued else { return item.detail ?? OkouTaskTone.label(item.state) }
    return item.detail.map { "\(OkouTaskTone.label(.queued)) · \($0)" }
      ?? OkouTaskTone.label(.queued)
  }

  private var color: Color {
    guard !isStale else { return OkouColor.mutedForeground }
    switch item.state {
    case .needsYou: return OkouTaskTone.text(.needsYou)
    case .failed: return OkouColor.destructive
    case .working, .queued, .finished, .stopped: return OkouColor.mutedForeground
    }
  }
}

/// Beside the camera on the right: what can be done about the leading task, as round buttons —
/// deny and allow when it waits on the user — or a quiet mark when there is nothing to do. They
/// open the chat for now; acting from the Island needs App Intents and, on the Lock Screen, an
/// unlocked device.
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
          button(
            "refresh-cw", label: String(localized: "Retry", table: "LiveActivity"), link: link)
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
      OkouGlyph(name: glyph, size: 20)
        .foregroundStyle(primary ? OkouColor.brandCharcoal : OkouColor.foreground)
        .frame(width: 46, height: 46)
        .background(
          primary ? OkouTaskTone.color(.needsYou) : OkouColor.foreground.opacity(0.18), in: Circle()
        )
    }
    .accessibilityLabel(label)
  }

  private func mark(_ glyph: String, _ color: Color) -> some View {
    OkouGlyph(name: glyph, size: 22)
      .foregroundStyle(color)
      .frame(width: 46, height: 46)
      .background(color.opacity(0.16), in: Circle())
      .accessibilityHidden(true)
  }
}

// MARK: - Lock Screen

/// What a task waiting on the user asks for. These open the chat for now; approving needs an
/// App Intent and, on the Lock Screen, an unlocked device.
struct OkouTaskDecision: View {
  let item: OkouTaskActivityAttributes.Item
  let workspaceID: String

  var body: some View {
    let link = OkouWidgetLink.chat(id: item.id, workspaceID: workspaceID)
    HStack(spacing: 8) {
      Link(destination: link) {
        Text("View", tableName: "LiveActivity")
          .frame(maxWidth: .infinity, minHeight: 36)
          .foregroundStyle(OkouColor.foreground)
          .background(OkouColor.foreground.opacity(0.08), in: Capsule())
      }
      Link(destination: link) {
        Text("Allow", tableName: "LiveActivity")
          .frame(maxWidth: .infinity, minHeight: 36)
          .foregroundStyle(OkouColor.brandCharcoal)
          .background(OkouTaskTone.color(.needsYou), in: Capsule())
      }
    }
    .font(.okouWidget(15, weight: .semibold))
  }
}

/// The Lock Screen card's edge beside the leading task: its clock while it works, or its state
/// as a mark in a soft disc when it waits in line, ends or goes stale.
struct OkouTaskLockStatus: View {
  let item: OkouTaskActivityAttributes.Item
  let isStale: Bool

  var body: some View {
    if isStale {
      disc("hourglass", OkouColor.mutedForeground)
    } else {
      switch item.state {
      case .working:
        OkouTaskClock(since: item.startedAt, size: 20)
          .foregroundStyle(OkouStatusColor.running)
          .multilineTextAlignment(.trailing)
          .frame(maxWidth: 84, alignment: .trailing)
      case .queued: disc("clock", OkouColor.mutedForeground)
      case .finished: disc("check", OkouStatusColor.success)
      case .failed: disc("circle-alert", OkouColor.destructive)
      case .needsYou, .stopped: EmptyView()
      }
    }
  }

  private func disc(_ glyph: String, _ color: Color) -> some View {
    OkouGlyph(name: glyph, size: 18)
      .foregroundStyle(color)
      .frame(width: 34, height: 34)
      .background(color.opacity(0.14), in: Circle())
      .accessibilityHidden(true)
  }
}

/// One task in the Lock Screen list: state mark, title, and its clock or state.
struct OkouTaskRow: View {
  let item: OkouTaskActivityAttributes.Item
  let workspaceID: String

  var body: some View {
    Link(destination: OkouWidgetLink.chat(id: item.id, workspaceID: workspaceID)) {
      HStack(spacing: 10) {
        OkouTaskGlyph(state: item.state, size: 14)
          .foregroundStyle(OkouTaskTone.color(item.state))
        OkouTaskTitle(item: item, size: 14)
          .frame(maxWidth: .infinity, alignment: .leading)
        if item.state == .working {
          OkouTaskClock(since: item.startedAt, size: 14)
            .foregroundStyle(OkouStatusColor.running)
            .multilineTextAlignment(.trailing)
            .frame(maxWidth: 64, alignment: .trailing)
        } else {
          Text(OkouTaskTone.label(item.state))
            .font(.okouWidget(13, weight: .semibold))
            .foregroundStyle(OkouTaskTone.text(item.state))
            .fixedSize()
        }
      }
    }
  }
}

/// On Okou's warm background: the most urgent task with its avatar, status line and
/// clock or mark; the decision when it waits; then the other tasks and a count. The card has
/// 160 pt, so a decision takes the room the other tasks' rows would, and they fold into the
/// count.
struct OkouTaskLockScreen: View {
  let state: OkouTaskActivityAttributes.ContentState
  let isStale: Bool
  let workspaceID: String

  var body: some View {
    VStack(alignment: .leading, spacing: 10) {
      if let lead = state.lead {
        HStack(alignment: .center, spacing: 10) {
          OkouTaskSummaryRow(
            item: lead, state: state, isStale: isStale, avatar: 46, title: 17, status: 14,
            showsClock: false)
          OkouTaskLockStatus(item: lead, isStale: isStale)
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
    .padding(.horizontal, 16)
    .padding(.vertical, 14)
  }
}
