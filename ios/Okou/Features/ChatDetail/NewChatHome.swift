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
  /// Whether the greeting has had its place. The first layout has no height yet, and coming from
  /// there is no movement to show.
  @State private var isPlaced = false
  @Environment(\.accessibilityReduceMotion) private var reduceMotion

  var body: some View {
    GeometryReader { room in
      VStack(spacing: OkouSpace.xxl) {
        Spacer(minLength: 24)
        NewChatGreeting(text: greeting).id(greetingID)
        Spacer(minLength: 24)
      }
      .frame(maxWidth: 440)
      .padding(.horizontal, OkouSpace.xxl)
      .frame(width: room.size.width, height: room.size.height)
      // The composer animates only its own parts. The greeting follows its height, in the same
      // frame, and keeps to the keyboard's motion when that is what moves it.
      .transaction(value: room.safeAreaInsets.bottom, followComposer)
    }
    .onGeometryChange(for: Bool.self) {
      $0.size.height > 0
    } action: {
      if $0 { isPlaced = true }
    }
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

  private func followComposer(_ transaction: inout Transaction) {
    guard isPlaced, !reduceMotion, transaction.animation == nil else { return }
    transaction.animation = OkouMotion.disclosure
  }
}
