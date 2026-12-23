import OkouCore
import SwiftUI

struct ZoomControls: View {
  let session: ViewerSession
  let controlling: Bool
  @State private var expanded = false

  private var factor: CGFloat {
    if case .zoom(let value) = session.viewport.scale { return value }
    return session.surface?.mapping?.factor ?? 1
  }

  private var label: String {
    switch session.viewport.scale {
    case .fit: "Fit"
    case .actual: "1:1"
    case .zoom(let value): Double(value).formatted(.percent.precision(.fractionLength(0)))
    }
  }

  var body: some View {
    HStack(spacing: 10) {
      Button("Zoom out", systemImage: "minus") { zoom(.zoom(factor - 0.25)) }
        .labelStyle(.iconOnly).help("Zoom out (⌘ −)").disabled(factor <= 1)
      Button {
        expanded.toggle()
      } label: {
        HStack(spacing: 3) {
          Text(label).monospacedDigit()
          Image(systemName: "chevron.down")
        }.frame(width: 52)
      }
      .accessibilityLabel("Zoom").accessibilityValue(label)
      .popover(isPresented: $expanded) {
        VStack(alignment: .leading, spacing: 12) {
          Text("Window zoom").font(.headline)
          Slider(
            value: Binding(
              get: { min(5, max(1, Double(factor))) },
              set: { zoom(.zoom(CGFloat($0))) }), in: 1...5
          ).accessibilityLabel("Window zoom")
          HStack {
            Button("Fit to window") { zoom(.fit) }
            Button("Actual size · 1:1") { zoom(.actual) }
          }.buttonStyle(.bordered)
          Text("Pinch to zoom. Use the hand tool to pan while controlling.")
            .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
        }.padding().frame(width: 270)
      }
      Button("Zoom in", systemImage: "plus") { zoom(.zoom(factor + 0.25)) }
        .labelStyle(.iconOnly).help("Zoom in (⌘ +)").disabled(factor >= 5)
      Divider().frame(height: 14)
      if session.viewport.scale != .fit {
        Button("Fit") { zoom(.fit) }.help("Fit to window (⌘ 0)")
      }
      if session.viewport.scale != .actual {
        Button("1:1") { zoom(.actual) }.help("Actual size (⌘ 1)")
      }
      if controlling {
        Button("Pan", systemImage: session.hand ? "hand.raised.fill" : "hand.raised") {
          session.hand.toggle()
          session.surface?.focus()
        }.labelStyle(.iconOnly).help("Pan without sending input")
      }
    }.buttonStyle(.plain)
  }

  private func zoom(_ scale: DesktopViewport.Scale) {
    session.surface?.zoom(scale)
  }
}

struct ViewportMap: View {
  let session: ViewerSession
  let format: DesktopFormat
  @Environment(\.displayScale) private var backing

  var body: some View {
    GeometryReader { proxy in
      let pixels = CGSize(width: format.width, height: format.height)
      let layout = session.viewport.layout(in: proxy.size, pixels: pixels, backing: backing)
      if layout.cropped {
        let scale = min(144 / pixels.width, 100 / pixels.height)
        let w = pixels.width * scale
        let h = pixels.height * scale
        let rect = layout.visible
        ZStack(alignment: .topLeading) {
          Color.black.opacity(0.6)
          Rectangle().fill(.white.opacity(0.22)).border(.white)
            .frame(width: rect.width * w, height: rect.height * h)
            .offset(x: rect.minX * w, y: rect.minY * h)
        }
        .frame(width: w, height: h).border(.white.opacity(0.6))
        .gesture(
          DragGesture(minimumDistance: 0).onChanged { event in
            let point = event.location
            session.viewport.move(
              dx: proxy.size.width / 2 - layout.frame.minX - point.x / w * layout.frame.width,
              dy: proxy.size.height / 2 - layout.frame.maxY + point.y / h * layout.frame.height,
              in: layout)
          }
        )
        .padding().frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
      }
    }
  }
}
