import CCStateSwiftUI
import ChatData
import SwiftUI

struct SettingsRemoteDevicesSection: View {
  let resources: RemoteDeviceResources
  let webURL: URL

  var body: some View {
    Section {
      NavigationLink {
        RemoteDevicesView(resources: resources, webURL: webURL)
      } label: {
        OkouRowLabel("Remote devices", okouSymbol: "monitor")
      }
    }
  }
}

struct RemoteDevicesView: View {
  let resources: RemoteDeviceResources
  let webURL: URL
  @Environment(\.scenePhase) private var scenePhase

  init(resources: RemoteDeviceResources, webURL: URL) {
    self.resources = resources
    self.webURL = webURL
  }

  var body: some View {
    List {
      RemoteDeviceRows(resources: resources, webURL: webURL)
    }
    .okouGroupedBackground()
    .navigationTitle("Remote devices").navigationBarTitleDisplayMode(.inline)
    .refreshable { await resources.reload() }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active { resources.refresh() }
    }
  }
}

struct RemoteDeviceRows: View {
  let resources: RemoteDeviceResources
  let webURL: URL
  @LoadableValue private var directory: Loadable<[ChatRemoteDevice]>
  @ResolvedValue private var write: RemoteDeviceResources.WriteState?

  init(resources: RemoteDeviceResources, webURL: URL) {
    self.resources = resources
    self.webURL = webURL
    _directory = LoadableValue(task: resources.directory, keepLast: true)
    _write = ResolvedValue(resources.writeState)
  }

  var body: some View {
    Section {
      switch directory {
      case .loading: ComposerConnectorSkeletonRows("Loading remote devices…")
      case .hasError:
        Button("Retry loading remote devices") { resources.refresh() }
      case .hasData(let devices):
        ForEach(devices) { device in
          HStack {
            NavigationLink {
              RemoteDeviceDetailView(deviceID: device.id, resources: resources, webURL: webURL)
            } label: {
              OkouRowLabel(
                Text(verbatim: device.displayName), detail: Text(verbatim: device.connectionSummary)
              ) {
                OkouIcon("monitor", size: OkouIconSize.standard)
              }
            }
            RemoteDevicePolicyMenu(device: device, resources: resources)
          }
        }
        if devices.isEmpty {
          Text("No remote devices yet.").foregroundStyle(OkouColor.mutedForeground)
        }
      }
      if let error = write?.error { Text(error).foregroundStyle(OkouColor.destructive) }
    } header: {
      Text("Remote devices").okouSectionHeader()
    }
  }
}

private struct RemoteDevicePolicyMenu: View {
  let device: ChatRemoteDevice
  let resources: RemoteDeviceResources
  @ResolvedValue private var write: RemoteDeviceResources.WriteState?
  /// When the row last checked its grant. An explicit TimelineView schedule cannot supply this:
  /// SwiftUI renders a schedule whose only date is in the future with that future date, so every
  /// timed grant read as expired. As on the Web, the row re-checks the time when a grant lapses.
  @State private var now = Date.now

  init(device: ChatRemoteDevice, resources: RemoteDeviceResources) {
    self.device = device
    self.resources = resources
    _write = ResolvedValue(resources.writeState)
  }

  var body: some View {
    let label = status(at: now)
    Menu {
      if device.services != nil {
        Button("Require approval") { Task { await resources.apply(.control(nil, device.id)) } }
      }
      ForEach(ChatRemoteDevices.Policy.allCases, id: \.self) { policy in
        Button(policyTitle(policy)) {
          Task {
            await resources.apply(
              device.services == nil ? .policy(policy, device.id) : .control(policy, device.id))
          }
        }
      }
    } label: {
      label.font(.okou(.subheadline)).monospacedDigit()
    }
    .buttonStyle(.borderless)
    .disabled(write?.saving == true || device.services?.isEmpty == true)
    .accessibilityLabel("Access for \(device.displayName)")
    .accessibilityValue(label)
    .task(id: deadline) {
      guard let expiry = deadline else { return }
      let remaining = expiry.timeIntervalSinceNow
      if remaining > 0 { try? await Task.sleep(for: .seconds(remaining)) }
      if !Task.isCancelled { now = .now }
    }
  }

  private var deadline: Date? {
    if device.services == nil { return device.accessExpiresAt }
    return device.control.compactMap(\.expiresAt).min()
  }

  private func status(at date: Date) -> Text {
    if device.services != nil {
      let grants = device.control
      guard !grants.isEmpty else { return Text("Off") }
      let active = grants.filter { $0.action == "allow" && ($0.expiresAt ?? .distantFuture) > date }
      if active.isEmpty { return Text("Off") }
      if active.count != grants.count { return Text("Partial access") }
    } else if !device.accessAllowed {
      return Text("Off")
    }
    guard let expiry = deadline else { return Text("Always") }
    guard expiry > date else { return Text("Off") }
    return Text("until \(formatAccessUntil(expiry))")
  }

  private func policyTitle(_ policy: ChatRemoteDevices.Policy) -> LocalizedStringKey {
    switch policy {
    case .always: "Allow always"
    case .oneHour: "Allow for 1 hour"
    case .twentyFourHours: "Allow for 24 hours"
    case .sevenDays: "Allow for 7 days"
    case .denied: "Deny"
    }
  }
}

private struct RemoteDeviceDetailView: View {
  let deviceID: UUID
  let resources: RemoteDeviceResources
  let webURL: URL
  @LoadableValue private var directory: Loadable<[ChatRemoteDevice]>
  @ResolvedValue private var write: RemoteDeviceResources.WriteState?
  @State private var renaming = false
  @State private var name = ""
  @State private var confirmsDelete = false
  @Environment(\.dismiss) private var dismiss

  init(deviceID: UUID, resources: RemoteDeviceResources, webURL: URL) {
    self.deviceID = deviceID
    self.resources = resources
    self.webURL = webURL
    _directory = LoadableValue(task: resources.directory, keepLast: true)
    _write = ResolvedValue(resources.writeState)
  }

  var body: some View {
    switch directory {
    case .loading: OkouLoadingRow("Loading remote devices…")
    case .hasError: Button("Retry loading remote devices") { resources.refresh() }
    case .hasData(let devices):
      if let device = devices.first(where: { $0.id == deviceID }) {
        content(device)
      } else {
        Text("This device is unavailable.").foregroundStyle(OkouColor.mutedForeground)
      }
    }
  }

  private func content(_ device: ChatRemoteDevice) -> some View {
    Form {
      Section {
        HStack {
          Text("Permission")
          Spacer()
          RemoteDevicePolicyMenu(device: device, resources: resources)
        }
      }
      Section {
        ForEach(device.connections, id: \.directoryKey) { connection in
          VStack(alignment: .leading, spacing: OkouSpace.xs) {
            Text(verbatim: connection.displayName)
            Text(verbatim: connection.detail)
              .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground)
          }
        }
        if device.connections.isEmpty {
          Text("No connections").foregroundStyle(OkouColor.mutedForeground)
        }
      } header: {
        Text("Connections").okouSectionHeader()
      }
      Section {
        Button("Rename device") {
          name = device.displayName
          renaming = true
        }
        Button(role: .destructive) {
          confirmsDelete = true
        } label: {
          Text("Delete device").foregroundStyle(OkouColor.destructive)
        }
      }
      .disabled(write?.saving == true)
      if let error = write?.error { Text(error).foregroundStyle(OkouColor.destructive) }
    }
    .okouGroupedBackground()
    .navigationTitle(device.displayName).navigationBarTitleDisplayMode(.inline)
    .alert("Rename device", isPresented: $renaming) {
      TextField("Device name", text: $name)
      Button("Cancel", role: .cancel) {}
      Button("Save") {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        Task { await resources.apply(.rename(device.id, trimmed)) }
      }
      .disabled(!isValidDeviceName(name))
    }
    .alert(Text("Delete \(device.displayName)?"), isPresented: $confirmsDelete) {
      Button("Cancel", role: .cancel) {}
      Button("Delete device", role: .destructive) {
        Task {
          if await resources.apply(.delete(device.id)) { dismiss() }
        }
      }
    } message: {
      Text("This permanently deletes the device and all its connections.")
    }
  }
}

/// The API trims a device name and accepts one to 120 UTF-16 code units.
private func isValidDeviceName(_ name: String) -> Bool {
  let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
  return !trimmed.isEmpty && trimmed.utf16.count <= 120
}

private func formatAccessUntil(_ date: Date) -> String {
  let formatter = DateFormatter()
  formatter.calendar = Calendar(identifier: .gregorian)
  formatter.locale = Locale(identifier: "en_US_POSIX")
  formatter.dateFormat = "yyyy-MM-dd HH:mm"
  return formatter.string(from: date)
}

extension ChatRemoteDevice {
  /// The Web card's summary: distinct connection kinds, or that there are none.
  fileprivate var connectionSummary: String {
    guard !connections.isEmpty else { return String(localized: "No connections") }
    var kinds: [String] = []
    for connection in connections where !kinds.contains(connection.kind.protocolName) {
      kinds.append(connection.kind.protocolName)
    }
    return kinds.joined(separator: " · ")
  }
}

extension ChatRemoteDevice.Connection {
  fileprivate var directoryKey: String { "\(kind.rawValue):\(id)" }

  /// The protocol, then when a paired Desktop or iPhone last checked in, as on the Web.
  fileprivate var detail: String {
    guard let lastSeenAt else { return kind.protocolName }
    let lastSeen = lastSeenAt.formatted(.relative(presentation: .named))
    return "\(kind.protocolName) · \(String(localized: "Last seen \(lastSeen)"))"
  }
}

extension ChatRemoteDevice.Connection.Kind {
  fileprivate var protocolName: String {
    switch self {
    case .desktop: "Okou Desktop"
    case .ios: "iOS"
    }
  }
}
