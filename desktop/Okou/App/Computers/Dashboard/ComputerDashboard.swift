import OkouCore
import SwiftUI

struct ComputerDashboard: View {
  let computer: RemoteComputer
  let client: ComputerClient
  let presence: ComputerPresence?
  let loading: Bool
  let visible: Bool
  let revision: UUID
  let refresh: () -> Void
  let identify: (ComputerResources) -> Void

  var body: some View {
    if !computer.reachable(presence) {
      if loading && presence == nil {
        ProgressView("Checking status…")
      } else {
        ContentUnavailableView {
          Label(
            presence?.status == .offline ? "This computer is offline" : "Status unavailable",
            systemImage: "wifi.slash")
        } description: {
          Text("Make sure Okou is online on this computer, then refresh the list.")
        } actions: {
          Button("Refresh", action: refresh)
        }
      }
    } else if !computer.supportsResources {
      ContentUnavailableView(
        "Resource data unavailable", systemImage: "waveform.path.ecg",
        description: Text("This computer doesn’t support resource monitoring."))
    } else {
      LiveResources(
        computer: computer, client: client, visible: visible, revision: revision, identify: identify
      )
    }
  }
}

private struct LiveResources: View {
  let computer: RemoteComputer
  let client: ComputerClient
  let visible: Bool
  let revision: UUID
  let identify: (ComputerResources) -> Void

  private enum StateOfLoad {
    case loading
    case failed(String)
    case ready(ComputerResources)
  }

  @State private var state = StateOfLoad.loading
  @State private var network: ComputerNetwork?
  @State private var traffic = ComputerTraffic()
  @State private var attempt = UUID()

  var body: some View {
    Group {
      switch state {
      case .loading:
        ProgressView("Loading resources…")
      case .failed(let detail):
        VStack(spacing: 12) {
          Image(systemName: "waveform.path.ecg").font(.largeTitle)
          Text(detail).multilineTextAlignment(.center)
          Button("Try again") { attempt = UUID() }
        }.foregroundStyle(.secondary)
      case .ready(let sample):
        ScrollView {
          VStack(spacing: 16) {
            resources(sample)
            networkPanel
          }.monospacedDigit().padding(24)
        }
      }
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity)
    .task(id: visible ? [revision, attempt] : []) { await monitor() }
  }

  private func monitor() async {
    state = .loading
    network = nil
    traffic = ComputerTraffic()
    guard visible, !Task.isCancelled else { return }
    do {
      try await client.monitor(
        computer,
        network: { sample in
          if !Task.isCancelled { network = sample }
        },
        receive: { sample in
          guard !Task.isCancelled else { return }
          if traffic.points.isEmpty { identify(sample) }
          traffic.append(sample)
          state = .ready(sample)
        })
    } catch {
      guard !Task.isCancelled else { return }
      if let failure = error as? ComputerFailure, failure == .denied {
        state = .failed("Access denied. Check your workspace permissions.")
      } else {
        state = .failed("Couldn’t load resource data. Check the connection and try again.")
      }
    }
  }

  private func resources(_ sample: ComputerResources) -> some View {
    HStack(spacing: 14) {
      meter(
        "CPU", symbol: "cpu", color: .teal, value: sample.cpu,
        detail: "\(sample.cores) cores · Load \(number(sample.load))")
      meter(
        "Memory", symbol: "memorychip", color: .blue, value: sample.memory?.percent,
        detail: capacity(sample.memory))
      meter(
        "Disk", symbol: "internaldrive", color: .purple, value: sample.disk?.percent,
        detail: capacity(sample.disk))
    }
  }

  private func capacity(_ value: ComputerResources.Capacity?) -> String {
    guard let value else { return "Unavailable" }
    return "\(size(value.used)) / \(size(value.total))"
  }

  private func meter(
    _ label: String, symbol: String, color: Color, value: Int?, detail: String
  ) -> some View {
    VStack(alignment: .leading, spacing: 10) {
      Label(label, systemImage: symbol).fontWeight(.medium).foregroundStyle(.secondary)
      Text(value.map { "\($0)%" } ?? "—").font(.system(size: 27, weight: .semibold))
      Canvas { context, bounds in
        let step = bounds.width / 40
        for index in 0..<40 {
          let segment = CGRect(x: CGFloat(index) * step, y: 0, width: max(1, step - 2), height: 8)
          let filled = Double(index) < Double(value ?? 0) * 0.4
          context.fill(Path(segment), with: .color(filled ? color : .secondary.opacity(0.18)))
        }
      }.frame(height: 8).accessibilityHidden(true)
      Text(detail).font(.caption).foregroundStyle(.secondary).lineLimit(1)
        .minimumScaleFactor(0.8).help(detail)
    }
    .frame(maxWidth: .infinity, alignment: .leading)
    .dashboardPanel().accessibilityElement(children: .combine)
  }

  private var networkPanel: some View {
    VStack(spacing: 14) {
      HStack {
        Label("Network", systemImage: "network").font(.headline)
        Spacer()
        Text("Last 30 seconds").foregroundStyle(.secondary).font(.callout)
      }
      HStack(spacing: 22) {
        rate("Download", symbol: "arrow.down", color: .blue, value: traffic.points.last?.download)
        rate("Upload", symbol: "arrow.up", color: .teal, value: traffic.points.last?.upload)
        Spacer(minLength: 0)
      }
      chart
      Divider()
      HStack(spacing: 10) {
        Label("This Mac", systemImage: "laptopcomputer").fixedSize()
        rule
        Text(network?.route ?? "—").fixedSize()
        rule
        Label(computer.name, systemImage: "display").lineLimit(1).layoutPriority(1)
        if let ms = network?.rttMs {
          Divider().frame(height: 16)
          Image(systemName: "cellularbars").foregroundStyle(ms > 120 ? Color.orange : .green)
          Text("\(ms, format: .number.precision(.fractionLength(0))) ms")
            .fixedSize().help("Round-trip latency")
        }
      }.font(.callout)
    }.dashboardPanel()
  }

  private var rule: some View {
    Canvas { context, bounds in
      var line = Path()
      line.move(to: CGPoint(x: 0, y: 1))
      line.addLine(to: CGPoint(x: bounds.width, y: 1))
      context.stroke(
        line, with: .color(.secondary.opacity(0.5)),
        style: StrokeStyle(lineWidth: 1, dash: [2, 3]))
    }.frame(minWidth: 8, maxWidth: .infinity).frame(height: 2)
  }

  private func rate(_ title: String, symbol: String, color: Color, value: Double?) -> some View {
    HStack(spacing: 6) {
      Image(systemName: symbol).foregroundStyle(color)
      Text(title).foregroundStyle(.secondary)
      Text(value.map { "\(size($0))/s" } ?? "—").fontWeight(.semibold)
    }.font(.callout)
  }

  private var chart: some View {
    let points = traffic.points
    let peak = max(1, points.map { max($0.upload, $0.download) }.max() ?? 0)
    return HStack(alignment: .top, spacing: 8) {
      VStack(alignment: .trailing, spacing: 0) {
        Text("\(size(peak))/s")
        Spacer()
        Text("\(size(peak / 2))/s")
        Spacer()
        Text("0")
      }.frame(height: 106)
      VStack(spacing: 6) {
        Canvas { context, bounds in
          guard let end = points.last?.time else { return }
          let height = bounds.height - 12
          for y in [6.0, 6 + height / 2, 6 + height] {
            var line = Path()
            line.move(to: CGPoint(x: 0, y: y))
            line.addLine(to: CGPoint(x: bounds.width, y: y))
            context.stroke(
              line, with: .color(.secondary.opacity(0.24)),
              style: StrokeStyle(lineWidth: 1, dash: [3, 3]))
          }
          for download in [true, false] {
            let color: Color = download ? .blue : .teal
            var curve = Path()
            var first = CGPoint.zero
            var last = CGPoint.zero
            for (index, point) in points.enumerated() {
              let age = point.time.duration(to: end) / .seconds(30)
              let speed = download ? point.download : point.upload
              last = CGPoint(
                x: 3 + max(0, bounds.width - 6) * (1 - age),
                y: 6 + height * (1 - speed / peak))
              if index == 0 {
                curve.move(to: last)
                first = last
              } else {
                curve.addLine(to: last)
              }
            }
            context.stroke(curve, with: .color(color), lineWidth: 1.75)
            curve.addLine(to: CGPoint(x: last.x, y: 6 + height))
            curve.addLine(to: CGPoint(x: first.x, y: 6 + height))
            context.fill(curve, with: .color(color.opacity(0.09)))
            context.fill(
              Path(ellipseIn: CGRect(x: last.x - 3, y: last.y - 3, width: 6, height: 6)),
              with: .color(color))
          }
        }.frame(height: 106)
        HStack {
          Text("30s ago")
          Spacer()
          Text("20s")
          Spacer()
          Text("10s")
          Spacer()
          Text("Now")
        }
      }
    }.font(.caption2).foregroundStyle(.secondary).accessibilityHidden(true)
  }

  private func number(_ value: Double) -> String {
    value.formatted(.number.precision(.fractionLength(0...1)))
  }

  private func size(_ bytes: Double) -> String {
    var value = bytes
    var unit = "B"
    for next in ["KiB", "MiB", "GiB", "TiB"] where value >= 1024 {
      value /= 1024
      unit = next
    }
    return "\(number(value)) \(unit)"
  }
}

extension View {
  fileprivate func dashboardPanel() -> some View {
    padding(16).overlay { RoundedRectangle(cornerRadius: 12).stroke(.quaternary) }
  }
}
