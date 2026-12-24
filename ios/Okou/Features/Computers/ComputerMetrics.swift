import SwiftUI

extension ComputerPath {
  var title: String { direct ? computerText("Direct") : computerText("Relay") }
  var latency: String { "\(milliseconds) ms" }
}

/// Count pictures accepted by the display renderer. Sampling never sends a ping
/// or publishes one Observation change per frame to the SwiftUI hierarchy.
@MainActor @Observable
final class DesktopPerformance {
  struct Sample {
    let time: ContinuousClock.Instant
    let path: ComputerPath?
    let fps: Int
  }

  @ObservationIgnored var path: (@Sendable () -> ComputerPath?)?
  @ObservationIgnored private var pictures = 0
  private(set) var samples: [Sample] = []

  func enqueue() { pictures += 1 }

  func observe() async {
    var previous = ContinuousClock.now
    pictures = 0
    samples.removeAll()
    while !Task.isCancelled {
      do { try await Task.sleep(for: .seconds(1)) } catch { return }
      guard !Task.isCancelled else { return }
      let now = ContinuousClock.now
      let seconds: Double = previous.duration(to: now) / Duration.seconds(1)
      let fps = Int((Double(pictures) / seconds).rounded())
      samples.removeAll { $0.time.duration(to: now) >= .seconds(30) }
      samples.append(Sample(time: now, path: path?(), fps: fps))
      pictures = 0
      previous = now
    }
  }
}

/// Keep the time axis fixed while the first 30 seconds fill in from the right.
struct ComputerTrend: View {
  let points: [Point]
  let color: Color
  var peak: Double = 0

  struct Point {
    let time: ContinuousClock.Instant
    let value: Double
  }

  var body: some View {
    Canvas { context, size in
      guard let last = points.last else { return }
      let high = max(1, peak, points.map(\.value).max() ?? 0)
      var line = Path()
      var previous: CGPoint?
      for point in points {
        let age: Double = point.time.duration(to: last.time) / Duration.seconds(30)
        let x = size.width * (1 - age)
        let y = (size.height - OkouSpace.xs) * (1 - point.value / high) + OkouSpace.two
        let position = CGPoint(x: x, y: y)
        if previous == nil { line.move(to: position) } else { line.addLine(to: position) }
        previous = position
      }
      context.stroke(line, with: .color(color), lineWidth: OkouSpace.two)
      if let end = previous {
        let dot = CGRect(
          x: end.x - OkouSpace.two, y: end.y - OkouSpace.two,
          width: OkouSpace.xs, height: OkouSpace.xs)
        context.fill(Path(ellipseIn: dot), with: .color(color))
      }
    }
    .clipped()
    .accessibilityHidden(true)
  }
}

struct DesktopSignal: View {
  let performance: DesktopPerformance
  let detailed: Bool

  private var path: ComputerPath? { performance.samples.last?.path }
  private var fps: String { performance.samples.last.map { "\($0.fps) FPS" } ?? "— FPS" }
  private var latency: [ComputerTrend.Point] {
    performance.samples.compactMap { sample in
      guard let path = sample.path else { return nil }
      return ComputerTrend.Point(time: sample.time, value: Double(path.milliseconds))
    }
  }

  var body: some View {
    if detailed {
      VStack(spacing: OkouSpace.md) {
        HStack {
          Text(path?.title ?? "—")
          Spacer()
          Text(computerText("Last 30 seconds")).foregroundStyle(OkouColor.mutedForeground)
        }
        chart(
          computerText("Round-trip time"), path?.latency ?? "—", latency, OkouStatusColor.success)
        chart(
          computerText("Display frame rate"), fps,
          performance.samples.map {
            ComputerTrend.Point(time: $0.time, value: Double($0.fps))
          }, OkouStatusColor.running)
      }
    } else {
      HStack(spacing: OkouSpace.sm) {
        VStack(alignment: .leading, spacing: OkouSpace.xs) {
          Label(computerText("Connection quality"), systemImage: "cellularbars")
            .font(.okou(.subheadline).weight(.semibold))
          Text(
            verbatim: [path?.title, path?.latency, fps].compactMap { $0 }.joined(separator: " · ")
          )
          .font(.okou(.caption)).monospacedDigit().foregroundStyle(OkouColor.mutedForeground)
        }
        .layoutPriority(1)
        Spacer(minLength: 0)
        ComputerTrend(points: latency, color: OkouStatusColor.success)
          .frame(maxWidth: 88, maxHeight: OkouSpace.xxxl)
        OkouIcon("chevron-right", size: OkouIconSize.inline)
      }
    }
  }

  private func chart(
    _ title: String, _ current: String, _ data: [ComputerTrend.Point], _ color: Color
  ) -> some View {
    VStack {
      HStack {
        Text(title)
        Spacer()
        Text(verbatim: current).monospacedDigit().fontWeight(.semibold)
      }
      ComputerTrend(points: data, color: color).frame(height: OkouControl.largeHeight)
    }
    .padding(OkouSpace.md)
    .background(OkouColor.nestedFill, in: RoundedRectangle(cornerRadius: OkouRadius.control))
  }
}
