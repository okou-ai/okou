import ApplicationServices
import OkouCore
import SwiftUI

struct ShortcutPanel: View {
  let session: ViewerSession
  @Binding var target: ViewerShortcutTarget
  let fullScreen: Bool
  @Environment(\.dismiss) private var dismiss
  @State private var resume = false

  var body: some View {
    let name = session.computer.name
    let controlling = session.input?.controlling == true
    VStack(alignment: .leading, spacing: 12) {
      Text("Keyboard shortcuts").font(.headline)
      LabeledContent {
        Text("This Mac").fontWeight(.semibold)
      } label: {
        Label("Right now", systemImage: "keyboard")
      }
      .padding(10).background(.primary.opacity(0.05), in: RoundedRectangle(cornerRadius: 8))
      Text(
        controlling
          ? "Input is paused while this panel is open."
          : "In view-only mode, all shortcuts stay on this Mac."
      ).foregroundStyle(.secondary)
      Divider()
      Text("When controlling the desktop").fontWeight(.medium)
      Picker("Shortcut destination", selection: $target) {
        Text("This Mac").tag(ViewerShortcutTarget.local)
        Text(name).tag(ViewerShortcutTarget.remote)
      }.pickerStyle(.segmented).labelsHidden()
      if target == .remote {
        Text("Send ⌘Tab, ⌘Space, ⌘W and ⌘Q to \(name) while the desktop has focus.")
          .foregroundStyle(.secondary)
        if session.limitedShortcuts || !AXIsProcessTrusted() {
          Label(
            "Some system shortcuts stay on this Mac. Check Accessibility for Okou in System Settings.",
            systemImage: "exclamationmark.triangle"
          ).foregroundStyle(.orange)
        }
        Divider()
        LabeledContent("Send Escape to \(name)", value: "Esc")
        LabeledContent("Stop control", value: "Hold Esc for 0.6 s")
      } else {
        Text("Keep shortcuts here. You can still type and click on \(name).")
          .foregroundStyle(.secondary)
        Divider()
        LabeledContent(fullScreen ? "Exit full screen" : "Stop control", value: "Esc")
        LabeledContent("Zoom in or out", value: "⌘ + / −")
        LabeledContent("Fit or actual size", value: "⌘ 0 / 1")
      }
      HStack {
        Spacer()
        Button(controlling ? "Resume input" : "Done") {
          resume = controlling
          dismiss()
        }.buttonStyle(.borderedProminent)
      }
    }
    .fixedSize(horizontal: false, vertical: true).padding().frame(width: 332)
    .onAppear { session.surface?.suspend() }
    .onDisappear {
      if resume, session.input?.controlling == true {
        session.hand = false
        session.surface?.focus()
      }
    }
  }
}
