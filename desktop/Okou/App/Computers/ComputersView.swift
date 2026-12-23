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
        selection = list.first(where: { !$0.shared })?.id ?? list.first?.id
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

  func open(_ computer: RemoteComputer, client: ComputerClient, control: Bool) {
    if let viewer, viewer.session.computer.connection.id == computer.connection.id {
      viewer.showWindow(nil)
      return
    }
    viewer?.close()
    let window = ViewerWindow(computer: computer, client: client, control: control)
    window.onClose = { [weak self] in self?.viewer = nil }
    viewer = window
    window.showWindow(nil)
  }
}

struct ComputersView: View {
  @ObservedObject var model: DesktopModel
  @ObservedObject var directory: ComputersModel
  @State private var query = ""
  @State private var showingShortcuts = false

  private var shown: [RemoteComputer] {
    directory.computers.filter { query.isEmpty || $0.name.localizedCaseInsensitiveContains(query) }
  }

  var body: some View {
    HStack(spacing: 0) {
      sidebar
      Divider()
      Group {
        if let computer = shown.first(where: { $0.id == directory.selection }) ?? shown.first {
          details(computer)
        } else if directory.loading {
          ProgressView("Finding computers…")
        } else if directory.error != nil {
          Button("Try again") { directory.revision = UUID() }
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
    .onChange(of: model.runtime.hostId) { directory.revision = UUID() }
  }

  private var sidebar: some View {
    VStack(spacing: 12) {
      HStack {
        Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
        TextField("Search", text: $query).textFieldStyle(.plain)
        Button {
          directory.revision = UUID()
        } label: {
          Image(systemName: "arrow.clockwise")
        }.buttonStyle(.borderless).help("Refresh computers")
      }
      .padding(8)
      .background(.quaternary, in: RoundedRectangle(cornerRadius: 8))
      if let error = directory.error {
        Text(error).font(.callout).foregroundStyle(.secondary)
      }
      ScrollView {
        VStack(alignment: .leading, spacing: 5) {
          rows(shared: false)
          rows(shared: true)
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

  @ViewBuilder private func rows(shared: Bool) -> some View {
    let computers = shown.filter { $0.shared == shared }
    if !computers.isEmpty {
      Text(shared ? "Shared with me" : "My computers")
        .font(.caption.weight(.semibold)).foregroundStyle(.secondary)
        .padding(.leading, 8).padding(.top, 12).padding(.bottom, 4)
      ForEach(computers) { computer in
        let selected =
          shown.contains(where: { $0.id == directory.selection })
          ? computer.id == directory.selection : computer.id == shown.first?.id
        Button {
          directory.selection = computer.id
        } label: {
          HStack(spacing: 12) {
            computerIcon(name: computer.name, mac: computer.isMac)
            VStack(alignment: .leading, spacing: 4) {
              Text(computer.name).fontWeight(.medium).lineLimit(1)
              status(computer)
            }
            Spacer(minLength: 0)
          }
          .padding(10).contentShape(Rectangle())
          .background(.primary.opacity(selected ? 0.09 : 0), in: RoundedRectangle(cornerRadius: 10))
        }.buttonStyle(.plain).accessibilityAddTraits(selected ? .isSelected : [])
      }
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

  private func status(_ computer: RemoteComputer) -> some View {
    let presence = directory.presence[computer.connection.id]
    let connected =
      directory.viewer?.session.computer.id == computer.id
      && directory.viewer?.session.input?.hasVideo == true
    let label =
      connected
      ? "Connected"
      : computer.shared
        ? "Shared"
        : presence?.status == .online
          ? "Online"
          : presence?.status == .offline
            ? "Offline"
            : directory.loading ? "Checking…" : "Unknown"
    return HStack(spacing: 5) {
      Circle().fill(connected || presence?.status == .online ? Color.green : Color.secondary)
        .frame(width: 7, height: 7)
      Text(label)
    }.foregroundStyle(.secondary).font(.caption)
  }

  private func details(_ computer: RemoteComputer) -> some View {
    let presence = directory.presence[computer.connection.id]
    let canView = computer.supportsDesktop && computer.reachable(presence)
    let viewer =
      directory.viewer?.session.computer.connection.id == computer.connection.id
      ? directory.viewer : nil
    return VStack(alignment: .leading, spacing: 20) {
      HStack(spacing: 10) {
        VStack(alignment: .leading, spacing: 6) {
          Text(computer.name).font(.title.bold()).lineLimit(1).help(computer.name)
          HStack(spacing: 6) {
            status(computer)
            if let system = presence?.osVersion {
              Text("·  \(system)").font(.caption).foregroundStyle(.secondary).lineLimit(1)
            }
          }
        }
        Spacer()
        if let viewer {
          Button("Show window") { viewer.showWindow(nil) }.buttonStyle(.borderedProminent)
        } else {
          Button {
            open(computer, control: false)
          } label: {
            Label("View only", systemImage: "eye")
          }.disabled(!canView)
          Button {
            open(computer, control: true)
          } label: {
            Label("Take control", systemImage: "cursorarrow")
          }.disabled(!canView).buttonStyle(.borderedProminent)
        }
      }.controlSize(.large)
      ZStack {
        RoundedRectangle(cornerRadius: 14).fill(.quaternary)
        if let viewer, viewer.session.input?.hasVideo == true {
          VideoPreview(session: viewer.session).clipShape(RoundedRectangle(cornerRadius: 14))
            .onTapGesture { viewer.showWindow(nil) }
        } else {
          VStack(spacing: 14) {
            Image(systemName: "display").font(.system(size: 56, weight: .light)).foregroundStyle(
              .secondary)
            if let viewer {
              Text(viewer.session.error ?? "Connecting…")
            } else if canView {
              Button("Preview screen") { open(computer, control: false) }
                .buttonStyle(.link).help("Connect in view-only mode")
            } else if !computer.supportsDesktop {
              Text("Remote Desktop isn’t available on this computer.")
            } else if directory.loading {
              ProgressView().controlSize(.small)
            } else {
              Text(
                presence?.status == .offline
                  ? "This computer is offline." : "Can’t check this computer’s status.")
              Button("Refresh") { directory.revision = UUID() }
            }
          }.foregroundStyle(.secondary).padding()
        }
      }
      HStack {
        Button {
          showingShortcuts.toggle()
        } label: {
          Label("Shortcut exceptions", systemImage: "keyboard")
        }.popover(isPresented: $showingShortcuts) { ShortcutExceptions() }
        Spacer()
        if let url = computer.terminalURL(platform: model.configuration.platformUrl) {
          Link(destination: url) { Label("Terminal ↗", systemImage: "terminal") }
            .disabled(!computer.reachable(presence)).help("Open Terminal in your browser")
        }
      }.buttonStyle(.borderless)
    }.padding(28)
  }

  private func open(_ computer: RemoteComputer, control: Bool) {
    guard let client = model.computerClient else { return }
    directory.open(computer, client: client, control: control)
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
