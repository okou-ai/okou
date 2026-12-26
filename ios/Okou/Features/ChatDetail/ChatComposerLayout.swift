import SwiftUI

extension EnvironmentValues {
  /// In a constrained sheet the editor can scroll to keep the toolbar above the keyboard.
  @Entry var composerFitsAvailableHeight = false
}

/// Composer notices, native input and spacing stay identical in each host.
struct ChatComposerLayout<Notices: View, Input: View>: View {
  @Environment(\.composerFitsAvailableHeight) private var fitsAvailableHeight
  let isExpanded: Bool
  var isInset = true
  @ViewBuilder let notices: () -> Notices
  @ViewBuilder let input: () -> Input

  var body: some View {
    VStack(alignment: .leading, spacing: OkouSpace.sm) {
      notices()
      input()
    }
    .padding(.horizontal, isInset ? OkouControl.pageInset : 0)
    .padding(.top, OkouSpace.sm)
    .padding(.bottom, isExpanded ? OkouSpace.sm : OkouSpace.six)
    .fixedSize(horizontal: false, vertical: !fitsAvailableHeight)
  }
}
