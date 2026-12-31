import SwiftUI

/// A kind of result the next message can make (Slides, Website, Image), offered above an empty
/// composer: a 36 pt capsule in a 44 pt target. Its fill is the neutral `state-selected` grey
/// without an outline: the web's `gray-50` is warm and nearly white.
struct OkouTaskChip: View {
  let title: Text
  let icon: String
  let action: () -> Void

  var body: some View {
    Button(action: action) {
      TaskChipLabel(title: title, icon: icon)
        .foregroundStyle(OkouColor.mutedForeground)
        .padding(.horizontal, OkouSpace.lg)
        .frame(minHeight: OkouControl.chipHeight)
        .background(OkouColor.stateSelected, in: Capsule())
        .frame(minHeight: OkouControl.minimumTarget)
        .contentShape(Capsule())
    }
    .okouPlainButtonStyle(.capsule)
    .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
  }
}

/// The chosen task inside the composer, in the same capsule: its name opens the task's settings
/// and its × takes the task away in one tap. A long name truncates before the × does.
struct OkouChosenTaskChip: View {
  let title: Text
  let icon: String
  let removeLabel: Text
  let action: () -> Void
  let remove: () -> Void

  var body: some View {
    HStack(spacing: 0) {
      Button(action: action) {
        TaskChipLabel(title: title, icon: icon)
          .foregroundStyle(OkouColor.foreground)
          .padding(.leading, OkouSpace.md)
          .frame(minHeight: OkouControl.minimumTarget)
          .contentShape(Rectangle())
      }
      .okouPlainButtonStyle(.capsule)
      .accessibilityHint(Text("Opens the settings for this task", tableName: "Templates"))
      Button(action: remove) {
        OkouIcon("x", size: OkouIconSize.inline)
          .foregroundStyle(OkouColor.mutedForeground)
          .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
          .contentShape(Rectangle())
      }
      .okouPlainButtonStyle(.circle)
      .accessibilityLabel(removeLabel)
    }
    .background {
      Capsule().fill(OkouColor.stateSelected).frame(height: OkouControl.chipHeight)
    }
    .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
  }
}

private struct TaskChipLabel: View {
  let title: Text
  let icon: String

  var body: some View {
    HStack(spacing: OkouSpace.six) {
      OkouIcon(icon, size: OkouIconSize.inline)
      title
        .font(.okou(.subheadline).weight(.medium))
        .lineLimit(1)
    }
  }
}
