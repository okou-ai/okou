import OkouCore
import SwiftUI

struct ComputerDashboard: View {
  let computer: RemoteComputer
  let client: ComputerClient
  let visible: Bool
  let revision: UUID

  private enum StateOfLoad {
    case loading, verify
    case failed(String)
    case ready(ComputerResources)
  }

  @State private var state = StateOfLoad.loading
  @State private var network: ComputerNetwork?
  @State private var traffic = ComputerTraffic()
  @State private var attempt = UUID()
  @State private var verify = false

  var body: some View {
    Group {
      switch state {
      case .loading:
        ProgressView("Loading resources…")
      case .verify:
        message("Verify access to view resources", action: "Verify access") {
          verify = true
          attempt = UUID()
        }
      case .failed(let detail):
        message(detail, action: "Try again") { attempt = UUID() }
      case .ready(let sample):
        ScrollView {
          VStack(spacing: 16) {
            HStack {
              let host: String? = sample.host.flatMap { $0 == computer.name ? nil : $0 }
              Text([sample.os, host].compactMap { $0 }.joined(separator: " · ")).lineLimit(1)
              Spacer()
              if let ms = network?.rttMs {
                Label(
                  "\(ms, format: .number.precision(.fractionLength(0))) ms", systemImage: "timer"
                )
                .help("Round-trip latency")
              }
              Label("\(sample.cpu)%", systemImage: "cpu").help("CPU usage")
              if let memory = sample.memory {
                Label("\(memory.percent)%", systemImage: "memorychip").help("Memory usage")
              }
            }.foregroundStyle(.secondary).font(.callout)
            resources(sample)
            networkPanel
          }.monospacedDigit().padding(1)
        }
      }
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity)
    .task(id: visible ? [revision, attempt] : []) { await monitor() }
  }

  private func message(_ title: String, action: String, perform: @escaping () -> Void) -> some View
  {
    VStack(spacing: 12) {
      Image(systemName: "waveform.path.ecg").font(.largeTitle)
      Text(title).multilineTextAlignment(.center)
      Button(action, action: perform)
    }.foregroundStyle(.secondary)
  }

  private func monitor() async {
    state = .loading
    network = nil
    traffic = ComputerTraffic()
    let explicit = verify
    verify = false
    guard visible, !Task.isCancelled else { return }
    do {
      try await client.monitor(
        computer, verify: explicit,
        network: { sample in
          if !Task.isCancelled { network = sample }
        },
        receive: { sample in
          guard !Task.isCancelled else { return }
          traffic.append(sample)
          state = .ready(sample)
        })
    } catch {
      guard !Task.isCancelled else { return }
      if error is DashboardAccess || error is CancellationError {
        state = .verify
      } else if let failure = error as? ComputerFailure, failure == .denied {
        state = .failed("Access denied. Check your workspace permissions.")
      } else {
        state = .failed("Couldn’t load resource data. Check the connection and try again.")
      }
    }
  }

  private func resources(_ sample: ComputerResources) -> some View {
    VStack(spacing: 18) {
      meter(
        "CPU", symbol: "cpu", color: .green, value: sample.cpu,
        detail: "\(sample.cores) cores · Load \(number(sample.load))")
      if let memory = sample.memory {
        meter(
          "Memory", symbol: "memorychip", color: .blue, value: memory.percent,
          detail: "\(size(memory.used)) / \(size(memory.total))")
      }
      if let disk = sample.disk {
        meter(
          "Disk", symbol: "internaldrive", color: .secondary, value: disk.percent,
          detail: "\(size(disk.used)) / \(size(disk.total))")
      }
    }
    .dashboardPanel()
  }

  private func meter(
    _ label: String, symbol: String, color: Color, value: Int, detail: String
  ) -> some View {
    VStack(spacing: 7) {
      HStack(spacing: 12) {
        Label(label, systemImage: symbol).fontWeight(.medium)
        Spacer()
        Text(detail).foregroundStyle(.secondary)
        Text("\(value)%").fontWeight(.medium).frame(minWidth: 40, alignment: .trailing)
      }
      ProgressView(value: Double(value), total: 100).tint(color)
        .accessibilityLabel(label).accessibilityValue("\(value)%")
    }
  }

  private var networkPanel: some View {
    VStack(spacing: 16) {
      HStack {
        Label("Network", systemImage: "network").fontWeight(.medium)
        Spacer()
        Text("Last 30 seconds").foregroundStyle(.secondary).font(.callout)
      }
      HStack(spacing: 10) {
        Label("This Mac", systemImage: "laptopcomputer").fixedSize()
        rule
        Text(network?.route ?? "—").fixedSize()
        rule
        Label(computer.name, systemImage: "display").lineLimit(1).layoutPriority(1)
      }.font(.callout)
      HStack(spacing: 24) {
        rate("Upload", symbol: "arrow.up", color: .green, values: \.upload)
        rate("Download", symbol: "arrow.down", color: .blue, values: \.download)
      }
    }.dashboardPanel()
  }

  private var rule: some View {
    Canvas { context, bounds in
      var line = Path()
      line.move(to: CGPoint(x: 0, y: 1))
      line.addLine(to: CGPoint(x: bounds.width, y: 1))
      context.stroke(
        line, with: .color(.secondary.opacity(0.5)),
        style: StrokeStyle(lineWidth: 1.5, dash: [2, 3]))
    }.frame(minWidth: 8, maxWidth: .infinity).frame(height: 2)
  }

  private func rate(
    _ title: String, symbol: String, color: Color, values: KeyPath<ComputerTraffic.Point, Double>
  ) -> some View {
    let points = traffic.points
    let speeds = points.map { $0[keyPath: values] }
    return VStack(spacing: 8) {
      HStack {
        Label(title, systemImage: symbol).foregroundStyle(.secondary)
        Spacer()
        if let current = speeds.last { Text("\(size(current))/s").fontWeight(.medium) }
      }.font(.callout)
      Canvas { context, bounds in
        guard let end = points.last?.time, let peak = speeds.max() else { return }
        let height = max(0, bounds.height - 8)
        for y in [4.0, 4 + height / 2, 4 + height] {
          var line = Path()
          line.move(to: CGPoint(x: 0, y: y))
          line.addLine(to: CGPoint(x: bounds.width, y: y))
          context.stroke(
            line, with: .color(.secondary.opacity(0.24)),
            style: StrokeStyle(lineWidth: 1, dash: [3, 3]))
        }
        var curve = Path()
        var first = CGPoint.zero
        var last = CGPoint.zero
        for (index, point) in points.enumerated() {
          let age = point.time.duration(to: end) / .seconds(30)
          last = CGPoint(
            x: 3 + max(0, bounds.width - 6) * (1 - age),
            y: 4 + height * (1 - speeds[index] / max(1, peak)))
          if index == 0 {
            curve.move(to: last)
            first = last
          } else {
            curve.addLine(to: last)
          }
        }
        context.stroke(curve, with: .color(color), lineWidth: 1.75)
        curve.addLine(to: CGPoint(x: last.x, y: 4 + height))
        curve.addLine(to: CGPoint(x: first.x, y: 4 + height))
        context.fill(curve, with: .color(color.opacity(0.1)))
        context.fill(
          Path(ellipseIn: CGRect(x: last.x - 3, y: last.y - 3, width: 6, height: 6)),
          with: .color(color))
      }.frame(height: 56).accessibilityHidden(true)
    }.frame(maxWidth: .infinity)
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
    padding(18).overlay { RoundedRectangle(cornerRadius: 12).stroke(.quaternary) }
  }
}
