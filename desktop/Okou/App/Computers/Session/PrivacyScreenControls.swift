import OkouCore
import SwiftUI

struct PrivacyScreenControls: View {
  let input: ComputerInput
  let current: PrivacyScreen

  var body: some View {
    VStack(alignment: .leading, spacing: 10) {
      Toggle(
        isOn: Binding(
          get: { current.enabled },
          set: { input.setPrivacyScreen($0 ? input.lastPrivacyScreen : .off) })
      ) {
        Label("Privacy screen", systemImage: "checkmark.shield").fontWeight(.medium)
      }
      .toggleStyle(.switch)
      HStack(spacing: 10) {
        ForEach(PrivacyScreen.allCases.filter(\.enabled), id: \.self) { style in
          Button {
            input.setPrivacyScreen(style)
          } label: {
            RoundedRectangle(cornerRadius: 7)
              .fill(Color(nsColor: style.background))
              .overlay {
                if let image = style.illustration(in: .main) {
                  Image(nsImage: image).resizable().scaledToFit().padding(3)
                }
              }
              .overlay {
                if style == current {
                  RoundedRectangle(cornerRadius: 10).inset(by: -3)
                    .stroke(.primary, lineWidth: 2)
                }
              }
              .frame(height: 39)
          }
          .buttonStyle(.plain)
          .help(style.name)
          .accessibilityLabel(style.name)
          .accessibilityAddTraits(style == current ? .isSelected : [])
        }
      }
      .padding(.horizontal, 3)
      if let notice = input.privacyNotice {
        Text(notice).foregroundStyle(.secondary)
      } else if input.pendingPrivacy != nil {
        Text("Waiting for the remote Mac…").foregroundStyle(.secondary)
      } else if current.enabled {
        Text("macOS dialogs may appear over the cover. The local keyboard and mouse still work.")
          .foregroundStyle(.secondary)
      } else {
        Text("Choose a screen to turn on privacy.").foregroundStyle(.secondary)
      }
    }
    .font(.callout)
    .disabled(input.pendingPrivacy != nil)
  }
}
