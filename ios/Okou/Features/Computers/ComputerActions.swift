import CCStateSwiftUI
import ChatData
import SwiftUI

/// Rows and details observe the same per-host task. Only the name and
/// capabilities survive a directory refresh, never a stale online badge.
struct ComputerPresence<Content: View>: View {
  let entry: ComputerRead
  let refreshing: Bool
  let expired: Bool
  let content: (ChatComputer, Bool) -> Content
  @LoadableValue private var result: Loadable<ChatComputer>

  init(
    _ entry: ComputerRead, refresh: LoadableState, request: ComputerRequest?,
    @ViewBuilder content: @escaping (ChatComputer, Bool) -> Content
  ) {
    self.entry = entry
    refreshing = refresh == .loading
    expired = request?.deviceID == entry.id && request?.expired == true
    self.content = content
    _result = LoadableValue(task: entry.value)
  }

  var body: some View {
    let computer = entry.computer
    let checking =
      !computer.shared && computer.connection != nil
      && (refreshing || !expired && result.state == .loading)
    content(refreshing ? computer : result.data ?? computer, checking)
  }
}

/// A pending choice belongs to this presentation, not to the workspace or
/// an individual row. Changing it cancels only the wait for the shared read.
struct ComputerRequest: Identifiable {
  let id = UUID()
  let deadline = ContinuousClock.now.advanced(by: .seconds(3))
  var expired = false
  var activeID: UUID? { expired ? nil : id }
  let deviceID: UUID
  let connectionID: UUID
  let mode: ChatComputer.Mode
  var watching = false
}

struct ComputerPresentation: ViewModifier {
  let resources: RemoteDeviceResources
  @Binding var request: ComputerRequest?
  var onDismiss: (() -> Void)?
  @Environment(\.scenePhase) private var scenePhase
  @State private var session: ComputerSelection?
  @State private var replacing: ComputerSelection?

  func body(content: Content) -> some View {
    content
      .task(id: request?.activeID) { [request] in
        if let request, !request.expired { await open(request) }
      }
      .task(id: request?.activeID) {
        guard let choice = request, !choice.expired else { return }
        do { try await Task.sleep(until: choice.deadline, clock: .continuous) } catch { return }
        guard !Task.isCancelled, request?.activeID == choice.id else { return }
        request?.expired = true
      }
      .onDisappear { cancel() }
      .onChange(of: scenePhase) { _, phase in
        if phase != .active { cancel() }
      }
      .alert(
        computerText("End Picture in Picture?"),
        isPresented: Binding(get: { replacing != nil }, set: { if !$0 { replacing = nil } }),
        presenting: replacing
      ) { next in
        Button("Cancel", role: .cancel) {}
        Button(computerText("End viewing"), role: .destructive) {
          resources.viewer.close()
          session = next
        }
      }
      .fullScreenCover(item: $session, onDismiss: onDismiss) { selection in
        ComputerSessionView(resources: resources, selection: selection)
      }
  }

  private func cancel() {
    request = nil
    replacing = nil
  }

  private func open(_ choice: ComputerRequest) async {
    do {
      let computer = try await resources.readyComputer(
        id: choice.deviceID, connectionID: choice.connectionID, mode: choice.mode)
      try Task.checkCancellation()
      guard request?.activeID == choice.id, .now < choice.deadline, scenePhase == .active else {
        return
      }
      request = nil
      let next = ComputerSelection(computer: computer, mode: choice.mode, watching: choice.watching)
      if let current = resources.viewer.floating, !next.matches(current) {
        replacing = next
      } else {
        session = next
      }
    } catch {
      // Presence errors are rendered by the row. Never present a cancelled choice.
      if !Task.isCancelled, request?.activeID == choice.id { request = nil }
    }
  }
}

struct ComputerActions: View {
  let computer: ChatComputer
  let checking: Bool
  @Binding var request: ComputerRequest?
  let retry: () -> Void
  var offersViewOnly = false
  @Environment(\.dynamicTypeSize) private var typeSize

  var body: some View {
    if computer.supports(.desktop) || computer.supports(.terminal) {
      let layout =
        typeSize.isAccessibilitySize
        ? AnyLayout(VStackLayout(spacing: OkouSpace.sm))
        : AnyLayout(HStackLayout(spacing: OkouSpace.sm))
      if let request, !request.expired, request.deviceID == computer.id {
        layout {
          if request.mode == .terminal { cancel }
          OkouLoadingRow("\(computerText("Checking connection…"))")
            .frame(minHeight: OkouControl.minimumTarget)
          if request.mode == .desktop { cancel }
        }
      } else if checking || computer.reachable {
        layout {
          if computer.supports(.desktop) {
            action(.desktop)
            if offersViewOnly { action(.desktop, watching: true) }
          }
          if computer.supports(.terminal) { action(.terminal) }
        }
      } else {
        Button {
          request = nil
          retry()
        } label: {
          Text(
            computer.host?.status == "offline"
              ? computerText("Check connection") : computerText("Try again")
          )
          .font(.okou(.subheadline).weight(.medium))
          .frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget)
          .background(
            OkouGroupedColor.background, in: RoundedRectangle(cornerRadius: OkouRadius.control))
        }
        .okouPlainButtonStyle()
        .accessibilityValue(Text(verbatim: computer.device.displayName))
      }
    }
  }

  private var cancel: some View {
    Button("Cancel", role: .cancel) { request = nil }
      .frame(minWidth: OkouControl.minimumTarget, minHeight: OkouControl.minimumTarget)
  }

  private func action(_ mode: ChatComputer.Mode, watching: Bool = false) -> some View {
    let desktop = mode == .desktop && !watching
    return Button {
      guard let connection = computer.connection else { return }
      request = ComputerRequest(
        deviceID: computer.id, connectionID: connection.id, mode: mode, watching: watching)
    } label: {
      HStack(spacing: OkouSpace.six) {
        if !offersViewOnly || typeSize.isAccessibilitySize {
          OkouIcon(desktop ? "monitor" : "terminal", size: OkouIconSize.inline)
        }
        Text(
          watching
            ? computerText("View only")
            : desktop ? computerText("Desktop") : computerText("Terminal")
        )
        .font(.okou(.subheadline).weight(.medium))
      }
      .frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget)
      .foregroundStyle(desktop ? OkouColor.background : OkouColor.foreground)
      .background(
        desktop ? OkouColor.foreground : OkouGroupedColor.background,
        in: RoundedRectangle(cornerRadius: OkouRadius.control))
    }
    .okouPlainButtonStyle()
    .accessibilityValue(Text(verbatim: computer.device.displayName))
    .accessibilityIdentifier(
      watching ? "computer-view-only" : desktop ? "computer-desktop" : "computer-terminal")
  }
}
