import SwiftUI

extension EnvironmentValues {
  /// Whether the new chat has room for one row of covers, not two: the keyboard is up, or the
  /// phone is small.
  @Entry var templateTrayIsCompact = false
}

/// Both hosts present the existing home greeting above their own isolated draft.
struct NewChatHome<Composer: View>: View {
  let greeting: String
  var greetingID = 0
  let dismissKeyboard: () -> Void
  @ViewBuilder let composer: () -> Composer
  /// The room between the title bar and the keyboard, which decides the template rows.
  @State private var isShort = false
  @Environment(\.accessibilityReduceMotion) private var reduceMotion

  var body: some View {
    VStack(spacing: OkouSpace.xxl) {
      Spacer(minLength: 24)
      NewChatGreeting(text: greeting).id(greetingID)
      Spacer(minLength: 24)
    }
    .frame(maxWidth: 440)
    .padding(.horizontal, OkouSpace.xxl)
    .frame(maxWidth: .infinity, minHeight: 0, maxHeight: .infinity)
    .contentShape(Rectangle())
    .onTapGesture(perform: dismissKeyboard)
    .modifier(ChatReadingPane())
    .safeAreaInset(edge: .bottom, spacing: 0) {
      composer()
        .environment(\.templateTrayIsCompact, isShort)
        .modifier(ChatWritingPane())
    }
    .onGeometryChange(for: Bool.self) {
      $0.size.height < OkouControl.templateTrayRoom
    } action: {
      isShort = $0
    }
    // The rows change as the keyboard starts to move. They keep ahead of it both ways, or the
    // taller tray pushes the greeting into the title bar.
    .animation(reduceMotion ? nil : .easeOut(duration: 0.2), value: isShort)
  }
}
