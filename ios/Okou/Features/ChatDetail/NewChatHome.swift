import SwiftUI

/// Both hosts present the existing home greeting above their own isolated draft.
struct NewChatHome<Composer: View>: View {
  let greeting: String
  var greetingID = 0
  let dismissKeyboard: () -> Void
  @ViewBuilder let composer: () -> Composer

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
      composer().modifier(ChatWritingPane())
    }
  }
}
