import SwiftUI

extension EnvironmentValues {
  @Entry var chatReadingHeight: CGFloat?
  @Entry var chatFold: ChatFold?
}

/// Coordinates are local to the chat host, whose bottom follows the system keyboard.
struct ChatFold: Equatable {
  let top: CGFloat
  let bottom: CGFloat
  let writingHeight: CGFloat

  init(region: CGRect, height: CGFloat) {
    top = max(0, region.minY)
    bottom = region.maxY
    writingHeight = max(0, height - region.maxY)
  }

  // When typing leaves little room below the fold, return navigation to the top.
  var hasRoomForControls: Bool {
    writingHeight >= OkouControl.minimumTarget + OkouSpace.md * 2 + OkouControl.largeHeight * 3
  }
}

/// Put the editor near the fold while the keyboard is hidden. When the usable lower
/// pane gets shorter than the editor, its bottom stays attached to the keyboard.
struct ChatWritingPane: ViewModifier {
  @Environment(\.chatFold) private var fold

  func body(content: Content) -> some View {
    let controls =
      fold?.hasRoomForControls == true ? OkouControl.minimumTarget + OkouSpace.md * 2 : 0
    content
      .padding(.top, controls)
      .frame(minHeight: fold?.writingHeight, alignment: .top)
  }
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
