import SwiftUI

struct DisconnectedViewer<Navigation: View, ExitFullScreen: View>: View {
  let name: String
  let error: String
  let isStandalone: Bool
  let navigation: Navigation?
  let exitFullScreen: ExitFullScreen?
  let disconnect: () -> Void
  let reconnect: () -> Void

  var body: some View {
    VStack(spacing: 0) {
      if let navigation, !isStandalone || exitFullScreen != nil {
        HStack {
          navigation
          Spacer()
          exitFullScreen
        }
        .buttonStyle(.plain).padding(.horizontal, 14).frame(height: 56)
        Divider()
      }
      ContentUnavailableView {
        Label("Disconnected from \(name)", systemImage: "wifi.slash")
      } description: {
        Text(error)
      } actions: {
        Button("Dashboard", action: disconnect)
        Button("Reconnect", action: reconnect).buttonStyle(.borderedProminent)
      }
      .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
  }
}
