import OkouCore
import SwiftUI

struct DisplayPanel: View {
  let session: ViewerSession
  @State private var pending: DesktopQuality?
  @Environment(\.dismiss) private var dismiss

  private var changingDisplay: Bool {
    guard let input = session.input, input.privacyScreen != nil else { return false }
    return input.selecting || input.displays == nil
  }

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      HStack {
        Text("Display").font(.headline)
        Spacer()
        Button("Close", systemImage: "xmark") { dismiss() }
          .buttonStyle(.plain).labelStyle(.iconOnly).foregroundStyle(.secondary)
      }
      if let input = session.input {
        if let privacy = input.privacyScreen {
          Divider()
          PrivacyScreenControls(input: input, current: privacy)
          Divider()
        }
        if let catalog = input.displays, !catalog.displays.isEmpty {
          displays(catalog, input: input)
        }
        if input.hasVideo {
          Divider()
          ZoomControls(session: session, controlling: input.controlling)
        }
      }
      Divider()
      Text("Video quality").fontWeight(.medium)
      Picker(
        "Video quality",
        selection: Binding(
          get: { pending ?? session.quality },
          set: { pending = $0 == session.quality ? nil : $0 })
      ) {
        ForEach(DesktopQuality.allCases, id: \.self) { quality in
          Text(String(quality.height) + "p").tag(quality)
        }
      }.pickerStyle(.segmented).labelsHidden().disabled(changingDisplay)
      if let pending {
        Text("Reconnect at \(String(pending.height))p in view-only mode?")
        HStack {
          Spacer()
          Button("Cancel") { self.pending = nil }
          Button("Reconnect") {
            dismiss()
            session.quality = pending
          }.buttonStyle(.borderedProminent).disabled(changingDisplay)
        }
      } else {
        Text("Changing quality reconnects in view-only mode.")
          .font(.caption).foregroundStyle(.secondary)
      }
    }
    .fixedSize(horizontal: false, vertical: true).padding().frame(width: 328)
    .onAppear { session.surface?.suspend() }
  }

  private func displays(_ catalog: ComputerDisplays, input: ComputerInput) -> some View {
    ScrollView(.horizontal) {
      HStack(spacing: 10) {
        ForEach(Array(catalog.displays.enumerated()), id: \.element.id) { index, display in
          let active = display.id == catalog.active
          Button {
            input.select(display.id)
          } label: {
            VStack(alignment: .leading, spacing: 6) {
              HStack {
                Image(systemName: "display")
                Spacer()
                if active { Image(systemName: "checkmark").foregroundStyle(.green) }
              }
              Text("Display \(index + 1)").fontWeight(.medium)
              Text("\(display.width) × \(display.height)").font(.caption).foregroundStyle(
                .secondary)
            }
            .padding(10).frame(width: 138)
            .background(.primary.opacity(active ? 0.05 : 0), in: RoundedRectangle(cornerRadius: 10))
            .overlay {
              RoundedRectangle(cornerRadius: 10).strokeBorder(
                .primary.opacity(active ? 0.45 : 0.15))
            }
            .contentShape(Rectangle())
          }
          .buttonStyle(.plain).accessibilityAddTraits(active ? .isSelected : [])
          .disabled(input.selecting)
        }
      }
    }.fixedSize(horizontal: false, vertical: true)
  }
}
