import CCStateSwiftUI
import ChatData
import SwiftUI

func computerText(_ key: String.LocalizationValue) -> String {
  String(localized: key, table: "Computers")
}

struct ComputersView: View {
  let resources: RemoteDeviceResources
  let close: (() -> Void)?
  @LoadableValue private var directory: Loadable<ComputerDirectoryRead>
  @LoadableStatus<ComputerDirectoryRead> private var refresh: LoadableState
  @ResolvedValue private var saved: [SavedComputer]?
  @ResolvedValue private var recent: [UUID: Int]?
  @Environment(\.scenePhase) private var scenePhase
  @State private var detail: UUID?
  @State private var guide = false
  @State private var request: ComputerRequest?

  init(resources: RemoteDeviceResources, close: (() -> Void)? = nil) {
    self.resources = resources
    self.close = close
    _directory = LoadableValue(task: resources.computers, keepLast: true)
    _refresh = LoadableStatus(task: resources.computers)
    _saved = ResolvedValue(resources.savedComputers)
    _recent = ResolvedValue(resources.recentAccess)
  }

  private var retainedAfterFailure: [SavedComputer]? {
    guard case .hasError(let error) = directory, let saved, !saved.isEmpty,
      error is URLError || ChatRequestFailure.isTransient(error)
    else { return nil }
    return saved
  }

  var body: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: OkouSpace.md) {
        switch directory {
        case .loading:
          if let saved, !saved.isEmpty {
            savedRows(saved)
          } else {
            OkouLoadingRow("\(computerText("Loading devices…"))")
          }
        case .hasError:
          if let retainedAfterFailure {
            savedRows(retainedAfterFailure)
          } else {
            ComputerLoadError(resources: resources)
          }
        case .hasData(let list):
          let snapshot = list.directory
          let order = recent ?? [:]
          if snapshot.computers.isEmpty {
            empty()
          } else {
            group(
              computerText("My devices"), entries: list.ordered(list.mine, recent: order))
            if snapshot.mine.isEmpty {
              Button(computerText("Connect device")) { guide = true }
                .buttonStyle(OkouButtonStyle(isPrimary: false))
            }
            if !snapshot.shared.isEmpty {
              let shared = list.ordered(list.shared, recent: order)
              group(computerText("Shared with me"), entries: shared)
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
    .overlay(alignment: .bottom) {
      if retainedAfterFailure != nil, refresh != .loading {
        ComputerRefreshFailure()
      }
    }
    .background(OkouGroupedColor.background)
    .scrollEdgeEffectStyle(.soft, for: .top)
    .navigationTitle(computerText("Devices"))
    .navigationBarTitleDisplayMode(.inline)
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        Button {
          request = nil
          guide = true
        } label: {
          OkouToolbarIcon("plus")
        }
        .accessibilityLabel(computerText("Connect device"))
        .disabled(directory.data == nil)
        .accessibilityIdentifier("computers-add")
      }
      if let close {
        ToolbarSpacer(.fixed, placement: .topBarTrailing)
        OkouCloseToolbarItem(action: close)
      }
    }
    .navigationDestination(isPresented: $guide) {
      if case .hasData(let snapshot) = directory {
        ComputerSetup(resources: resources, initial: snapshot.directory)
      } else {
        ComputerLoadError(resources: resources)
      }
    }
    .navigationDestination(item: $detail) { id in
      ComputerDetails(resources: resources, id: id)
    }
    .modifier(ComputerPresentation(resources: resources, request: $request))
    .refreshable {
      request = nil
      await resources.reload()
    }
    .onAppear {
      if refresh != .loading { resources.refresh() }
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active, resources.viewer.current == nil { resources.refresh() }
    }
  }

  private func savedRows(_ computers: [SavedComputer]) -> some View {
    let order = recent ?? [:]
    let entries = computers.sorted { (order[$0.id] ?? 0) > (order[$1.id] ?? 0) }
    return group(computerText("My devices"), entries: entries) { entry in
      ComputerHeader(
        name: entry.displayName,
        picture: ComputerImage(name: entry.displayName, kind: entry.hostKind), chevron: false
      ) {
        Text(verbatim: "")
          .font(.okou(.footnote))
          .lineLimit(1, reservesSpace: true)
          .accessibilityHidden(true)
      }
    }
  }

  private func empty() -> some View {
    VStack(spacing: OkouSpace.lg) {
      ComputerSetupIllustration()
      Text(computerText("Connect your first device"))
        .font(.okou(.title2).weight(.semibold))
      Text(computerText("Connect a device to use its apps and files in a chat."))
        .foregroundStyle(OkouColor.mutedForeground)
      Button(computerText("Connect device")) { guide = true }
        .buttonStyle(OkouButtonStyle(isPrimary: true))
    }
    .multilineTextAlignment(.center)
    .padding(.top, OkouSpace.hero)
    .padding(OkouSpace.xl)
  }

  private func group<Entry: Identifiable, Row: View>(
    _ title: String, entries: [Entry], @ViewBuilder row: @escaping (Entry) -> Row
  ) -> some View {
    VStack(spacing: OkouSpace.ten) {
      HStack {
        Text(title)
        Spacer()
      }
      .font(.okou(.subheadline))
      .foregroundStyle(OkouColor.mutedForeground)
      .padding(.horizontal, OkouSpace.md)
      ForEach(entries) { entry in
        row(entry)
          .padding(OkouSpace.md)
          .modifier(OkouSurfaceStyle())
      }
    }
  }

  private func group(_ title: String, entries: [ComputerRead]) -> some View {
    group(title, entries: entries) { entry in
      ComputerPresence(entry, refresh: refresh, request: request) { computer, checking in
        VStack(spacing: OkouSpace.md) {
          Button {
            request = nil
            detail = computer.id
          } label: {
            ComputerLabel(computer: computer, checking: checking, chevron: true)
              .contentShape(Rectangle())
          }
          .okouPlainButtonStyle()
          ComputerActions(
            computer: computer, checking: checking, request: $request,
            retry: { resources.retry(entry) })
          ComputerAccessSummary(computer: computer) {
            request = nil
            detail = computer.id
          }
        }
      }
    }
  }
}

private struct ComputerRefreshFailure: View {
  @State private var dismissed = false

  var body: some View {
    if !dismissed {
      ChatFeedbackSurface(
        message: computerText("Couldn’t refresh. Showing the last loaded devices."),
        icon: "circle-alert", action: {}, dismiss: { dismissed = true }
      )
      .frame(maxWidth: OkouControl.readableWidth)
      .padding(.horizontal, OkouSpace.lg)
      .padding(.bottom, OkouSpace.sm)
    }
  }
}

struct ComputerLoadError: View {
  let resources: RemoteDeviceResources
  var title: String.LocalizationValue = "Couldn’t load devices"

  var body: some View {
    ContentUnavailableView {
      Text(computerText(title))
    } actions: {
      Button(computerText("Try again")) { resources.refresh() }
    }
  }
}

struct ComputerLabel: View {
  let computer: ChatComputer
  let checking: Bool
  var chevron = false

  var body: some View {
    ComputerHeader(
      name: computer.device.displayName,
      picture: ComputerImage(computer: computer),
      chevron: chevron
    ) {
      ComputerStatus(computer: computer, checking: checking)
    }
  }
}

private struct ComputerHeader<Status: View>: View {
  let name: String
  let picture: ComputerImage
  let chevron: Bool
  @ViewBuilder let status: () -> Status

  var body: some View {
    HStack(spacing: OkouSpace.md) {
      picture.frame(width: 56)
      VStack(alignment: .leading, spacing: OkouSpace.xs) {
        Text(verbatim: name).font(.okou(.headline))
          .foregroundStyle(OkouColor.foreground)
          .lineLimit(2)
        status()
      }
      Spacer(minLength: 0)
      OkouIcon("chevron-right", size: OkouIconSize.inline)
        .foregroundStyle(OkouColor.mutedForeground)
        .opacity(chevron ? 1 : 0)
        .accessibilityHidden(true)
    }
  }
}

struct ComputerImage: View {
  private let image: String

  init(computer: ChatComputer) {
    let kind: ChatRemoteDevice.Connection.Kind?
    if computer.isAndroid {
      kind = .android
    } else if computer.shared {
      kind = nil
    } else if computer.isMac {
      kind = .desktop
    } else {
      kind = computer.device.software?.product == "node" ? .standalone : nil
    }
    self.init(name: computer.device.displayName, kind: kind)
  }

  init(name: String, kind: ChatRemoteDevice.Connection.Kind?) {
    switch kind {
    case .android: image = "ComputerPhone"
    case .desktop:
      image = name.localizedCaseInsensitiveContains("mac mini") ? "ComputerMini" : "ComputerMac"
    case .standalone: image = "ComputerServer"
    case nil: image = "ComputerDisplay"
    }
  }

  var body: some View {
    Image(image).resizable().scaledToFit().accessibilityHidden(true)
  }
}

struct ComputerStatus: View {
  let computer: ChatComputer
  let checking: Bool

  var body: some View {
    HStack(spacing: OkouSpace.six) {
      if !computer.shared, !checking {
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
    if checking { return computerText("Checking…") }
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
    if isAndroid { return "Android" }
    if isMac { return "macOS" }
    guard let version = host?.osVersion, !version.isEmpty else { return nil }
    return version.localizedCaseInsensitiveContains("linux") ? "Linux" : version
  }
}

struct ComputerSelection: Identifiable {
  let computer: ChatComputer
  let mode: ChatComputer.Mode
  var watching = false
  var id: UUID { computer.id }

  @MainActor func matches(_ stream: ComputerStream) -> Bool {
    id == stream.selection.id && mode == stream.mode && computer.session(mode) == stream.session
  }
}
