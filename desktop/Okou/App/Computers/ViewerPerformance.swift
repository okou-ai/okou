import OkouCore
import SwiftUI

@MainActor @Observable
final class ViewerPerformance {
  struct Sample {
    let network: ComputerNetwork
    let fps: Double?
  }

  private(set) var history: [Sample] = []
  @ObservationIgnored private var frames = 0
  @ObservationIgnored private var since = ContinuousClock.now

  func presented() { frames += 1 }

  func record(_ network: ComputerNetwork, video: Bool) {
    let now = ContinuousClock.now
    let seconds = (now - since) / .seconds(1)
    let fps = video && seconds > 0 ? Double(frames) / seconds : nil
    history.append(Sample(network: network, fps: fps))
    if history.count > 30 { history.removeFirst() }
    frames = 0
    since = now
  }

  func reset() {
    history = []
    frames = 0
    since = .now
  }
}

struct ConnectionReadout: View {
  let session: ViewerSession
  @State private var expanded = false

  var body: some View {
    let sample = session.performance.history.last
    Button {
      expanded.toggle()
    } label: {
      HStack(spacing: 6) {
        Image(systemName: "cellularbars")
          .foregroundStyle(tint(sample?.network.rttMs))
        Text(sample?.network.route ?? "—")
        Text(value(sample?.network.rttMs) + " ms")
        if session.mode == .desktop { Image(systemName: "chevron.up").font(.caption2) }
      }.monospacedDigit()
    }
    .buttonStyle(.plain)
    .accessibilityLabel("Connection quality")
    .popover(isPresented: $expanded) {
      ConnectionDetails(session: session)
        .font(.body).lineLimit(nil).foregroundStyle(.primary)
        .onAppear { session.surface?.suspend() }
    }
  }

  private func tint(_ latency: Double?) -> Color {
    guard let latency else { return .secondary }
    return latency > 120 ? .orange : .green
  }
}

private func value(_ number: Double?) -> String {
  number?.formatted(.number.precision(.fractionLength(0))) ?? "—"
}

struct ConnectionDetails: View {
  let session: ViewerSession

  var body: some View {
    let samples = session.performance.history
    VStack(alignment: .leading, spacing: 14) {
      HStack {
        Text("Connection quality").font(.headline)
        Spacer()
        Text("Last 30 seconds").font(.caption).foregroundStyle(.secondary)
      }
      Label(samples.last?.network.route ?? "Measuring…", systemImage: "network")
      Divider()
      chart("Round-trip latency", samples.map(\.network.rttMs), "ms", .blue)
      if session.mode == .desktop {
        chart("Frame rate", samples.map(\.fps), "FPS", .green)
        if let input = session.input, input.hasVideo {
          Divider()
          LabeledContent("Resolution", value: "\(input.format.width) × \(input.format.height)")
          LabeledContent("Quality limit", value: String(session.quality.height) + "p")
        }
        Text("Frame rate can drop to zero when the screen is still.")
          .font(.caption).foregroundStyle(.secondary)
      }
    }.padding().frame(width: 320)
  }

  private func chart(_ title: String, _ series: [Double?], _ unit: String, _ color: Color)
    -> some View
  {
    VStack(alignment: .leading, spacing: 6) {
      HStack {
        Text(title)
        Spacer()
        Text(value(series.last ?? nil) + " " + unit).monospacedDigit().fontWeight(.medium)
      }
      Canvas { context, size in
        let peak = max(1, series.compactMap { $0 }.max() ?? 1)
        var path = Path()
        var start = true
        for (index, point) in series.enumerated() {
          guard let point else {
            start = true
            continue
          }
          let x = size.width * CGFloat(index + 30 - series.count) / 29
          let y = size.height - 2 - (size.height - 4) * CGFloat(point / peak)
          if start {
            path.move(to: CGPoint(x: x, y: y))
          } else {
            path.addLine(to: CGPoint(x: x, y: y))
          }
          start = false
        }
        context.stroke(path, with: .color(color), lineWidth: 2)
      }.frame(height: 48).background(color.opacity(0.07), in: RoundedRectangle(cornerRadius: 6))
    }
  }
}
