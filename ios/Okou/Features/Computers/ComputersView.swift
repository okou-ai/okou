import CCStateSwiftUI
import ChatData
import SwiftUI

func computerText(_ key: String.LocalizationValue) -> String {
  String(localized: key, table: "Computers")
}

struct ComputerDestination: View {
  let resources: RemoteDeviceResources
  let webURL: URL
  @ResolvedValue private var enabled: Bool?

  init(resources: RemoteDeviceResources, webURL: URL) {
    self.resources = resources
    self.webURL = webURL
    _enabled = ResolvedValue(resources.computersEnabled)
  }

  var body: some View {
    if enabled == true {
      ComputersView(resources: resources)
    } else {
      RemoteDevicesView(resources: resources, webURL: webURL)
    }
  }
}

private struct ComputersView: View {
  let resources: RemoteDeviceResources
  @LoadableValue private var directory: Loadable<ChatComputerDirectory>
  @Environment(\.scenePhase) private var scenePhase
  @State private var detail: UUID?
  @State private var guide = false
  @State private var session: ComputerSelection?

  init(resources: RemoteDeviceResources) {
    self.resources = resources
    _directory = LoadableValue(task: resources.computers, keepLast: true)
  }

  var body: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: OkouSpace.md) {
        switch directory {
        case .loading: ProgressView().frame(maxWidth: .infinity)
        case .hasError:
          ComputerLoadError(resources: resources)
        case .hasData(let snapshot):
          if snapshot.computers.isEmpty {
            empty(full: snapshot.full)
          } else {
            group(
              computerText("My computers"), entries: snapshot.mine,
              count: snapshot.limit.map { "\(snapshot.used) / \($0)" })
            if snapshot.mine.isEmpty {
              Button(computerText("Connect a computer")) { guide = true }
                .buttonStyle(OkouButtonStyle(isPrimary: false))
            }
            if !snapshot.shared.isEmpty {
              group(computerText("Shared with me"), entries: snapshot.shared)
                .padding(.top, OkouSpace.sm)
            }
          }
        }
      }
      .padding(.horizontal, OkouSpace.lg)
      .padding(.vertical, OkouSpace.md)
      .frame(maxWidth: OkouControl.readableWidth)
      .frame(maxWidth: .infinity)
    }
    .background(OkouGroupedColor.background)
    .navigationTitle(computerText("Computers"))
    .navigationBarTitleDisplayMode(.inline)
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        Button {
          guide = true
        } label: {
          OkouToolbarIcon("plus")
        }
        .accessibilityLabel(computerText("Connect a computer"))
        .accessibilityIdentifier("computers-add")
      }
    }
    .navigationDestination(isPresented: $guide) {
      if case .hasData(let snapshot) = directory {
        ComputerSetup(resources: resources, initial: snapshot)
      } else {
        ComputerLoadError(resources: resources)
      }
    }
    .navigationDestination(item: $detail) { id in
      ComputerDetails(resources: resources, id: id)
    }
    .fullScreenCover(item: $session) { selection in
      ComputerSessionView(resources: resources, selection: selection)
    }
    .refreshable { await resources.reload() }
    .onAppear { resources.refresh() }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active, session == nil { resources.refresh() }
    }
  }

  private func empty(full: Bool) -> some View {
    VStack(spacing: OkouSpace.lg) {
      ComputerSetupIllustration()
      Text(computerText("Connect your first computer"))
        .font(.okou(.title2).weight(.semibold))
      Text(
        computerText("View your desktop, use a terminal or let your agent work on your computer.")
      )
      .foregroundStyle(OkouColor.mutedForeground)
      if full {
        Text(computerText("This workspace has reached its computer limit."))
      } else {
        Button(computerText("Connect a computer")) { guide = true }
          .buttonStyle(OkouButtonStyle(isPrimary: true))
      }
    }
    .multilineTextAlignment(.center)
    .padding(.top, OkouSpace.hero)
    .padding(OkouSpace.xl)
  }

  private func group(_ title: String, entries: [ChatComputer], count: String? = nil) -> some View {
    VStack(spacing: OkouSpace.ten) {
      HStack {
        Text(title)
        Spacer()
        if let count { Text(count).monospacedDigit() }
      }
      .font(.okou(.subheadline))
      .foregroundStyle(OkouColor.mutedForeground)
      .padding(.horizontal, OkouSpace.md)
      ForEach(entries) { computer in
        VStack(spacing: OkouSpace.md) {
          Button {
            detail = computer.id
          } label: {
            ComputerLabel(computer: computer, chevron: true)
              .contentShape(Rectangle())
          }
          .buttonStyle(.plain)
          ComputerActions(computer: computer, viewer: resources.viewer, selection: $session)
          ComputerAccessSummary(computer: computer) { detail = computer.id }
        }
        .padding(OkouSpace.md)
        .background(OkouColor.card, in: RoundedRectangle(cornerRadius: OkouRadius.card))
      }
    }
  }
}

struct ComputerLoadError: View {
  let resources: RemoteDeviceResources

  var body: some View {
    ContentUnavailableView {
      Text(computerText("Couldn’t load computers"))
    } actions: {
      Button(computerText("Try again")) { resources.refresh() }
    }
  }
}

struct ComputerLabel: View {
  let computer: ChatComputer
  var chevron = false

  var body: some View {
    HStack(spacing: OkouSpace.md) {
      ComputerImage(computer: computer).frame(width: 56)
      VStack(alignment: .leading, spacing: OkouSpace.xs) {
        Text(verbatim: computer.device.displayName).font(.okou(.headline))
          .foregroundStyle(OkouColor.foreground)
          .lineLimit(2)
        ComputerStatus(computer: computer)
      }
      Spacer(minLength: 0)
      if chevron {
        OkouIcon("chevron-right", size: OkouIconSize.inline)
          .foregroundStyle(OkouColor.mutedForeground)
      }
    }
  }
}

struct ComputerImage: View {
  let computer: ChatComputer

  private var image: String {
    if computer.shared { return "ComputerDisplay" }
    if computer.isMac {
      return computer.device.displayName.localizedCaseInsensitiveContains("mac mini")
        ? "ComputerMini" : "ComputerMac"
    }
    return computer.device.software?.product == "node" ? "ComputerServer" : "ComputerDisplay"
  }

  var body: some View {
    Image(image).resizable().scaledToFit().accessibilityHidden(true)
  }
}

struct ComputerStatus: View {
  let computer: ChatComputer

  var body: some View {
    HStack(spacing: OkouSpace.six) {
      if !computer.shared {
        Circle()
          .fill(computer.reachable ? OkouStatusColor.success : OkouColor.mutedForeground)
          .frame(width: OkouSpace.six, height: OkouSpace.six)
      }
      Text(status)
    }
    .font(.okou(.footnote))
    .foregroundStyle(OkouColor.mutedForeground)
  }

  private var status: String {
    if computer.shared { return computerText("Shared with me") }
    guard let host = computer.host else {
      return computer.connection == nil
        ? computerText("No connection") : computerText("Status unavailable")
    }
    if host.status == "offline" {
      guard let last = computer.lastSeen else { return computerText("Offline") }
      return computerText("Offline") + " · " + last.formatted(.relative(presentation: .named))
    }
    guard computer.reachable else { return computerText("Status unavailable") }
    return [computerText("Online"), computer.platform].compactMap { $0 }.joined(separator: " · ")
  }
}

extension ChatComputer {
  var platform: String? {
    if isMac { return "macOS" }
    guard let version = host?.osVersion, !version.isEmpty else { return nil }
    return version.localizedCaseInsensitiveContains("linux") ? "Linux" : version
  }
}

struct ComputerSelection: Identifiable {
  let computer: ChatComputer
  let mode: ChatComputer.Mode
  var id: UUID { computer.id }

  @MainActor func matches(_ stream: ComputerStream) -> Bool {
    id == stream.selection.id && mode == stream.mode && computer.session(mode) == stream.session
  }
}

struct ComputerActions: View {
  let computer: ChatComputer
  let viewer: ComputerViewer
  @Binding var selection: ComputerSelection?
  @State private var replacing: ComputerSelection?
  @Environment(\.dynamicTypeSize) private var typeSize

  var body: some View {
    if computer.canOpenDesktop || computer.canOpenTerminal {
      let layout =
        typeSize.isAccessibilitySize
        ? AnyLayout(VStackLayout(spacing: OkouSpace.sm))
        : AnyLayout(HStackLayout(spacing: OkouSpace.sm))
      layout {
        if computer.canOpenDesktop { action(.desktop) }
        if computer.canOpenTerminal { action(.terminal) }
      }
      .alert(
        computerText("End Picture in Picture?"),
        isPresented: Binding(get: { replacing != nil }, set: { if !$0 { replacing = nil } }),
        presenting: replacing
      ) { next in
        Button("Cancel", role: .cancel) {}
        Button(computerText("End viewing"), role: .destructive) {
          viewer.close()
          selection = next
        }
      }
    }
  }

  private func action(_ mode: ChatComputer.Mode) -> some View {
    let desktop = mode == .desktop
    return Button {
      let next = ComputerSelection(computer: computer, mode: mode)
      if let current = viewer.floating, !next.matches(current) {
        replacing = next
      } else {
        selection = next
      }
    } label: {
      HStack(spacing: OkouSpace.six) {
        OkouIcon(desktop ? "monitor" : "terminal", size: OkouIconSize.inline)
        Text(desktop ? computerText("Desktop") : computerText("Terminal"))
          .font(.okou(.subheadline).weight(.medium))
      }
      .frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget)
      .foregroundStyle(desktop ? OkouColor.background : OkouColor.foreground)
      .background(
        desktop ? OkouColor.foreground : OkouGroupedColor.background,
        in: RoundedRectangle(cornerRadius: OkouRadius.control))
    }
    .buttonStyle(.plain)
    .accessibilityIdentifier(desktop ? "computer-desktop" : "computer-terminal")
  }
}
