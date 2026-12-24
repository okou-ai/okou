import SwiftUI

/// Keep the reading surface above a horizontal fold. Its sibling composer still follows
/// the keyboard in the lower pane. Read the whole available height, outside the padding,
/// so that moving the transcript doesn't feed a different fold position back into layout.
struct ChatReadingPane: ViewModifier {
  @State private var belowFold: CGFloat = 0

  func body(content: Content) -> some View {
    content
      .padding(.bottom, belowFold)
      .onGeometryChange(for: CGFloat.self) { proxy in
        guard #available(iOS 27.1, *),
          let fold = proxy.reservedRegions(kind: .division).first?.frame,
          fold.width > fold.height, fold.minY > 0
        else { return 0 }
        return max(0, proxy.size.height - fold.minY)
      } action: {
        belowFold = $0
      }
  }
}
