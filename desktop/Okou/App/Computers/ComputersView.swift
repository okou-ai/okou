import AppKit
import OkouCore
import SwiftUI

@MainActor
final class ComputersModel: ObservableObject {
  @Published private(set) var computers: [RemoteComputer] = []
  @Published private(set) var presence: [String: ComputerPresence] = [:]
  @Published private(set) var loading = false
  @Published private(set) var error: String?
  @Published private(set) var viewer: ViewerWindow?
  @Published var visible = false
  @Published var selection: String?
  @Published var revision = UUID()
  private var localHost: String?

  func reset() {
    viewer?.close()
    viewer = nil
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

  func open(
    _ computer: RemoteComputer, client: ComputerClient, control: Bool, mode: ViewerSession.Mode
  ) {
    if let viewer, viewer.session.computer.connection.id == computer.connection.id {
      if viewer.session.mode != mode { viewer.session.start(mode, control: control) }
      viewer.showWindow(nil)
      return
    }
    viewer?.close()
    let window = ViewerWindow(computer: computer, client: client, control: control, mode: mode)
    window.onClose = { [weak self] in self?.viewer = nil }
    viewer = window
    window.showWindow(nil)
  }
}

struct ComputersView: View {
  @ObservedObject var model: DesktopModel
  @ObservedObject var directory: ComputersModel
  @State private var query = ""
  @State private var overview = false
  @State private var filter: ComputerDirectory.Filter = .all
  @State private var desktop = false
  @State private var showingShortcuts = false
  @State private var replacement: Replacement?

  private struct Replacement: Identifiable {
    let computer: RemoteComputer
    let control: Bool
    let mode: ViewerSession.Mode
    var id: String { computer.connection.id }
  }

  private var list: ComputerDirectory {
    ComputerDirectory(directory.computers, presence: directory.presence, query: query)
  }

  var body: some View {
    let visible = list
    let selected = overview ? nil : visible.selected(directory.selection)
    HStack(spacing: 0) {
      sidebar(visible, selected: selected)
      Divider()
      Group {
        if let selected {
          details(selected)
            .id(selected.connection.id)
        } else if !visible.computers.isEmpty {
          allComputers(visible)
        } else if directory.loading {
          ProgressView("Finding computers…")
        } else if directory.error != nil {
          Button("Try again", action: refresh)
        } else if query.isEmpty {
          ContentUnavailableView(
            "No other computers", systemImage: "desktopcomputer",
            description: Text("Sign in to Okou Desktop on another Mac and go online."))
        } else {
          ContentUnavailableView.search(text: query)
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
    .onChange(of: query) {
      filter = .all
      desktop = false
    }
    .alert(item: $replacement) { request in
      Alert(
        title: Text("Switch to \(request.computer.name)?"),
        message: Text("This will close your current connection. Terminal sessions keep running."),
        primaryButton: .default(Text("Switch computer")) {
          guard let client = model.computerClient,
            let current = directory.computers.first(where: { $0.connection.id == request.id }),
            current.reachable(directory.presence[current.connection.id]),
            request.mode == .desktop ? current.supportsDesktop : current.supportsTerminal
          else { return }
          directory.open(current, client: client, control: request.control, mode: request.mode)
        }, secondaryButton: .cancel())
    }
  }

  private func refresh() { directory.revision = UUID() }

  private func select(_ computer: RemoteComputer, desktop: Bool = false) {
    directory.selection = computer.id
    overview = false
    self.desktop = desktop
  }

  private func sidebar(_ list: ComputerDirectory, selected: RemoteComputer?) -> some View {
    VStack(spacing: 12) {
      HStack {
        Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
        TextField("Find computers", text: $query).textFieldStyle(.plain)
        if !query.isEmpty {
          Button {
            query = ""
          } label: {
            Image(systemName: "xmark.circle.fill")
          }
          .buttonStyle(.borderless).help("Clear search").accessibilityLabel("Clear search")
        }
        refreshButton
      }
      .padding(8)
      .background(.quaternary, in: RoundedRectangle(cornerRadius: 8))
      if let error = directory.error {
        Text(error).font(.callout).foregroundStyle(.secondary)
      }
      ScrollView {
        VStack(alignment: .leading, spacing: 4) {
          Button {
            overview = true
            filter = .all
          } label: {
            HStack(spacing: 12) {
              Image(systemName: "square.grid.2x2").font(.title3).frame(width: 36)
              Text("All computers").fontWeight(.medium)
              Spacer()
              Text(list.computers.count, format: .number).foregroundStyle(.secondary)
            }
            .padding(10).contentShape(Rectangle())
            .background(
              .primary.opacity(overview ? 0.09 : 0), in: RoundedRectangle(cornerRadius: 10))
          }.buttonStyle(.plain).accessibilityAddTraits(overview ? .isSelected : [])
          groups(list.computers) { computer in
            let active = selected?.id == computer.id
            Button {
              select(computer)
            } label: {
              identity(computer, in: list)
                .padding(10).contentShape(Rectangle())
                .background(
                  .primary.opacity(active ? 0.09 : 0), in: RoundedRectangle(cornerRadius: 10))
            }.buttonStyle(.plain).accessibilityAddTraits(active ? .isSelected : [])
          }
        }
      }
      Divider()
      Button {
        model.setWindowMode(.status)
      } label: {
        HStack(spacing: 12) {
          computerIcon(name: model.deviceName, mac: true)
          VStack(alignment: .leading, spacing: 4) {
            Text(model.deviceName).fontWeight(.medium).lineLimit(1)
            Text("This Mac · \(model.statusLabel)").font(.caption).foregroundStyle(.secondary)
          }
          Spacer()
        }.padding(8).contentShape(Rectangle())
      }.buttonStyle(.plain).help("Show this Mac’s status")
    }
    .padding(.horizontal, 14).padding(.top, 20).padding(.bottom, 10).frame(width: 244)
  }

  private var refreshButton: some View {
    Button(action: refresh) { Image(systemName: "arrow.clockwise") }
      .buttonStyle(.borderless).help("Refresh computers")
  }

  private func groups<Row: View>(
    _ computers: [RemoteComputer], @ViewBuilder row: @escaping (RemoteComputer) -> Row
  ) -> some View {
    ForEach([false, true], id: \.self) { shared in
      let members = computers.filter { $0.shared == shared }
      if !members.isEmpty {
        HStack {
          Text(shared ? "Shared with me" : "My computers")
          Spacer()
          Text(members.count, format: .number)
        }
        .font(.caption.weight(.semibold)).foregroundStyle(.secondary)
        .padding(.horizontal, 8).padding(.top, 12).padding(.bottom, 4)
        ForEach(members, content: row)
      }
    }
  }

  private func identity(_ computer: RemoteComputer, in list: ComputerDirectory) -> some View {
    HStack(spacing: 12) {
      computerIcon(name: computer.name, mac: computer.isMac)
      VStack(alignment: .leading, spacing: 4) {
        Text(computer.name).fontWeight(.medium).lineLimit(1).help(computer.name)
        status(computer, in: list)
      }
      Spacer(minLength: 0)
    }
  }

  private func computerIcon(name: String, mac: Bool) -> some View {
    let symbol =
      name.localizedCaseInsensitiveContains("book")
      ? "laptopcomputer"
      : (mac && name.localizedCaseInsensitiveContains("mini") ? "macmini" : "desktopcomputer")
    return Image(systemName: symbol).font(.system(size: 24)).symbolRenderingMode(.hierarchical)
      .frame(width: 36).foregroundStyle(.secondary)
  }

  private func status(_ computer: RemoteComputer, in list: ComputerDirectory) -> some View {
    let state = list.status(of: computer)
    let connected = viewer(for: computer)?.session.input?.hasVideo == true
    let label = (state == .unknown && directory.loading) ? "Checking…" : state.rawValue
    return HStack(spacing: 5) {
      Circle().fill(connected || state == .online ? Color.green : Color.secondary)
        .frame(width: 7, height: 7)
      Text(connected ? "Connected" : label)
    }.foregroundStyle(.secondary).font(.caption)
  }

  private func allComputers(_ list: ComputerDirectory) -> some View {
    let items = list.matching(filter)
    return VStack(spacing: 16) {
      HStack {
        Text("All computers").font(.title.bold())
        Spacer()
        refreshButton
      }
      HStack(spacing: 10) {
        ForEach(ComputerDirectory.Filter.allCases, id: \.self) { category in
          let count = list.matching(category).count
          if category != .unknown || count > 0 || filter == category {
            Button {
              filter = filter == category ? .all : category
            } label: {
              VStack(alignment: .leading, spacing: 4) {
                Text(count, format: .number).font(.title2.bold()).monospacedDigit()
                Text(category.rawValue).font(.callout).foregroundStyle(.secondary)
              }
              .padding(12).frame(maxWidth: .infinity, alignment: .leading)
              .background(
                .primary.opacity(filter == category ? 0.07 : 0),
                in: RoundedRectangle(cornerRadius: 12)
              )
              .overlay { RoundedRectangle(cornerRadius: 12).stroke(.quaternary) }
              .contentShape(Rectangle())
            }.buttonStyle(.plain).accessibilityAddTraits(filter == category ? .isSelected : [])
          }
        }
      }
      ScrollView {
        LazyVStack(alignment: .leading, spacing: 4) {
          if items.isEmpty {
            Button("Show all computers") { filter = .all }.padding()
          }
          groups(items) { computer in
            HStack(spacing: 12) {
              Button {
                select(computer)
              } label: {
                identity(computer, in: list).contentShape(Rectangle())
              }.buttonStyle(.plain)
              if let system = directory.presence[computer.connection.id]?.osVersion {
                Text(system).lineLimit(1).font(.callout).foregroundStyle(.secondary)
              }
              quickActions(computer)
            }
            .padding(8)
          }
        }
      }
      HStack {
        Text("Shared computers are checked on connect.").font(.caption).foregroundStyle(.secondary)
        Spacer()
        shortcuts
      }
    }.padding(24)
  }

  @ViewBuilder private func quickActions(_ computer: RemoteComputer) -> some View {
    if computer.reachable(directory.presence[computer.connection.id]) {
      if computer.supportsTerminal {
        Button {
          open(computer, control: false, mode: .terminal)
        } label: {
          Image(systemName: "terminal")
        }.buttonStyle(.borderless).help("Terminal").accessibilityLabel("Terminal")
      }
      if computer.supportsDesktop {
        Button {
          select(computer, desktop: true)
        } label: {
          Image(systemName: "display")
        }.buttonStyle(.borderless).help("Desktop").accessibilityLabel("Desktop")
        let title = viewer(for: computer) == nil ? "View only" : "Show window"
        Button {
          open(computer, control: false)
        } label: {
          Image(systemName: "eye")
        }.buttonStyle(.borderless).help(title).accessibilityLabel(title)
      }
    } else {
      refreshButton
    }
  }

  private var shortcuts: some View {
    Button {
      showingShortcuts.toggle()
    } label: {
      Label("Shortcut exceptions", systemImage: "keyboard")
    }.buttonStyle(.borderless).popover(isPresented: $showingShortcuts) { ShortcutExceptions() }
  }

  private func viewer(for computer: RemoteComputer) -> ViewerWindow? {
    directory.viewer.flatMap {
      $0.session.computer.connection.id == computer.connection.id ? $0 : nil
    }
  }

  private func canView(_ computer: RemoteComputer) -> Bool {
    computer.supportsDesktop && computer.reachable(directory.presence[computer.connection.id])
  }

  private func open(_ computer: RemoteComputer, control: Bool, mode: ViewerSession.Mode = .desktop)
  {
    guard let client = model.computerClient else { return }
    if directory.viewer != nil && viewer(for: computer) == nil {
      replacement = Replacement(computer: computer, control: control, mode: mode)
    } else {
      directory.open(computer, client: client, control: control, mode: mode)
    }
  }

  private func details(_ computer: RemoteComputer) -> some View {
    let presence = directory.presence[computer.connection.id]
    let viewer = viewer(for: computer)
    let reachable = computer.reachable(presence)
    let showDesktop = desktop && (canView(computer) || viewer?.session.mode == .desktop)
    return VStack(alignment: .leading, spacing: 16) {
      HStack(spacing: 10) {
        VStack(alignment: .leading, spacing: 6) {
          Text(computer.name).font(.title.bold()).lineLimit(1).help(computer.name)
          HStack(spacing: 6) {
            status(computer, in: list)
            if let system = presence?.osVersion {
              Text("·  \(system)").font(.caption).foregroundStyle(.secondary).lineLimit(1)
            }
          }
        }
        Spacer()
        if let viewer {
          Button("Show window") { viewer.showWindow(nil) }.buttonStyle(.borderedProminent)
        } else if canView(computer) {
          Button {
            open(computer, control: false)
          } label: {
            Label("View only", systemImage: "eye")
          }
          Button {
            open(computer, control: true)
          } label: {
            Label("Take control", systemImage: "cursorarrow")
          }.buttonStyle(.borderedProminent)
        } else if !reachable {
          Button("Refresh", action: refresh)
        }
      }.controlSize(.large)
      VStack(alignment: .leading, spacing: 8) {
        HStack(spacing: 8) {
          tab("Dashboard", symbol: "waveform.path.ecg", selected: !showDesktop) { desktop = false }
          if reachable, computer.supportsTerminal {
            Button {
              open(computer, control: false, mode: .terminal)
            } label: {
              Label("Terminal", systemImage: "terminal")
            }.buttonStyle(.borderless)
          }
          if canView(computer) || viewer?.session.mode == .desktop {
            tab("Desktop", symbol: "display", selected: showDesktop) { desktop = true }
          }
        }
        Divider()
      }
      if showDesktop {
        preview(computer, viewer: viewer)
      } else if computer.shared {
        ContentUnavailableView(
          "Shared with you", systemImage: "person.2",
          description: Text(
            viewer == nil
              ? "Availability is checked when you connect."
              : "Resource data isn’t available for this shared computer.")
        )
        .frame(maxWidth: .infinity, maxHeight: .infinity)
      } else if !reachable {
        if directory.loading && presence == nil {
          ProgressView("Checking status…").frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
          ContentUnavailableView(
            presence?.status == .offline ? "This computer is offline" : "Status unavailable",
            systemImage: "wifi.slash",
            description: Text("Make sure Okou is online on this computer, then refresh the list.")
          )
          .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
      } else if computer.supportsResources, let client = model.computerClient {
        ComputerDashboard(
          computer: computer, client: client, visible: directory.visible,
          revision: directory.revision)
      } else {
        ContentUnavailableView(
          "Resource data unavailable", systemImage: "waveform.path.ecg",
          description: Text("This computer doesn’t support resource monitoring.")
        )
        .frame(maxWidth: .infinity, maxHeight: .infinity)
      }
      HStack {
        if let input = viewer?.session.input, input.hasVideo {
          Label(
            input.controlling ? "Controlling desktop" : "Viewing desktop", systemImage: "display")
        } else if viewer?.session.mode == .terminal {
          Text("Terminal window open")
        } else if let viewer {
          Text(viewer.session.error ?? "Connecting…").lineLimit(1)
        } else if computer.supportsDesktop {
          Label("Screen not connected", systemImage: "display")
        } else {
          Text("Remote Desktop isn’t available on this computer.")
        }
        Spacer()
        shortcuts
      }.font(.callout).foregroundStyle(.secondary)
    }.padding(24)
  }

  private func tab(
    _ title: String, symbol: String, selected: Bool, action: @escaping () -> Void
  ) -> some View {
    Button(action: action) {
      Label(title, systemImage: symbol)
        .padding(.horizontal, 10).padding(.vertical, 7)
        .background(.primary.opacity(selected ? 0.08 : 0), in: RoundedRectangle(cornerRadius: 7))
        .contentShape(Rectangle())
    }.buttonStyle(.plain).accessibilityAddTraits(selected ? .isSelected : [])
  }

  private func preview(_ computer: RemoteComputer, viewer: ViewerWindow?) -> some View {
    ZStack {
      RoundedRectangle(cornerRadius: 14).fill(.quaternary)
      if let viewer, viewer.session.input?.hasVideo == true {
        VideoPreview(session: viewer.session).clipShape(RoundedRectangle(cornerRadius: 14))
          .onTapGesture { viewer.showWindow(nil) }
      } else {
        VStack(spacing: 14) {
          Image(systemName: "display").font(.system(size: 56, weight: .light))
          if let viewer, viewer.session.mode == .desktop {
            Text(viewer.session.error ?? "Connecting…")
          } else {
            Button("Preview screen") { open(computer, control: false) }
              .buttonStyle(.link).help("Connect in view-only mode")
          }
        }.foregroundStyle(.secondary).padding()
      }
    }
  }
}

private struct ShortcutExceptions: View {
  @AppStorage("viewer.sendAppSwitch") private var sendTab = true
  @AppStorage("viewer.sendSpotlight") private var sendSpace = true

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text("Keep on this Mac").font(.headline)
      Toggle("⌘ Tab · Switch apps", isOn: Binding(get: { !sendTab }, set: { sendTab = !$0 }))
      Toggle("⌘ Space · Spotlight", isOn: Binding(get: { !sendSpace }, set: { sendSpace = !$0 }))
      Text(
        "These exceptions apply to all computers in Remote mode. ⌘W and ⌘Q always stay on this Mac."
      )
      .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
    }.padding(16).frame(width: 290)
  }
}
