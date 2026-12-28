#if DEBUG || STAGING
  import SwiftUI

  /// On-demand layout review on a single-screen phone. Only the proposed size and display
  /// regions are fixtures. The signed-in workspace and its navigation hosts stay live.
  struct WorkspaceSizePreview<Content: View>: View {
    @ViewBuilder let content: () -> Content
    @State private var pose = Pose.open

    private enum Pose: String, CaseIterable {
      case closed = "Closed"
      case open = "Open"
      case book = "Book"
      case tall = "Tall"
      case laptop = "Laptop"
      case split = "Split"

      var size: CGSize {
        switch self {
        case .closed: CGSize(width: 466, height: 678)
        case .open, .book: CGSize(width: 951, height: 669)
        case .tall, .laptop: CGSize(width: 669, height: 951)
        case .split: CGSize(width: 469, height: 669)
        }
      }

      var display: WorkspaceDisplay {
        var display = WorkspaceDisplay(regular: self != .closed && self != .split)
        display.previewInsets.bottom = 34
        if self != .tall && self != .laptop {
          display.barEdge = self == .split ? .leading : .trailing
          display.cameraClearance = self == .closed ? 174 : 124
          if self == .split {
            display.previewInsets.left = 84
          } else {
            display.previewInsets.right = 84
          }
        }
        if self == .book {
          display.division = CGRect(x: 469, y: 0, width: 13, height: size.height)
        } else if self == .laptop {
          display.division = CGRect(x: 0, y: 469, width: size.width, height: 13)
        }
        return display
      }
    }

    var body: some View {
      VStack(spacing: OkouSpace.md) {
        Text(verbatim: "Workspace preview · \(Int(pose.size.width)) × \(Int(pose.size.height)) pt")
          .font(.caption.monospacedDigit())
        GeometryReader { proxy in
          let size = pose.size
          let scale = min(proxy.size.width / size.width, proxy.size.height / size.height)
          content()
            .environment(\.workspaceDisplay, pose.display)
            .frame(width: size.width, height: size.height)
            .clipped()
            .scaleEffect(scale)
            .position(x: proxy.size.width / 2, y: proxy.size.height / 2)
        }
        Picker("Window", selection: $pose) {
          ForEach(Pose.allCases, id: \.self) { value in
            Text(verbatim: value.rawValue).tag(value)
          }
        }
        .pickerStyle(.segmented)
        .padding(.horizontal, OkouSpace.sm)
      }
      .background(Color(uiColor: .secondarySystemBackground))
    }
  }
#endif
