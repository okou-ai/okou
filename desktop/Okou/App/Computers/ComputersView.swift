import AppKit
import OkouCore
import SwiftUI

@MainActor
final class ComputersModel: ObservableObject {
  @Published private(set) var inventory = ComputerInventory()
  @Published private(set) var viewer: ViewerSession?
  @Published var fullScreen = false
  weak var window: NSWindow?
  private var recent: [String: [String]] = [:]
  @Published private(set) var revision = UUID()
  @Published var visible = false {
    didSet {
      guard visible != oldValue else { return }
      if visible { start() } else { stop() }
    }
  }

  private weak var desktop: DesktopModel?
  private var updates: ComputerUpdates?

  func mount(_ model: DesktopModel) {
    desktop = model
    start()
  }

  func unmount() {
    disconnect()
    desktop = nil
    stop()
  }

  func reset() {
    stop()
    disconnect()
    recent.removeAll()
    revision = UUID()
    inventory = ComputerInventory()
  }

  func refresh() {
    revision = UUID()
    guard visible, let desktop, let client = desktop.computerClient else { return }
    inventory.start(client, localHost: desktop.localConnectionId)
  }

  private func start() {
    guard visible, updates == nil, let desktop, let client = desktop.computerClient,
      let identity = desktop.lastSessionIdentity, let org = identity.organizationId
    else { return }
    inventory.start(client, localHost: desktop.localConnectionId)
    updates = ComputerUpdates(
      user: identity.userId, org: org, client: client, inventory: inventory)
  }

  private func stop() {
    updates?.stop()
    updates = nil
    inventory.stop()
  }

  func checkConnection(_ selected: RemoteComputer?) {
    guard let viewer else { return }
    let supported = viewer.mode == .desktop ? selected?.supportsDesktop : selected?.supportsTerminal
    if selected?.id != viewer.computer.id
      || selected?.connection.id != viewer.computer.connection.id
      || supported != true
    {
      disconnect()
    }
  }

  func open(
    _ computer: RemoteComputer, client: ComputerClient, mode: ViewerSession.Mode,
    sessionId: String? = nil
  ) {
    guard computer.reachable(inventory.presence[computer.connection.id]),
      mode == .desktop ? computer.supportsDesktop : computer.supportsTerminal
    else { return }
    if viewer?.mode == mode, viewer?.computer.connection.id == computer.connection.id { return }
    disconnect()
    window?.makeFirstResponder(nil)
    let session = ViewerSession(
      computer: computer, client: client, mode: mode, recent: recent[computer.connection.id] ?? [],
      quality: inventory.desktopQuality(for: computer), sessionId: sessionId)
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
    switch viewer.mode {
    case .terminal: recent[viewer.computer.connection.id] = viewer.recent
    case .desktop: inventory.rememberDesktopQuality(viewer.quality, for: viewer.computer)
    }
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
  @State private var visibleRows: Set<String> = []
  private var inventory: ComputerInventory { directory.inventory }
  @State private var filter: ComputerDirectory.Filter = .all
  @State private var collapsed: Set<Bool> = []

  var body: some View {
    // Filtering must never retarget an active terminal or desktop.
    let all = ComputerDirectory(inventory.computers, presence: inventory.presence, query: "")
    let selected = all.selected(inventory.selection)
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
        } else if inventory.loading {
          ProgressView("Finding computers…")
        } else if inventory.failed {
          Button("Try again", action: refresh)
        } else {
          ContentUnavailableView {
            Label("No computers", systemImage: "desktopcomputer")
          } description: {
            Text("Go online on this Mac or sign in to Okou Desktop on another Mac.")
          } actions: {
            Button("Refresh", action: refresh)
          }
        }
      }
      .frame(maxWidth: .infinity, maxHeight: .infinity)
      .background(.background)
    }
    .onAppear {
      updateDisplay()
      directory.mount(model)
    }
    .onDisappear { directory.unmount() }
    .onChange(of: model.runtime.hostId) { refresh() }
    .onChange(of: selected) { directory.checkConnection(selected) }
    .onChange(of: query) {
      collapsed.removeAll()
      updateDisplay()
    }
    .onChange(of: filter) {
      collapsed.removeAll()
      updateDisplay()
    }
    .onChange(of: visibleRows) { updateDisplay() }
  }

  private func refresh() { directory.refresh() }

  private func updateDisplay() {
    inventory.display(query: query, filter: filter, rows: visibleRows)
  }

  private func sidebar(selected: RemoteComputer?) -> some View {
    let list = ComputerDirectory(inventory.computers, presence: inventory.presence, query: query)
    let items = list.matching(filter)
    let contentInset: CGFloat = 12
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
      .padding(.horizontal, contentInset)
      if inventory.failed {
        Text("Couldn’t load computers. Check your connection and try again.").font(.callout)
          .foregroundStyle(.secondary)
          .padding(.horizontal, contentInset)
      }
      ScrollView {
        VStack(alignment: .leading, spacing: 3) {
          if items.isEmpty && (!query.isEmpty || filter != .all) {
            if inventory.loading {
              ProgressView("Checking computers…").controlSize(.small)
            } else {
              Text("No matching computers").foregroundStyle(.secondary)
              Button("Clear filters") {
                query = ""
                filter = .all
              }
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
        .padding(.horizontal, contentInset)
      }
    }
    .padding(.top, 20).frame(width: 244)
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
      guard !active || directory.viewer?.mode == .desktop else { return }
      directory.disconnect()
      inventory.selection = computer.id
    } label: {
      HStack(spacing: 12) {
        ComputerIcon(computer: computer, size: 25).frame(width: 36)
        VStack(alignment: .leading, spacing: 4) {
          Text(computer.name).fontWeight(.medium).lineLimit(1).help(computer.name)
          ComputerStatus(status: status, loading: inventory.loading)
        }
        Spacer(minLength: 0)
      }
      .padding(10).contentShape(Rectangle())
      .background(.primary.opacity(active ? 0.09 : 0), in: RoundedRectangle(cornerRadius: 10))
    }.buttonStyle(.plain).accessibilityAddTraits(active ? .isSelected : [])
      .onGeometryChange(for: Bool.self) { row in
        row.bounds(of: .scrollView)?.intersects(CGRect(origin: .zero, size: row.size)) == true
      } action: { inView in
        if inView { visibleRows.insert(computer.id) } else { visibleRows.remove(computer.id) }
      }
      .onDisappear { visibleRows.remove(computer.id) }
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
  @State private var system: String?
  @State private var hostname: String?

  private var inventory: ComputerInventory { directory.inventory }
  private var presence: ComputerPresence? { inventory.presence[computer.connection.id] }

  var body: some View {
    VStack(spacing: 0) {
      if !directory.fullScreen && directory.viewer?.mode != .desktop {
        header
        HStack(spacing: 24) {
          tab("Dashboard", symbol: "square.grid.2x2", mode: nil)
          if computer.supportsTerminal { tab("Terminal", symbol: "terminal", mode: .terminal) }
          if computer.supportsDesktop { tab("Desktop", symbol: "display", mode: .desktop) }
          Spacer()
        }.overlay(alignment: .bottom) { Divider() }.padding(.horizontal, 24)
      }
      if let viewer = directory.viewer, viewer.computer.connection.id == computer.connection.id {
        ViewerView(session: viewer, directory: directory) {
          desktopNavigation
        }.id(ObjectIdentifier(viewer))
      } else {
        ComputerDashboard(
          computer: computer, client: client, presence: presence, loading: inventory.loading,
          visible: directory.visible, revision: directory.revision, refresh: refresh
        ) { sample in
          system = sample.os
          hostname = sample.host
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
      }
    }
  }

  private var header: some View {
    HStack(spacing: 16) {
      ComputerIcon(computer: computer, size: 42).frame(width: 60)
      VStack(alignment: .leading, spacing: 6) {
        Text(computer.name).font(.title.bold()).lineLimit(1).help(computer.name)
        HStack(spacing: 6) {
          ComputerStatus(status: status, loading: inventory.loading)
          if let os = system ?? presence?.osVersion, !os.isEmpty { Text("·  \(os)") }
          if let hostname, hostname != computer.name { Text("·  \(hostname)") }
        }.font(.caption).foregroundStyle(.secondary).lineLimit(1)
      }
      Spacer()
      Button("Refresh computers", systemImage: "arrow.clockwise", action: refresh)
        .help("Refresh computers")
      Button("Computer information", systemImage: "info.circle") { showInfo.toggle() }
        .help("Computer information")
        .popover(isPresented: $showInfo) { information }
    }
    .buttonStyle(.borderless).labelStyle(.iconOnly)
    .padding(.horizontal, 24).padding(.top, 20).padding(.bottom, 14)
  }

  private var desktopNavigation: some View {
    HStack(spacing: 7) {
      Button {
        showInfo.toggle()
      } label: {
        Text(computer.name).font(.headline).lineLimit(1).truncationMode(.middle)
          .frame(maxWidth: 146).fixedSize()
      }
      .help("Computer information · \(computer.name)")
      .popover(isPresented: $showInfo) {
        information
      }
      Text("/").foregroundStyle(.tertiary)
      Menu {
        Button("Dashboard", systemImage: "square.grid.2x2", action: directory.disconnect)
        if computer.supportsTerminal {
          Button("Terminal", systemImage: "terminal") {
            directory.open(computer, client: client, mode: .terminal)
          }.disabled(!computer.reachable(presence))
        }
        if directory.viewer?.error == nil {
          Divider()
          Text("Switching ends this desktop session.")
        }
      } label: {
        HStack(spacing: 5) {
          Text("Desktop")
          Image(systemName: "chevron.down").font(.caption2)
        }
      }
      .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
      .help("Switch to Dashboard or Terminal")
    }
  }

  private var information: some View {
    VStack(alignment: .leading, spacing: 10) {
      Text(computer.name).font(.headline)
      Text(computer.shared ? "Shared with me" : "My computers").foregroundStyle(.secondary)
      if let os = system ?? presence?.osVersion { LabeledContent("System", value: os) }
      if let hostname { LabeledContent("Host", value: hostname) }
      Divider()
      capability("Resource monitoring", available: computer.supportsResources)
      capability("Terminal", available: computer.supportsTerminal)
      capability("Desktop", available: computer.supportsDesktop)
      if directory.viewer?.mode == .desktop {
        Divider()
        Button("Refresh computers", systemImage: "arrow.clockwise", action: refresh)
          .buttonStyle(.borderless).labelStyle(.titleAndIcon)
      }
    }.padding().frame(width: 290).textSelection(.enabled)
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
}
