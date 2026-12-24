import SwiftUI

extension EnvironmentValues {
  @Entry var chatReadingHeight: CGFloat?
}

/// Limit only the transcript or greeting. The composer follows the keyboard below it.
struct ChatReadingPane: ViewModifier {
  @Environment(\.chatReadingHeight) private var height

  func body(content: Content) -> some View {
    content
      .frame(maxHeight: height, alignment: .top)
      .frame(maxHeight: .infinity, alignment: .top)
  }
}
