import ChatDomain
import SwiftUI

struct ConversationWorkHeader: View {
  let section: ChatWorkSection
  let expanded: Bool
  let toggle: () -> Void

  @MainActor private static let secondsFormatter = makeDurationFormatter([.second])
  @MainActor private static let minutesFormatter = makeDurationFormatter([.minute])
  @MainActor private static let hoursMinutesFormatter = makeDurationFormatter([.hour, .minute])

  @MainActor
  private static func makeDurationFormatter(_ units: NSCalendar.Unit) -> DateComponentsFormatter {
    let formatter = DateComponentsFormatter()
    formatter.unitsStyle = .short
    formatter.allowedUnits = units
    formatter.maximumUnitCount = 2
    return formatter
  }

  var body: some View {
    Group {
      if let endTime = section.endTime {
        control(at: endTime)
      } else {
        TimelineView(.periodic(from: .now, by: 1)) { context in
          control(at: context.date)
        }
      }
    }
    .font(.okou(.subheadline))
    .foregroundStyle(OkouColor.mutedForeground)
  }

  @ViewBuilder
  private func control(at date: Date) -> some View {
    let summary = timeLabel(at: date)
    if section.isCollapsible {
      Button(action: toggle) { label(summary) }
        .okouPlainButtonStyle()
        .accessibilityLabel(expanded ? "Collapse work history" : "Expand work history")
        .accessibilityValue(
          Text(
            "\(summary), \(section.stepCount) steps, \(expanded ? String(localized: "Expanded") : String(localized: "Collapsed"))"
          )
        )
        .accessibilityIdentifier(section.id)
    } else {
      label(summary)
    }
  }

  private func label(_ summary: String) -> some View {
    HStack(spacing: OkouSpace.sm) {
      OkouIcon("hourglass", size: OkouIconSize.inline)
        .foregroundStyle(OkouColor.mutedForeground)
        .accessibilityHidden(true)
      Text(summary)
      if section.stepCount > 0 {
        Text(verbatim: "·")
        Text("\(section.stepCount) steps")
      }
      if section.isCollapsible {
        OkouIcon("chevron-right", size: OkouIconSize.inline)
          .rotationEffect(.degrees(expanded ? 90 : 0))
          .accessibilityHidden(true)
      }
    }
    .lineLimit(1)
    .padding(.vertical, OkouSpace.ten)
    .frame(minHeight: OkouControl.minimumTarget)
    .contentShape(Rectangle())
    .accessibilityElement(children: .combine)
  }

  private func timeLabel(at date: Date) -> String {
    let duration = Self.duration(from: section.startTime, until: date)
    if section.endTime == nil { return String(localized: "Working for \(duration)") }
    return String(localized: "Worked for \(duration)")
  }

  @MainActor
  static func duration(from startTime: Date, until date: Date) -> String {
    let seconds = max(1, date.timeIntervalSince(startTime).rounded())
    let formatter: DateComponentsFormatter
    let formattedSeconds: TimeInterval
    if seconds < 60 {
      formatter = secondsFormatter
      formattedSeconds = seconds
    } else {
      formatter = seconds < 3600 ? minutesFormatter : hoursMinutesFormatter
      formattedSeconds = (seconds / 60).rounded() * 60
    }
    return formatter.string(from: formattedSeconds) ?? "\(Int(seconds)) sec"
  }
}

/// Width comes from the measured native cell, including rotation and Dynamic Type layouts.
struct UserMessageBubbleLayout: Layout {
  func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
    guard let bubble = subviews.first else { return .zero }
    let width = proposal.replacingUnspecifiedDimensions().width
    let size = bubble.sizeThatFits(ProposedViewSize(width: width * 0.85, height: nil))
    return CGSize(width: width, height: size.height)
  }

  func placeSubviews(
    in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()
  ) {
    guard let bubble = subviews.first else { return }
    let bubbleProposal = ProposedViewSize(width: bounds.width * 0.85, height: nil)
    bubble.place(
      at: CGPoint(x: bounds.maxX, y: bounds.minY), anchor: .topTrailing,
      proposal: bubbleProposal)
    if let indicator = subviews.dropFirst().first {
      // The spinner fits in the leading margin without contributing to the bubble's size.
      let x = bounds.maxX - bubble.dimensions(in: bubbleProposal).width - OkouSpace.sm
      indicator.place(
        at: CGPoint(x: x, y: bounds.minY), anchor: .topTrailing, proposal: .unspecified)
    }
  }
}
