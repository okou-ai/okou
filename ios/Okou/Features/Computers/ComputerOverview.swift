import SwiftUI

struct ComputerOverview: View {
  let resources: RemoteDeviceResources
  let deviceID: UUID
  let connectionID: UUID
  @Environment(\.scenePhase) private var scenePhase
  @Environment(\.dynamicTypeSize) private var typeSize
  @State private var sample: ComputerResources?
  @State private var path: ComputerPath?
  @State private var traffic = ComputerTraffic()
  @State private var failed = false
  @State private var attempt = UUID()

  var body: some View {
    Section {
      if failed {
        Button(computerText("Try again")) { attempt = UUID() }
      } else if let sample {
        let layout =
          typeSize.isAccessibilitySize
          ? AnyLayout(VStackLayout(spacing: OkouSpace.md))
          : AnyLayout(HStackLayout(alignment: .top, spacing: OkouSpace.md))
        layout {
          meter("CPU", sample.cpu, "\(sample.cores) " + computerText("cores"))
          meter(computerText("Memory"), sample.memory?.percent, capacity(sample.memory))
          meter(computerText("Disk"), sample.disk?.percent, capacity(sample.disk))
        }
        .accessibilityIdentifier("computer-resource-meters")
        network(sample)
      } else {
        ProgressView().frame(maxWidth: .infinity)
      }
    } header: {
      Text(computerText("Live usage")).okouSectionHeader()
    } footer: {
      if failed { Text(computerText("Couldn’t load resource usage.")) }
    }
    .task(id: scenePhase == .active ? attempt : nil) {
      guard scenePhase == .active else { return }
      await monitor()
    }
  }

  private func monitor() async {
    failed = false
    sample = nil
    traffic = ComputerTraffic()
    do {
      #if DEBUG || STAGING
        if ComputerPicturePreview.enabled {
          try await ComputerPicturePreview.resources(receive: receive)
          return
        }
      #endif
      let offer = try await resources.resourceOffer(id: deviceID, connectionID: connectionID)
      try Task.checkCancellation()
      let version =
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "ios"
      try await ComputerTunnel.monitor(offer, version: version, receive: receive)
    } catch {
      if !Task.isCancelled { failed = true }
    }
  }

  private func receive(_ value: ComputerResources, _ route: ComputerPath?) {
    guard !Task.isCancelled else { return }
    sample = value
    path = route
    traffic.append(value)
  }

  private func meter(_ name: String, _ percent: Int?, _ caption: String) -> some View {
    VStack(alignment: .leading, spacing: OkouSpace.six) {
      Text(name).font(.okou(.subheadline))
      Text(verbatim: percent.map { "\($0)%" } ?? "—")
        .font(.okou(.title3).weight(.semibold)).monospacedDigit()
      ProgressView(value: Double(percent ?? 0), total: 100).tint(OkouColor.primary)
      Text(verbatim: caption).font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
    }
    .frame(maxWidth: .infinity, alignment: .leading)
    .accessibilityElement(children: .combine)
  }

  private func network(_ sample: ComputerResources) -> some View {
    let peak = traffic.points.map { max($0.upload, $0.download) }.max() ?? 0
    return VStack(spacing: OkouSpace.sm) {
      HStack {
        Text(computerText("Network")).font(.okou(.subheadline).weight(.medium))
        Spacer()
        if let path { Text(verbatim: path.title + " · " + path.latency) }
      }
      HStack {
        rate(
          sample.rx, icon: "arrow-down", title: computerText("Download"),
          color: OkouStatusColor.running)
        rate(
          sample.tx, icon: "arrow-up", title: computerText("Upload"), color: OkouStatusColor.success
        )
        Spacer(minLength: 0)
        Text(computerText("Last 30 seconds")).foregroundStyle(OkouColor.mutedForeground)
      }
      ZStack {
        ComputerTrend(
          points: traffic.points.map { .init(time: $0.time, value: $0.download) },
          color: OkouStatusColor.running, peak: peak)
        ComputerTrend(
          points: traffic.points.map { .init(time: $0.time, value: $0.upload) },
          color: OkouStatusColor.success, peak: peak)
      }.frame(height: OkouControl.largeHeight)
    }
    .font(.okou(.caption)).monospacedDigit()
    .padding(.vertical, OkouSpace.xs)
  }

  private func rate(_ value: Double, icon: String, title: String, color: Color) -> some View {
    let amount = size(value)
    return HStack(spacing: OkouSpace.two) {
      OkouIcon(icon, size: OkouIconSize.inline).foregroundStyle(color).accessibilityLabel(title)
      Text(verbatim: "\(amount.number) \(amount.unit)/s")
    }
  }

  private func capacity(_ value: ComputerResources.Capacity?) -> String {
    guard let value else { return "—" }
    let used = size(value.used)
    let total = size(value.total)
    let usedLabel = used.unit == total.unit ? used.number : "\(used.number) \(used.unit)"
    return "\(usedLabel) / \(total.number) \(total.unit)"
  }

  private func size(_ bytes: Double) -> (number: String, unit: String) {
    var value = bytes
    var unit = "B"
    for next in ["KiB", "MiB", "GiB", "TiB"] where value >= 1024 {
      value /= 1024
      unit = next
    }
    return (value.formatted(.number.precision(.fractionLength(0...1))), unit)
  }
}
