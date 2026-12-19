import ChatData
import SwiftUI
import UIKit

struct ComputerSessionView: View {
  let resources: RemoteDeviceResources
  let selection: ComputerSelection
  let inChat: Bool
  @Environment(\.dismiss) private var dismiss
  @Environment(\.scenePhase) private var scenePhase
  @State private var mode: ChatComputer.Mode
  @State private var frame = ComputerFrame()
  @State private var input = ComputerInput()
  @State private var attempt = 0
  @State private var keyboard = false
  @State private var zoom = false
  @State private var sessions = false
  @State private var resume = ""
  @State private var end: String?
  @State private var suspended = false
  @State private var orientationFailed = false

  init(resources: RemoteDeviceResources, selection: ComputerSelection, inChat: Bool = false) {
    self.resources = resources
    self.selection = selection
    self.inChat = inChat
    _mode = State(initialValue: selection.mode)
  }

  private var computer: ChatComputer { selection.computer }

  var body: some View {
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
        if frame.failure == nil {
          if mode == .desktop && !wide {
            desktopTools
            if !keyboard {
              ComputerTrackpad(input: input, controlling: frame.canType)
                .frame(height: max(100, min(232, proxy.size.height * 0.28)))
                .padding(.horizontal, OkouSpace.lg)
            }
          } else if mode == .terminal && frame.phase == "ready" {
            terminalTools
          }
          if keyboard, frame.canType {
            ComputerKeys(input: input, mode: mode) { keyboard = false }
          }
        }
      }
      .overlay(alignment: .topTrailing) {
        if wide {
          HStack {
            icon("maximize-2", computerText("Portrait")) { rotate(false) }
            icon("x", computerText("Close")) { dismiss() }
          }
          .background(.regularMaterial, in: Capsule())
        }
      }
    }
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
    .onChange(of: mode) { _, _ in reconnect() }
    .onChange(of: scenePhase) { _, phase in
      if phase == .background {
        keyboard = false
        suspended = true
        frame = ComputerFrame(phase: "disconnected")
      }
    }
    .privacySensitive()
  }

  private var header: some View {
    HStack(spacing: OkouSpace.sm) {
      Button {
        dismiss()
      } label: {
        HStack(spacing: OkouSpace.xs) {
          OkouIcon("chevron-left", size: OkouIconSize.standard)
          if inChat { Text(computerText("Chat")) }
        }
        .frame(minWidth: OkouControl.minimumTarget, minHeight: OkouControl.minimumTarget)
      }
      .accessibilityLabel(inChat ? computerText("Back to chat") : computerText("Close"))
      VStack(alignment: .leading, spacing: OkouSpace.two) {
        Text(verbatim: computer.device.displayName)
          .lineLimit(1).font(.okou(.headline))
        Text(status).okouSectionNote()
      }
      Spacer(minLength: 0)
      if mode == .terminal, frame.phase == "ready" {
        Button {
          sessions = true
        } label: {
          HStack(spacing: OkouSpace.xs) {
            Text(frame.title(frame.current)).lineLimit(1)
            OkouIcon("chevron-down", size: OkouIconSize.inline)
          }
          .font(.okou(.subheadline))
          .frame(minHeight: OkouControl.minimumTarget)
        }
      }
    }
    .padding(.horizontal, OkouSpace.md)
  }

  private var status: String {
    if frame.failure != nil { return computerText("Disconnected") }
    if frame.phase == "connecting" { return computerText("Connecting…") }
    return frame.canType ? computerText("In control") : computerText("View only")
  }

  private var screen: some View {
    ZStack {
      OkouMediaColor.scrim
      if let session = computer.session(mode), !suspended {
        ComputerSurface(
          resources: resources, session: session, input: input,
          watching: false, resume: resume
        ) { value in
          frame = value
          if !value.canType { keyboard = false }
          if !value.current.isEmpty { resume = value.current }
        }
        .id(attempt)
        .allowsHitTesting(mode == .desktop || frame.canType)
      }
      if let error = frame.failure {
        VStack(spacing: OkouSpace.md) {
          Text(error).multilineTextAlignment(.center)
          Button(computerText("Reconnect")) { reconnect() }
            .buttonStyle(OkouButtonStyle(isPrimary: true))
        }
        .padding(OkouSpace.xl)
      } else if frame.phase == "connecting" {
        ProgressView().tint(OkouMediaColor.foreground)
      } else if mode == .terminal && frame.current.isEmpty {
        Button(computerText("Terminal sessions")) { sessions = true }
      }
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity)
  }

  private var desktopTools: some View {
    HStack {
      tool(zoom ? "zoom-out" : "zoom-in", zoom ? computerText("Fit") : computerText("Zoom")) {
        input.send("zoom")
        zoom.toggle()
      }
      tool("terminal", computerText("Keyboard")) { keyboard.toggle() }.disabled(!frame.canType)
      tool("maximize-2", computerText("Landscape")) { rotate(true) }
      tool(
        frame.canType ? "lock" : "monitor",
        frame.canType ? computerText("View only") : computerText("Control")
      ) {
        input.send("control")
        zoom = false
      }
    }
    .disabled(frame.phase == "connecting")
    .padding(.horizontal, OkouSpace.md)
  }

  @ViewBuilder private var terminalBanner: some View {
    if frame.phase == "ready", !frame.control, !frame.current.isEmpty {
      HStack {
        Text(computerText("Viewing this terminal")).font(.okou(.subheadline))
        Spacer()
        Button(computerText("Take control")) { input.send("take", frame.current) }
          .buttonStyle(.bordered)
      }
      .padding(.horizontal, OkouSpace.lg)
    }
  }

  private var terminalTools: some View {
    HStack {
      Button(computerText("New terminal")) { input.send("create") }
      Spacer()
      if frame.canType {
        Button(computerText("Keyboard")) { keyboard.toggle() }
      }
    }
    .font(.okou(.subheadline).weight(.medium))
    .frame(minHeight: OkouControl.minimumTarget)
    .padding(.horizontal, OkouSpace.lg)
  }

  private var terminalSessions: some View {
    NavigationStack {
      List {
        ForEach(frame.ids, id: \.self) { id in
          Button {
            if id != frame.current { input.send("attach", id) }
            sessions = false
          } label: {
            HStack {
              OkouIcon("terminal", size: OkouIconSize.standard)
              Text(frame.title(id))
              Spacer()
              if id == frame.current { OkouIcon("check", size: OkouIconSize.standard) }
            }
          }
        }
        Section {
          Button(computerText("New terminal")) {
            input.send("create")
            sessions = false
          }
          if !frame.current.isEmpty {
            Button(computerText("End terminal"), role: .destructive) {
              sessions = false
              end = frame.current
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

  private func reconnect() {
    keyboard = false
    zoom = false
    suspended = false
    frame = ComputerFrame()
    attempt += 1
  }

  private func rotate(_ landscape: Bool) {
    keyboard = false
    input.rotate(landscape: landscape) { orientationFailed = true }
  }
}
