#if DEBUG
  import SwiftUI

  /// Native previews of the production sync feedback, without starting authenticated services.
  struct ChatSyncStatusGallery: View {
    @State private var updateState: ChatSynchronizationState? = .updateFailed

    var body: some View {
      ScrollView {
        VStack(alignment: .leading, spacing: OkouSpace.xxl) {
          Text(verbatim: "Chat refresh")
            .font(.okou(.headline))
          ChatSyncStatusView(state: updateState, dismiss: { updateState = nil }) {
            updateState = nil
          }

          Button {
            updateState = .updateFailed
          } label: {
            Text(verbatim: "Show failure")
          }
          .buttonStyle(.bordered)
        }
        .padding(OkouControl.pageInset)
      }
      .background(OkouColor.background)
      .navigationTitle(Text(verbatim: "Chat sync feedback"))
    }
  }
#endif
