import SwiftUI

/// A single snapshot in window coordinates. A keyboard changes the editor's available
/// space, never the choice of navigation stack or columns.
struct WorkspaceDisplay {
  var regular = false
  var barEdge: HorizontalEdge?
  var division: CGRect?
  var cameraClearance: CGFloat = 0
  #if DEBUG || STAGING
    static let isSizePreview = ProcessInfo.processInfo.arguments.contains("--workspace-sizes")
    var previewInsets = UIEdgeInsets.zero
  #endif

  // The status area is on the side in this orientation. Horizontal controls still
  // need a margin above their glass even though there is no top status bar.
  var headerMargin: CGFloat {
    barEdge == nil ? 0 : OkouControl.pageInset
  }

  var readingHeight: CGFloat? {
    guard let division, division.width > division.height, division.minY > 0 else { return nil }
    return division.minY
  }
}

extension EnvironmentValues {
  @Entry var workspaceDisplay = WorkspaceDisplay()

  fileprivate var workspaceBarEdge: HorizontalEdge? {
    if #available(iOS 27.1, *) { return toolbarVerticalEdge }
    return nil
  }
}

struct WorkspaceDisplayReader: ViewModifier {
  @Environment(\.horizontalSizeClass) private var sizeClass
  @Environment(\.workspaceBarEdge) private var barEdge

  func body(content: Content) -> some View {
    #if DEBUG || STAGING
      if WorkspaceDisplay.isSizePreview {
        WorkspaceSizePreview { content }
      } else {
        measured(content)
      }
    #else
      measured(content)
    #endif
  }

  private func measured(_ content: Content) -> some View {
    GeometryReader { proxy in
      content.environment(\.workspaceDisplay, display(in: proxy))
    }
    .ignoresSafeArea()
  }

  private func display(in proxy: GeometryProxy) -> WorkspaceDisplay {
    var display = WorkspaceDisplay(regular: sizeClass == .regular, barEdge: barEdge)
    if #available(iOS 27.1, *) {
      // The column frames below are UIKit coordinates, including for right-to-left locales.
      display.division =
        proxy.reservedRegions(kind: .division, layoutDirectionBehavior: .fixed)
        .first?.frame
      if let barEdge {
        display.cameraClearance =
          proxy.reservedRegions(kind: .occlusion).map(\.frame)
          .filter { ($0.midX < proxy.size.width / 2) == (barEdge == .leading) }
          .map(\.maxY).max() ?? 0
      }
    }
    return display
  }
}
