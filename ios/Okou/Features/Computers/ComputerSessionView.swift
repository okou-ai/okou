import AVKit
import ChatData
import SwiftUI
import UIKit

extension ComputerDisplays.Monitor {
  fileprivate var title: String { computerText("Display") + " \(id)" }
  fileprivate var label: String {
    let marker = primary ? " · " + computerText("Primary") : ""
    return title + marker + " · \(width) × \(height)"
  }
}

struct ComputerSessionView: View {
  let resources: RemoteDeviceResources
  let selection: ComputerSelection
  @Environment(\.dismiss) private var dismiss
  @State private var mode: ChatComputer.Mode
  @State private var stream: ComputerStream
  private var input: ComputerInput { stream.input }
  private var sessionState: ComputerFrame { stream.frame }
  @SceneStorage("okou.computer.trackpad") private var trackpad = false
  @State private var keyboard = false
  private var showsKeyboard: Bool { mode == .desktop && keyboard && sessionState.canType }
  private var zoom: Bool { stream.zoomed }
  @State private var sessions = false
  @State private var resume = ""
  @State private var end: String?
  @State private var orientationFailed = false

  init(
    resources: RemoteDeviceResources, selection: ComputerSelection,
    restored: ComputerStream? = nil
  ) {
    self.resources = resources
    self.selection = selection
    _mode = State(initialValue: selection.mode)
    let existing = restored ?? resources.viewer.floating
    if let existing, selection.matches(existing) {
      _stream = State(initialValue: existing)
    } else {
      _stream = State(initialValue: ComputerStream(resources: resources, selection: selection))
    }
  }

  private var computer: ChatComputer { selection.computer }

  var body: some View {
    @Bindable var pip = stream.pip
    GeometryReader { proxy in
      let wide = proxy.size.width > proxy.size.height && mode == .desktop
      VStack(spacing: OkouSpace.sm) {
        if !wide {
          header
          if computer.canOpenDesktop && computer.canOpenTerminal {
            Picker(computerText("Connection"), selection: $mode) {
              Text(computerText("Desktop")).tag(ChatComputer.Mode.desktop)
              Text(computerText("Terminal")).tag(ChatComputer.Mode.terminal)
            }
            .pickerStyle(.segmented)
            .padding(.horizontal, OkouSpace.lg)
          }
          if mode == .terminal { terminalBanner }
        }
        screen
        if mode == .desktop && !wide && sessionState.failure == nil {
          desktopTools
        }
      }
      .overlay(alignment: .topTrailing) {
        if wide {
          HStack(spacing: OkouSpace.xs) {
            displayMenu
            if stream.hasVideo && sessionState.failure == nil {
              pointerMode
              icon("keyboard", computerText("Keyboard")) { keyboard.toggle() }
                .disabled(!sessionState.canType)
              icon(controlSymbol, controlTitle, action: toggleControl)
            }
            pictureButton
            icon("maximize-2", computerText("Portrait")) { rotate(false) }
            icon("x", computerText("Close")) { dismiss() }
          }
          .background(.regularMaterial, in: Capsule())
        }
      }
    }
    // Each native surface follows its keyboard layout guide. Keep the outer stack still.
    .ignoresSafeArea(.keyboard, edges: .bottom)
    .background {
      if showsKeyboard, let desktop = stream.desktop {
        ComputerKeyboard(stream: stream, desktop: desktop, close: hideKeyboard)
          .id(stream.id)
          .allowsHitTesting(false)
      }
    }
    .disabled(pip.starting)
    .preferredColorScheme(.dark)
    .foregroundStyle(OkouColor.foreground)
    .background(OkouColor.background.ignoresSafeArea())
    .sheet(isPresented: $sessions) { terminalSessions }
    .alert(
      computerText("End this terminal for everyone?"),
      isPresented: Binding(
        get: { end != nil }, set: { if !$0 { end = nil } }
      )
    ) {
      Button("Cancel", role: .cancel) {}
      Button(computerText("End terminal"), role: .destructive) {
        if let end { input.send("end", end) }
      }
    } message: {
      Text(
        computerText("Running commands will stop. Closing the viewer keeps the terminal running."))
    }
    .alert(computerText("Couldn’t rotate the display."), isPresented: $orientationFailed) {}
    .alert(computerText("Couldn’t start Picture in Picture."), isPresented: $pip.failed) {}
    .onAppear { stream.pip.appeared() }
    .onDisappear {
      if sessionState.failure != nil, !stream.pip.retainsViewer { stream.close() }
    }
    .onChange(of: stream.pip.isFloating) { _, floating in
      if floating { dismiss() }
    }
    .onChange(of: sessionState) { _, value in
      if !value.canType { keyboard = false }
      if !value.current.isEmpty { resume = value.current }
    }
    .onChange(of: stream.displays?.epoch) { _, _ in
      keyboard = false
    }
    .onChange(of: mode) { _, _ in reconnect() }
    // A restored UIHostingController does not inherit the SwiftUI scene's
    // environment. Both presentation paths use the same app lifecycle event.
    .onReceive(
      NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)
    ) { _ in
      keyboard = false
      stream.suspend()
    }
    .privacySensitive()
  }

  private var header: some View {
    HStack(spacing: OkouSpace.sm) {
      Button {
        dismiss()
      } label: {
        OkouIcon("chevron-left", size: OkouIconSize.standard)
          .frame(minWidth: OkouControl.minimumTarget, minHeight: OkouControl.minimumTarget)
      }
      .accessibilityLabel(computerText("Close"))
      VStack(alignment: .leading, spacing: OkouSpace.two) {
        Text(verbatim: computer.device.displayName)
          .lineLimit(1).font(.okou(.headline))
        Text(status).okouSectionNote()
      }
      Spacer(minLength: 0)
      displayMenu
      if mode == .desktop, stream.hasVideo, sessionState.failure == nil { pointerMode }
      pictureButton
      if mode == .terminal, sessionState.phase == "ready" {
        Button {
          input.send("list")
          sessions = true
        } label: {
          HStack(spacing: OkouSpace.xs) {
            Text(sessionState.title(sessionState.current)).lineLimit(1)
            OkouIcon("chevron-down", size: OkouIconSize.inline)
          }
          .font(.okou(.subheadline))
          .frame(minHeight: OkouControl.minimumTarget)
        }
      }
    }
    .padding(.horizontal, OkouSpace.md)
  }

  @ViewBuilder private var displayMenu: some View {
    if mode == .desktop, sessionState.failure == nil, let catalog = stream.displays,
      catalog.showChoices
    {
      let selected = stream.selectedDisplay
      Menu {
        ForEach(catalog.displays) { display in
          Button {
            keyboard = false
            stream.selectDisplay(display.id)
          } label: {
            Label {
              Text(verbatim: display.label)
            } icon: {
              if display.id == selected?.id { OkouIcon("check", size: OkouIconSize.menu) }
            }
          }
        }
      } label: {
        HStack(spacing: OkouSpace.xs) {
          Text(verbatim: selected?.title ?? computerText("Displays")).lineLimit(1)
          OkouIcon("chevron-down", size: OkouIconSize.inline)
        }
        .font(.okou(.subheadline))
        .frame(minHeight: OkouControl.minimumTarget)
        .padding(.horizontal, OkouSpace.xs)
      }
      .accessibilityLabel(computerText("Displays"))
      .accessibilityValue(selected?.label ?? "")
      .accessibilityIdentifier("computer-display-menu")
    }
  }

  private var pointerMode: some View {
    let title = trackpad ? computerText("Trackpad") : computerText("Direct touch")
    let symbol = Image(systemName: trackpad ? "cursorarrow" : "hand.tap")
    return Button {
      trackpad.toggle()
    } label: {
      ViewThatFits(in: .horizontal) {
        HStack(spacing: OkouSpace.xs) {
          symbol
          Text(title)
        }
        .fixedSize()
        symbol
      }
      .font(.okou(.subheadline))
      .foregroundStyle(trackpad ? OkouColor.primaryForeground : OkouColor.foreground)
      .padding(.horizontal, OkouSpace.md)
      .frame(minWidth: OkouControl.minimumTarget, minHeight: OkouControl.inlineActionHeight)
      .background(trackpad ? OkouColor.primary : OkouColor.nestedFill, in: Capsule())
      .frame(minHeight: OkouControl.minimumTarget)
      .contentShape(Rectangle())
    }
    .buttonStyle(.plain)
    .accessibilityLabel(title)
    .accessibilityHint(
      trackpad ? computerText("Switch to direct touch") : computerText("Switch to trackpad")
    )
    .accessibilityIdentifier("computer-pointer-mode")
    .disabled(!sessionState.canType)
  }

  @ViewBuilder private var pictureButton: some View {
    if mode == .desktop, stream.hasVideo, sessionState.failure == nil, stream.pip.available {
      Button {
        keyboard = false
        stream.pip.start(stream)
      } label: {
        Image(uiImage: AVPictureInPictureController.pictureInPictureButtonStartImage)
          .renderingMode(.template)
          .foregroundStyle(OkouColor.foreground)
          .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
      }
      .accessibilityLabel(computerText("Start Picture in Picture"))
      .accessibilityIdentifier("computer-picture-in-picture")
    }
  }

  private var status: String {
    if sessionState.failure != nil { return computerText("Disconnected") }
    if sessionState.phase == "connecting" { return computerText("Connecting…") }
    return sessionState.canType ? computerText("In control") : computerText("View only")
  }

  private var screen: some View {
    ZStack {
      OkouMediaColor.scrim
      if stream.session != nil, sessionState.failure == nil {
        ComputerSurface(stream: stream, keyboard: showsKeyboard, trackpad: trackpad)
          .id(stream.id)
      }
      if let error = sessionState.failure {
        VStack(spacing: OkouSpace.md) {
          Text(error).multilineTextAlignment(.center)
          Button(computerText("Reconnect")) { reconnect() }
            .buttonStyle(OkouButtonStyle(isPrimary: true))
        }
        .padding(OkouSpace.xl)
      } else if let catalog = stream.displays, stream.selectedDisplay == nil {
        Text(
          catalog.displays.isEmpty
            ? computerText("Waiting for a display…")
            : computerText("Display disconnected. Choose another display.")
        )
        .multilineTextAlignment(.center)
        .padding(OkouSpace.xl)
      } else if sessionState.phase == "connecting" || (mode == .desktop && !stream.hasVideo) {
        ProgressView().tint(OkouMediaColor.foreground)
      } else if mode == .terminal && sessionState.current.isEmpty {
        Button(computerText("Terminal sessions")) { sessions = true }
      }
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity)
  }

  private var controlSymbol: String { sessionState.canType ? "lock" : "monitor" }
  private var controlTitle: String {
    sessionState.canType ? computerText("View only") : computerText("Take control")
  }

  private var desktopTools: some View {
    HStack {
      tool(zoom ? "zoom-out" : "zoom-in", zoom ? computerText("Fit") : computerText("Zoom")) {
        input.send("zoom")
      }
      tool("keyboard", computerText("Keyboard")) { keyboard.toggle() }.disabled(
        !sessionState.canType)
      tool("maximize-2", computerText("Landscape")) { rotate(true) }
      tool(controlSymbol, controlTitle, action: toggleControl)
    }
    .disabled(sessionState.phase == "connecting" || !stream.hasVideo)
    .padding(.horizontal, OkouSpace.md)
  }

  @ViewBuilder private var terminalBanner: some View {
    if sessionState.phase == "ready", !sessionState.control, !sessionState.current.isEmpty {
      HStack {
        Text(computerText("Viewing this terminal")).font(.okou(.subheadline))
        Spacer()
        Button(computerText("Take control")) { input.send("take", sessionState.current) }
          .buttonStyle(.bordered)
      }
      .padding(.horizontal, OkouSpace.lg)
    }
  }

  private var terminalSessions: some View {
    NavigationStack {
      List {
        ForEach(sessionState.ids, id: \.self) { id in
          Button {
            if id != sessionState.current { input.send("attach", id) }
            sessions = false
          } label: {
            HStack {
              OkouIcon("terminal", size: OkouIconSize.standard)
              Text(sessionState.title(id))
              Spacer()
              if id == sessionState.current { OkouIcon("check", size: OkouIconSize.standard) }
            }
          }
        }
        Section {
          Button(computerText("New terminal")) {
            input.send("create")
            sessions = false
          }
          if !sessionState.current.isEmpty {
            Button(computerText("End terminal"), role: .destructive) {
              sessions = false
              end = sessionState.current
            }
          }
        } footer: {
          Text(computerText("Closing the viewer keeps terminals running.")).okouSectionNote()
        }
      }
      .navigationTitle(computerText("Terminal sessions"))
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button(computerText("Close")) { sessions = false }
        }
      }
    }
    .presentationDetents([.medium, .large])
  }

  private func icon(_ symbol: String, _ title: String, action: @escaping () -> Void) -> some View {
    Button(action: action) {
      OkouIcon(symbol, size: OkouIconSize.standard)
        .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
    }
    .accessibilityLabel(title)
  }

  private func tool(_ symbol: String, _ title: String, action: @escaping () -> Void) -> some View {
    Button(action: action) {
      VStack(spacing: OkouSpace.xs) {
        OkouIcon(symbol, size: OkouIconSize.standard)
        Text(title).font(.okou(.caption))
      }
      .frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget)
      .contentShape(Rectangle())
    }
    .buttonStyle(.plain)
  }

  private func hideKeyboard() { keyboard = false }

  private func toggleControl() {
    input.send("control")
  }

  private func reconnect() {
    keyboard = false
    stream.close()
    stream = ComputerStream(
      resources: resources, selection: ComputerSelection(computer: computer, mode: mode),
      watching: true, resume: resume)
  }

  private func rotate(_ landscape: Bool) {
    keyboard = false
    input.rotate(landscape: landscape) { orientationFailed = true }
  }
}
