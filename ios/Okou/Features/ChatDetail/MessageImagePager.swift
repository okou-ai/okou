import SwiftUI

struct MessageImageNavigation {
  let index: Int
  let count: Int
  let cover: (Int) -> UIImage?
  let select: (Int) -> Void
}

extension EnvironmentValues {
  @Entry var imagePreviewZoomChanged: (@MainActor (Bool) -> Void)?
}

struct MessageImageNavigationButtons: View {
  let navigation: MessageImageNavigation

  var body: some View {
    Button {
      navigation.select(navigation.index - 1)
    } label: {
      OkouToolbarIcon("chevron-left")
    }
    .accessibilityLabel("Previous image")
    .disabled(navigation.index == 0)
    Button {
      navigation.select(navigation.index + 1)
    } label: {
      OkouToolbarIcon("chevron-right")
    }
    .accessibilityLabel("Next image")
    .disabled(navigation.index + 1 == navigation.count)
  }
}

/// The page strip belongs to the open gallery. Only the selected page mounts an original reader.
struct MessageImagePager<Content: View>: View {
  let navigation: MessageImageNavigation
  @ViewBuilder let content: () -> Content
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @State private var position: Int?
  @State private var phase = ScrollPhase.idle
  @State private var zoomedPage: Int?

  init(navigation: MessageImageNavigation, @ViewBuilder content: @escaping () -> Content) {
    self.navigation = navigation
    self.content = content
    _position = State(initialValue: navigation.index)
  }

  // The pager can first appear after the original loads, before the lazy stack
  // has a scroll target for the selected image. Each page fills one viewport.
  private var initialAnchor: UnitPoint {
    guard navigation.count > 1 else { return .leading }
    return UnitPoint(x: CGFloat(navigation.index) / CGFloat(navigation.count - 1), y: 0.5)
  }

  var body: some View {
    ScrollView(.horizontal) {
      LazyHStack(spacing: 0) {
        ForEach(0..<navigation.count, id: \.self) { index in
          Group {
            if index == navigation.index {
              content()
                .environment(\.imagePreviewZoomChanged) { zoomChanged($0, on: index) }
            } else if let image = navigation.cover(index) {
              Image(uiImage: image).resizable().scaledToFit()
            } else {
              ProgressView()
            }
          }
          .frame(maxWidth: .infinity, maxHeight: .infinity)
          .containerRelativeFrame(.horizontal)
          .accessibilityHidden(index != navigation.index)
        }
      }
      .scrollTargetLayout()
    }
    .scrollIndicators(.hidden)
    .defaultScrollAnchor(initialAnchor, for: .initialOffset)
    .scrollTargetBehavior(.viewAligned(limitBehavior: .alwaysByOne))
    .scrollPosition(id: $position, anchor: .center)
    .scrollDisabled(zoomedPage == navigation.index)
    .onScrollPhaseChange { _, nextPhase in scrollingChanged(to: nextPhase) }
    .onChange(of: position) { _, index in
      // Scrolling without animation can land without changing phase.
      if phase == .idle { selectVisiblePage(index) }
    }
    .onChange(of: navigation.index) { _, index in
      zoomedPage = nil
      if position != index {
        withAnimation(reduceMotion ? nil : OkouMotion.transition) { position = index }
      }
    }
  }

  private func zoomChanged(_ ownsPan: Bool, on index: Int) {
    if ownsPan {
      zoomedPage = index
    } else if zoomedPage == index {
      zoomedPage = nil
    }
  }

  private func scrollingChanged(to nextPhase: ScrollPhase) {
    phase = nextPhase
    if nextPhase == .idle { selectVisiblePage(position) }
  }

  private func selectVisiblePage(_ index: Int?) {
    guard let index, (0..<navigation.count).contains(index), index != navigation.index else {
      return
    }
    navigation.select(index)
  }
}
