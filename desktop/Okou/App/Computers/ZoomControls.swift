import OkouCore
import SwiftUI

struct ZoomControls: View {
  let session: ViewerSession
  let controlling: Bool
  @Environment(\.dismiss) private var dismiss

  private var factor: CGFloat {
    switch session.viewport.scale {
    case .fit: 1
    case .actual: session.surface?.mapping?.actual ?? 1
    case .zoom(let value): value
    }
  }

  private var label: String {
    let actual = session.surface?.mapping?.actual ?? 1
    let scale = session.viewport.scale == .actual ? 1 : factor / actual
    return Double(scale).formatted(.percent.precision(.fractionLength(0)))
  }

  var body: some View {
    Text("Zoom").fontWeight(.medium)
    HStack(spacing: 8) {
      Button("Zoom out", systemImage: "minus") { zoom(.zoom(factor - 0.25)) }
        .labelStyle(.iconOnly).help("Zoom out (⌘ −)").disabled(factor <= 1)
      Text(label).monospacedDigit().frame(minWidth: 46)
      Button("Zoom in", systemImage: "plus") { zoom(.zoom(factor + 0.25)) }
        .labelStyle(.iconOnly).help("Zoom in (⌘ +)").disabled(factor >= 5)
      Spacer()
      Button("Fit") { zoom(.fit) }.help("Fit to window (⌘ 0)")
        .disabled(session.viewport.scale == .fit)
      Button("1:1") { zoom(.actual) }.help("Actual size (⌘ 1)")
        .disabled(session.viewport.scale == .actual)
    }
    Slider(
      value: Binding(
        get: { min(5, max(1, Double(factor))) },
        set: { zoom(.zoom(CGFloat($0))) }), in: 1...5
    ).accessibilityLabel("Window zoom").accessibilityValue(label)
    if controlling && session.canPan {
      Button(
        session.hand ? "Resume input" : "Pan without sending input", systemImage: "hand.raised"
      ) {
        session.hand.toggle()
        dismiss()
        if !session.hand { session.resumeInput() }
      }.buttonStyle(.borderless)
    } else {
      Text(
        controlling
          ? "Pinch to zoom. Use Pan to move without sending input."
          : "Drag to pan when zoomed in, or use the map to move across the screen."
      )
      .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
    }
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
        .onAppear { session.canPan = true }
        .onDisappear {
          session.canPan = false
          session.hand = false
        }
      }
    }
  }
}
