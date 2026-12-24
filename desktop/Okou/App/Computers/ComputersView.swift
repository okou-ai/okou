import AppKit
import OkouCore
import SwiftUI

@MainActor
final class ComputersModel: ObservableObject {
  @Published private(set) var computers: [RemoteComputer] = []
  @Published private(set) var presence: [String: ComputerPresence] = [:]
  @Published private(set) var loading = false
  @Published private(set) var error: String?
  @Published private(set) var viewer: ViewerSession?
  @Published var fullScreen = false
  weak var window: NSWindow?
  private var recent: [String: [String]] = [:]
  @Published var visible = false
  @Published var selection: String?
  @Published var revision = UUID()
  private var localHost: String?

  func reset() {
    disconnect()
    recent.removeAll()
    revision = UUID()
    computers = []
    presence = [:]
    selection = nil
    error = nil
    localHost = nil
    loading = false
  }

  func refresh(_ client: ComputerClient, host: String?) async {
    let started = revision
    if let host { localHost = host }
    loading = true
    defer { if revision == started { loading = false } }
    do {
      let list = try await client.computers(excluding: localHost)
      guard revision == started, !Task.isCancelled else { return }
      error = nil
      if let viewer,
        !list.contains(where: {
          $0.connection.id == viewer.computer.connection.id && $0.id == viewer.computer.id
            && (viewer.mode == .desktop ? $0.supportsDesktop : $0.supportsTerminal)
        })
      {
        disconnect()
      }
      computers = list
      if !list.contains(where: { $0.id == selection }) {
        selection = ComputerDirectory(list, presence: presence, query: "").selected(nil)?.id
      }
      presence = presence.filter { id, _ in list.contains { $0.connection.id == id } }
      // Limit simultaneous presence checks for accounts with many computers.
      await withTaskGroup(of: (String, ComputerPresence?).self) { group in
        var remaining = list.filter { !$0.shared }.makeIterator()
        func checkNext() {
          guard !Task.isCancelled, let computer = remaining.next() else { return }
          group.addTask { (computer.connection.id, try? await client.presence(computer)) }
        }
        for _ in 0..<4 { checkNext() }
        for await (id, state) in group {
          guard revision == started, !Task.isCancelled else { return }
          presence[id] = state
          checkNext()
        }
      }
    } catch {
      guard !Task.isCancelled, revision == started else { return }
      self.error = "Couldn’t load computers. Check your connection and try again."
    }
  }

  func open(_ computer: RemoteComputer, client: ComputerClient, mode: ViewerSession.Mode) {
    guard computer.reachable(presence[computer.connection.id]),
      mode == .desktop ? computer.supportsDesktop : computer.supportsTerminal
    else { return }
    if viewer?.mode == mode, viewer?.computer.connection.id == computer.connection.id { return }
    disconnect()
    window?.makeFirstResponder(nil)
    let session = ViewerSession(
      computer: computer, client: client, mode: mode, recent: recent[computer.connection.id] ?? [])
    viewer = session
    window?.acceptsMouseMovedEvents = true
    window?.isMovableByWindowBackground = false
    window?.collectionBehavior = [.fullScreenPrimary]
    session.start()
  }

  func toggleFullScreen() {
    window?.toggleFullScreen(nil)
  }

  func disconnect() {
    guard let viewer else { return }
    viewer.stop()
    if viewer.mode == .terminal { recent[viewer.computer.connection.id] = viewer.recent }
    self.viewer = nil
    window?.acceptsMouseMovedEvents = false
    window?.isMovableByWindowBackground = true
    if window?.styleMask.contains(.fullScreen) == true {
      toggleFullScreen()
    } else {
      window?.collectionBehavior = [.fullScreenNone]
    }
  }
}

struct ComputersView: View {
  @ObservedObject var model: DesktopModel
  @ObservedObject var directory: ComputersModel
  @State private var query = ""
  @State private var filter: ComputerDirectory.Filter = .all
  @State private var collapsed: Set<Bool> = []

  var body: some View {
    // Filtering must never retarget an active terminal or desktop.
    let all = ComputerDirectory(directory.computers, presence: directory.presence, query: "")
    let selected = all.selected(directory.selection)
    HStack(spacing: 0) {
      if !directory.fullScreen {
        sidebar(selected: selected)
        Divider()
      }
      Group {
        if let selected, let client = model.computerClient {
          ComputerDetail(
            directory: directory, computer: selected, client: client,
            status: all.status(of: selected), refresh: refresh
          )
          .id(selected.connection.id)
        } else if directory.loading {
          ProgressView("Finding computers…")
        } else if directory.error != nil {
          Button("Try again", action: refresh)
        } else {
          ContentUnavailableView {
            Label("No other computers", systemImage: "desktopcomputer")
          } description: {
            Text("Sign in to Okou Desktop on another Mac and go online.")
          } actions: {
            Button("Refresh", action: refresh)
          }
        }
      }
      .frame(maxWidth: .infinity, maxHeight: .infinity)
      .background(.background)
    }
    .task(id: directory.revision) {
      while !Task.isCancelled, let client = model.computerClient {
        await directory.refresh(client, host: model.runtime.hostId)
        do { try await Task.sleep(for: .seconds(45)) } catch { return }
      }
    }
    .onChange(of: model.runtime.hostId) { refresh() }
    .onChange(of: query) { collapsed.removeAll() }
    .onChange(of: filter) { collapsed.removeAll() }
    .onDisappear { directory.disconnect() }
  }

  private func refresh() { directory.revision = UUID() }

  private func sidebar(selected: RemoteComputer?) -> some View {
    let list = ComputerDirectory(directory.computers, presence: directory.presence, query: query)
    let items = list.matching(filter)
    return VStack(spacing: 12) {
      HStack(spacing: 8) {
        HStack {
          Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
          TextField("Find computers", text: $query).textFieldStyle(.plain)
          if !query.isEmpty {
            Button("Clear search", systemImage: "xmark.circle.fill") { query = "" }
              .labelStyle(.iconOnly).buttonStyle(.borderless)
          }
        }
        .padding(8)
        .background(.background, in: RoundedRectangle(cornerRadius: 8))
        .overlay { RoundedRectangle(cornerRadius: 8).stroke(.quaternary) }
        Menu {
          Picker("Status", selection: $filter) {
            ForEach(ComputerDirectory.Filter.allCases, id: \.self) { item in
              Text(item == .all ? "All" : item.rawValue).tag(item)
            }
          }.pickerStyle(.inline).labelsHidden()
        } label: {
          Label(
            "Filter computers",
            systemImage: filter == .all
              ? "line.3.horizontal.decrease" : "line.3.horizontal.decrease.circle.fill")
        }.labelStyle(.iconOnly).menuStyle(.borderlessButton).menuIndicator(.hidden)
          .fixedSize().help(filter == .all ? "Filter computers" : filter.rawValue)
      }
      if let error = directory.error {
        Text(error).font(.callout).foregroundStyle(.secondary)
      }
      ScrollView {
        VStack(alignment: .leading, spacing: 3) {
          if items.isEmpty && (!query.isEmpty || filter != .all) {
            Text("No matching computers").foregroundStyle(.secondary)
            Button("Clear filters") {
              query = ""
              filter = .all
            }
          }
          ForEach([false, true], id: \.self) { shared in
            let members = items.filter { $0.shared == shared }
            if !members.isEmpty {
              groupHeader(shared: shared, count: members.count)
              if !collapsed.contains(shared) {
                ForEach(members) { computer in
                  row(
                    computer, active: selected?.id == computer.id, status: list.status(of: computer)
                  )
                }
              }
            }
          }
        }
      }
    }
    .padding(.horizontal, 12).padding(.top, 20).frame(width: 244)
  }

  private func groupHeader(shared: Bool, count: Int) -> some View {
    Button {
      if !collapsed.insert(shared).inserted { collapsed.remove(shared) }
    } label: {
      HStack(spacing: 6) {
        Image(systemName: collapsed.contains(shared) ? "chevron.right" : "chevron.down")
          .font(.caption2).frame(width: 10)
        Text(shared ? "Shared with me" : "My computers")
        Spacer()
        Text(count, format: .number)
      }
      .font(.caption.weight(.semibold)).foregroundStyle(.secondary)
      .padding(.horizontal, 8).padding(.top, 12).padding(.bottom, 6).contentShape(Rectangle())
    }.buttonStyle(.plain)
      .accessibilityValue(collapsed.contains(shared) ? "Collapsed" : "Expanded")
  }

  private func row(_ computer: RemoteComputer, active: Bool, status: ComputerDirectory.Filter)
    -> some View
  {
    Button {
      guard !active else { return }
      directory.disconnect()
      directory.selection = computer.id
    } label: {
      HStack(spacing: 12) {
        ComputerIcon(computer: computer, size: 25).frame(width: 36)
        VStack(alignment: .leading, spacing: 4) {
          Text(computer.name).fontWeight(.medium).lineLimit(1).help(computer.name)
          ComputerStatus(status: status, loading: directory.loading)
        }
        Spacer(minLength: 0)
      }
      .padding(10).contentShape(Rectangle())
      .background(.primary.opacity(active ? 0.09 : 0), in: RoundedRectangle(cornerRadius: 10))
    }.buttonStyle(.plain).accessibilityAddTraits(active ? .isSelected : [])
  }
}

private struct ComputerIcon: View {
  let computer: RemoteComputer
  let size: CGFloat

  var body: some View {
    let name = computer.name
    let symbol =
      name.localizedCaseInsensitiveContains("book")
      ? "laptopcomputer"
      : (computer.isMac && name.localizedCaseInsensitiveContains("mini")
        ? "macmini"
        : (computer.isMac ? "desktopcomputer" : "server.rack"))
    Image(systemName: symbol).font(.system(size: size)).symbolRenderingMode(.hierarchical)
      .foregroundStyle(.secondary).accessibilityHidden(true)
  }
}

private struct ComputerStatus: View {
  let status: ComputerDirectory.Filter
  let loading: Bool

  var body: some View {
    HStack(spacing: 5) {
      if status == .shared {
        Image(systemName: "person.2")
      } else {
        Circle().fill(status == .online ? Color.green : .secondary).frame(width: 7, height: 7)
      }
      Text(status == .unknown && loading ? "Checking…" : status.rawValue)
    }.foregroundStyle(.secondary).font(.caption)
  }
}

private struct ComputerDetail: View {
  @ObservedObject var directory: ComputersModel
  let computer: RemoteComputer
  let client: ComputerClient
  let status: ComputerDirectory.Filter
  let refresh: () -> Void
  @State private var showInfo = false
  @State private var connectShared = false
  @State private var system: String?
  @State private var hostname: String?

  private var presence: ComputerPresence? { directory.presence[computer.connection.id] }

  var body: some View {
    VStack(spacing: 0) {
      if !directory.fullScreen {
        header
        HStack(spacing: 24) {
          tab("Dashboard", symbol: "square.grid.2x2", mode: nil)
          if computer.supportsTerminal { tab("Terminal", symbol: "terminal", mode: .terminal) }
          if computer.supportsDesktop { tab("Desktop", symbol: "display", mode: .desktop) }
          Spacer()
        }.overlay(alignment: .bottom) { Divider() }.padding(.horizontal, 24)
      }
      if let viewer = directory.viewer, viewer.computer.connection.id == computer.connection.id {
        ViewerView(session: viewer, directory: directory).id(ObjectIdentifier(viewer))
      } else {
        dashboard.frame(maxWidth: .infinity, maxHeight: .infinity)
      }
    }
  }

  private var header: some View {
    HStack(spacing: 16) {
      ComputerIcon(computer: computer, size: 42).frame(width: 60)
      VStack(alignment: .leading, spacing: 6) {
        Text(computer.name).font(.title.bold()).lineLimit(1).help(computer.name)
        HStack(spacing: 6) {
          ComputerStatus(status: status, loading: directory.loading)
          if let os = system ?? presence?.osVersion, !os.isEmpty { Text("·  \(os)") }
          if let hostname, hostname != computer.name { Text("·  \(hostname)") }
        }.font(.caption).foregroundStyle(.secondary).lineLimit(1)
      }
      Spacer()
      Button("Refresh computers", systemImage: "arrow.clockwise", action: refresh)
        .help("Refresh computers")
      Button("Computer information", systemImage: "info.circle") { showInfo.toggle() }
        .help("Computer information")
        .popover(isPresented: $showInfo) {
          VStack(alignment: .leading, spacing: 10) {
            Text(computer.name).font(.headline)
            Text(computer.shared ? "Shared with me" : "My computers").foregroundStyle(.secondary)
            if let os = system ?? presence?.osVersion { LabeledContent("System", value: os) }
            if let hostname { LabeledContent("Host", value: hostname) }
            Divider()
            capability("Resource monitoring", available: computer.supportsResources)
            capability("Terminal", available: computer.supportsTerminal)
            capability("Desktop", available: computer.supportsDesktop)
          }.padding().frame(width: 290).textSelection(.enabled)
        }
    }
    .buttonStyle(.borderless).labelStyle(.iconOnly)
    .padding(.horizontal, 24).padding(.top, 20).padding(.bottom, 14)
  }

  private func capability(_ label: String, available: Bool) -> some View {
    LabeledContent(label, value: available ? "Supported" : "Unavailable")
  }

  private func tab(_ title: String, symbol: String, mode: ViewerSession.Mode?) -> some View {
    let active = directory.viewer?.mode == mode
    return Button {
      if let mode {
        directory.open(computer, client: client, mode: mode)
      } else {
        directory.disconnect()
      }
    } label: {
      Label(title, systemImage: symbol)
        .fontWeight(active ? .semibold : .regular).foregroundStyle(active ? .primary : .secondary)
        .padding(.horizontal, 4).frame(height: 42).contentShape(Rectangle())
        .overlay(alignment: .bottom) {
          if active { Capsule().frame(height: 2) }
        }
    }
    .buttonStyle(.plain).accessibilityAddTraits(active ? .isSelected : [])
    .disabled(mode != nil && !computer.reachable(presence))
  }

  @ViewBuilder private var dashboard: some View {
    if !computer.reachable(presence) {
      if directory.loading && presence == nil {
        ProgressView("Checking status…")
      } else {
        ContentUnavailableView {
          Label(
            status == .offline ? "This computer is offline" : "Status unavailable",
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
    } else if computer.shared && !connectShared {
      ContentUnavailableView {
        Label("Shared computer", systemImage: "person.2")
      } description: {
        Text("Connect to check access and view live resources.")
      } actions: {
        Button("Connect") { connectShared = true }.buttonStyle(.borderedProminent)
      }
    } else {
      ComputerDashboard(
        computer: computer, client: client, visible: directory.visible,
        revision: directory.revision
      ) { sample in
        system = sample.os
        hostname = sample.host
      }
    }
  }
}
