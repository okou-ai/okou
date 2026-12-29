import AVKit
import ChatData
import SwiftUI
import UIKit

struct ComputerSessionView: View {
  let resources: RemoteDeviceResources
  let selection: ComputerSelection
  @Environment(\.dismiss) private var dismiss
  @Environment(\.verticalSizeClass) private var verticalSizeClass
  @State private var mode: ChatComputer.Mode
  @State private var stream: ComputerStream
  private var input: ComputerInput { stream.input }
  private var sessionState: ComputerFrame { stream.frame }
  @SceneStorage("okou.computer.trackpad") private var trackpad = true
  @State private var keyboard = false
  private var showsKeyboard: Bool { mode == .desktop && keyboard && sessionState.canType }
  private var zoom: Bool { stream.zoomed }
  @State private var sessions = false
  @State private var controls = false
  @State private var folded = false
  @State private var shortcuts: ComputerKeyInput?
  @State private var end: String?
  @State private var orientationFailed = false
  @State private var hasDisplayFold = false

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
      _stream = State(
        initialValue: ComputerStream(
          resources: resources, selection: selection, watching: selection.watching))
    }
  }

  private var computer: ChatComputer { selection.computer }
  private var canRotate: Bool { !hasDisplayFold && !ComputerOrientation.followsSystemRotation }

  var body: some View {
    @Bindable var pip = stream.pip
    viewer
      // Each native surface follows its keyboard layout guide. Keep the outer stack still.
      .ignoresSafeArea(.keyboard, edges: .bottom)
      // The inner display can rotate independently of the app's requested orientation.
      .onGeometryChange(for: Bool.self) { proxy in
        guard #available(iOS 27.1, *) else { return false }
        return !proxy.reservedRegions(kind: .division, options: .includeInactive).isEmpty
      } action: {
        hasDisplayFold = $0
      }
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
          computerText("Running commands will stop. Closing the viewer keeps the terminal running.")
        )
      }
      .alert(
        computerText("Take over \(computer.device.displayName)?"),
        isPresented: Binding(get: { stream.handoff != nil }, set: { _ in }),
        presenting: stream.handoff
      ) { request in
        Button("Cancel", role: .cancel) {
          request.answer.yield(false)
          stream.close()
          dismiss()
        }
        Button(computerText("Take over")) { request.answer.yield(true) }
      } message: { request in
        Text(computerText("\(request.device) is connected. Taking over will disconnect it."))
      }
      .alert(computerText("Couldn’t rotate the display."), isPresented: $orientationFailed) {}
      .alert(computerText("Couldn’t start Picture in Picture."), isPresented: $pip.failed) {}
      .onAppear { stream.pip.appeared() }
      .task(id: stream.id) {
        if stream.mode == .desktop { await stream.performance.observe() }
      }
      .onDisappear {
        dismissTools()
        if sessionState.failure != nil, !stream.pip.retainsViewer { stream.close() }
      }
      .onChange(of: stream.pip.isFloating) { _, floating in
        if floating { dismiss() }
      }
      .onChange(of: sessionState) { _, value in
        if !value.canType { hideKeys() }
        if value.failure != nil { controls = false }
      }
      .onChange(of: stream.displays?.epoch) { _, _ in
        hideKeys()
      }
      .onChange(of: mode) { _, _ in reconnect() }
      // A restored UIHostingController does not inherit the SwiftUI scene's
      // environment. Both presentation paths use the same app lifecycle event.
      .onReceive(
        NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)
      ) { _ in
        dismissTools()
        stream.suspend()
      }
      .privacySensitive()
  }

  private var viewer: some View {
    GeometryReader { proxy in
      // Keep the connection picker available in regular-height tablet windows.
      let wide =
        mode == .desktop && proxy.size.width > proxy.size.height
        && (verticalSizeClass == .compact || hasDisplayFold)
      VStack(spacing: OkouSpace.sm) {
        if !wide {
          header
            .containerCornerOffset(.horizontal, sizeToFit: true)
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
          .overlay {
            if controls && !wide { dismissLayer }
          }
        if mode == .desktop, sessionState.failure == nil {
          if let shortcuts, sessionState.canType {
            ComputerKeys(
              keys: shortcuts, close: hideKeys, showPanel: { _ in }, openKeyboard: showKeyboard
            )
            .frame(maxWidth: OkouControl.readableWidth)
          }
          if !wide {
            if controls {
              // Reserve room for both lines of the privacy warning on a portrait phone.
              let height = min(proxy.size.height * 0.52, 378)
              let extra = stream.desktop?.privacy == nil ? 0 : OkouSpace.xxl
              panel.frame(height: height + extra)
                .padding(.horizontal, OkouSpace.sm)
            } else {
              desktopTools
            }
          }
        }
      }
      .overlay(alignment: .topTrailing) {
        if wide {
          if controls {
            ZStack(alignment: .trailing) {
              dismissLayer
              panel.frame(
                width: min(proxy.size.width * 0.6, 312), height: min(proxy.size.height, 372)
              )
              .padding(.trailing, OkouSpace.sm)
            }
          } else {
            floatingTools
          }
        }
      }
    }
  }

  private var dismissLayer: some View {
    Color.clear.contentShape(Rectangle()).onTapGesture { controls = false }
      .accessibilityHidden(true)
  }

  private var panel: some View {
    ComputerControlCenter(
      stream: stream, close: { controls = false }, shortcuts: showShortcuts,
      reconnect: { reconnect(quality: $0) })
  }

  private var floatingTools: some View {
    HStack(spacing: 0) {
      icon(
        folded ? "chevron-left" : "chevron-right",
        folded ? computerText("Show controls") : computerText("Hide controls")
      ) { folded.toggle() }
      if !folded {
        if stream.hasVideo && sessionState.failure == nil {
          pointerMode
          keyboardButton(wide: true)
          icon(controlSymbol, controlTitle, action: toggleControl)
        }
        centerButton
        pictureButton
        if canRotate {
          icon("maximize-2", computerText("Portrait")) { rotate(false) }
        }
        icon("x", computerText("Close")) { dismiss() }
      }
    }
    .background(.regularMaterial, in: Capsule())
  }

  private var header: some View {
    HStack(spacing: OkouSpace.sm) {
      Button {
        dismiss()
      } label: {
        OkouIcon("chevron-left", size: OkouIconSize.standard)
          .frame(minWidth: OkouControl.minimumTarget, minHeight: OkouControl.minimumTarget)
      }
      .okouHoverEffect(.circle)
      .accessibilityLabel(computerText("Close"))
      VStack(alignment: .leading, spacing: OkouSpace.two) {
        Text(verbatim: computer.device.displayName)
          .lineLimit(1).font(.okou(.headline))
        Text(status).okouSectionNote()
      }
      Spacer(minLength: 0)
      if mode == .desktop, stream.hasVideo, sessionState.failure == nil { pointerMode }
      pictureButton
      centerButton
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
        .okouHoverEffect(.capsule)
      }
    }
    .padding(.horizontal, OkouSpace.md)
  }

  @ViewBuilder private var centerButton: some View {
    if mode == .desktop, sessionState.failure == nil, stream.hasVideo || stream.displays != nil {
      let covered = stream.desktop?.privacy.map { $0.current != .off } ?? false
      icon(
        covered ? "shield-check" : "sliders-horizontal", computerText("Control Center"),
        action: toggleControls
      )
      .accessibilityValue(covered ? computerText("Privacy screen on") : "")
      .accessibilityIdentifier("computer-controls")
    }
  }

  private var pointerMode: some View {
    Button {
      if stream.panning { stream.panning = false } else { trackpad.toggle() }
    } label: {
      Image(systemName: stream.panning ? "hand.raised.fill" : trackpad ? "cursorarrow" : "hand.tap")
        .font(.system(size: OkouIconSize.toolbar))
        .foregroundStyle(trackpad && !stream.panning ? OkouColor.foreground : OkouColor.primary)
        .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
        .contentShape(Rectangle())
    }
    .okouPlainButtonStyle(.circle)
    .accessibilityLabel(
      stream.panning
        ? computerText("Stop panning")
        : trackpad ? computerText("Trackpad") : computerText("Direct touch")
    )
    .accessibilityHint(
      stream.panning
        ? ""
        : trackpad ? computerText("Switch to direct touch") : computerText("Switch to trackpad")
    )
    .accessibilityIdentifier("computer-pointer-mode")
    .disabled(!sessionState.canType)
  }

  @ViewBuilder private var pictureButton: some View {
    if mode == .desktop, stream.hasVideo, sessionState.failure == nil, stream.pip.available {
      Button {
        dismissTools()
        stream.pip.start(stream)
      } label: {
        Image(uiImage: AVPictureInPictureController.pictureInPictureButtonStartImage)
          .renderingMode(.template)
          .foregroundStyle(OkouColor.foreground)
          .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
      }
      .okouHoverEffect(.circle)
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
          .okouHoverEffect()
      }
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity)
    .overlay(alignment: .topLeading) {
      if mode == .desktop, sessionState.canType, stream.hasVideo, let desktop = stream.desktop {
        ComputerInputFeedback(desktop: desktop)
          .allowsHitTesting(false)
          .sensoryFeedback(.impact(weight: .light), trigger: desktop.dragging) { _, dragging in
            trackpad && dragging
          }
      }
    }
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
      keyboardButton(wide: false)
      if canRotate {
        tool("maximize-2", computerText("Landscape")) { rotate(true) }
      }
      tool(controlSymbol, controlTitle, action: toggleControl)
    }
    .disabled(sessionState.phase == "connecting" || !stream.hasVideo)
    .padding(.horizontal, OkouSpace.md)
  }

  private func keyboardButton(wide: Bool) -> some View {
    VStack(spacing: OkouSpace.xs) {
      OkouIcon("keyboard", size: OkouIconSize.standard)
      if !wide { Text(computerText("Keyboard")).font(.okou(.caption)) }
    }
    .frame(
      maxWidth: wide ? OkouControl.minimumTarget : .infinity, minHeight: OkouControl.minimumTarget
    )
    .contentShape(Rectangle())
    .gesture(
      LongPressGesture().exclusively(before: TapGesture()).onEnded { result in
        switch result {
        case .first: showShortcuts()
        case .second: showKeyboard()
        }
      }
    )
    .accessibilityElement(children: .ignore)
    .okouHoverEffect(
      wide ? AnyShape(Circle()) : AnyShape(RoundedRectangle(cornerRadius: OkouRadius.control))
    )
    .accessibilityAddTraits(.isButton)
    .accessibilityLabel(computerText("Keyboard"))
    .accessibilityHint(computerText("Touch and hold for shortcuts"))
    .accessibilityAction { showKeyboard() }
    .accessibilityAction(named: Text(computerText("Shortcuts"))) { showShortcuts() }
    .disabled(!sessionState.canType)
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
    .okouHoverEffect(.circle)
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
    .okouPlainButtonStyle()
  }

  private func hideKeyboard() { keyboard = false }

  private func hideKeys() {
    shortcuts?.close()
    shortcuts = nil
    keyboard = false
  }

  private func dismissTools() {
    controls = false
    stream.panning = false
    hideKeys()
  }

  private func showShortcuts() {
    guard let desktop = stream.desktop, desktop.controlling, stream.hasVideo else { return }
    let showing = shortcuts != nil
    dismissTools()
    if !showing { shortcuts = ComputerKeyInput(stream: stream, desktop: desktop) }
  }

  private func showKeyboard() {
    guard sessionState.canType else { return }
    let showing = keyboard
    dismissTools()
    keyboard = !showing
  }

  private func toggleControls() {
    hideKeys()
    stream.panning = false
    stream.viewport?.cancelGestures()
    controls.toggle()
  }

  private func toggleControl() {
    dismissTools()
    input.send("control")
  }

  private func reconnect(quality: DesktopQuality? = nil) {
    dismissTools()
    stream.close()
    stream = ComputerStream(
      resources: resources, selection: ComputerSelection(computer: computer, mode: mode),
      watching: true, quality: quality ?? stream.quality)
  }

  private func rotate(_ landscape: Bool) {
    dismissTools()
    input.rotate(landscape: landscape) { orientationFailed = true }
  }
}
