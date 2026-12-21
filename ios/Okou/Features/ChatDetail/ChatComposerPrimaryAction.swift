import SwiftUI

struct ChatComposerPrimaryAction: View {
  let showsAcceptFollowup: Bool
  let showsProgress: Bool
  let showsStop: Bool
  let hasContent: Bool
  let canPerformPrimaryAction: Bool
  let actionSize: CGFloat
  let reduceMotion: Bool
  let accept: () -> Void
  let performPrimary: () -> Void

  var body: some View {
    if showsAcceptFollowup {
      Button(action: accept) {
        OkouToolbarIcon("arrow-right-to-line")
      }
      .buttonStyle(.bordered)
      .buttonBorderShape(.circle)
      .tint(OkouColor.foreground)
      .accessibilityLabel("Accept suggestion")
      .accessibilityIdentifier("accept-followup")
      .frame(width: actionSize, height: actionSize)
      .contentShape(Circle())
    } else {
      Button(action: performPrimary) {
        Group {
          if showsProgress {
            ProgressView()
              .controlSize(.small)
              .tint(showsStop ? OkouColor.interruptForeground : OkouColor.primaryForeground)
          } else if showsStop {
            OkouIcon("square", size: OkouIconSize.inline)
          } else {
            OkouToolbarIcon("arrow-up")
          }
        }
        .font(.okou(size: 16, weight: .semibold))
        .foregroundStyle(
          showsStop
            ? OkouColor.interruptForeground
            : hasContent ? OkouColor.primaryForeground : OkouColor.mutedForeground)
      }
      // A solid fill: the composer under it is already glass.
      .buttonStyle(.borderedProminent)
      .buttonBorderShape(.circle)
      // An empty draft always disables send, so it takes the system's disabled fill.
      .tint(showsStop ? OkouColor.interrupt : OkouColor.primary)
      .disabled(!canPerformPrimaryAction)
      .accessibilityLabel(showsStop ? "Stop" : "Send message")
      .accessibilityIdentifier(showsStop ? "stop-message" : "send-message")
      .frame(width: actionSize, height: actionSize)
      .contentShape(Circle())
      .animation(reduceMotion ? nil : .easeOut(duration: 0.18), value: hasContent)
    }
  }
}
