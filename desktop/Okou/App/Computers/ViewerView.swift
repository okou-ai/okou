import AppKit
import OkouCore
import SwiftUI

struct ViewerView: View {
  let session: ViewerSession
  let fullScreen: () -> Void
  @State private var center = false
  @State private var pasteboard: ViewerPasteboard?
  @State private var clipboard = false
  @State private var confirmDisconnect = false
  @AppStorage("viewer.shortcutTarget") private var target: ViewerShortcutRouting.Target = .remote
  @AppStorage("viewer.sendAppSwitch") private var sendTab = true
  @AppStorage("viewer.sendSpotlight") private var sendSpace = true

  private var shortcuts: ViewerShortcutRouting {
    ViewerShortcutRouting(target: target, sendTab: sendTab, sendSpace: sendSpace)
  }

  var body: some View {
    VStack(spacing: 0) {
      toolbar
      Divider()
      if let error = session.error {
        ContentUnavailableView {
          Label("Disconnected", systemImage: "wifi.slash")
        } description: {
          Text(error)
        } actions: {
          Button(session.mode == .desktop ? "Reconnect in view-only mode" : "Reconnect") {
            session.start(session.mode)
          }
        }
      } else if session.mode == .desktop {
        desktop
      } else if let terminal = session.terminal, let console = session.console {
        TerminalWorkspace(session: session, terminal: terminal, console: console)
          .id(ObjectIdentifier(terminal))
      } else {
        ProgressView("Connecting…").frame(maxWidth: .infinity, maxHeight: .infinity)
      }
    }
    .alert("Disconnect from \(session.computer.name)?", isPresented: $confirmDisconnect) {
      Button("Disconnect", role: .destructive) {
        session.stop()
        session.error = "Terminal sessions keep running on the remote computer."
      }
      Button("Cancel", role: .cancel) {}
    } message: {
      Text("This releases control. Terminal sessions will keep running.")
    }
  }

  private var toolbar: some View {
    HStack(spacing: 14) {
      Picker(
        "Mode",
        selection: Binding(
          get: { session.mode },
          set: { if $0 != session.mode { session.start($0) } }
        )
      ) {
        if session.computer.supportsDesktop {
          Label("Desktop", systemImage: "display").tag(ViewerSession.Mode.desktop)
        }
        if session.computer.supportsTerminal {
          Label("Terminal", systemImage: "terminal").tag(ViewerSession.Mode.terminal)
        }
      }.pickerStyle(.segmented).labelsHidden().fixedSize()
      Spacer()
      if session.mode == .desktop {
        let input = session.input
        let control = input?.controlling == true
        Button(
          control ? "Stop control" : "Take control", systemImage: control ? "stop" : "cursorarrow"
        ) {
          session.hand = false
          input?.control(!control)
          session.surface?.focus()
        }
        .buttonStyle(.borderedProminent)
        .disabled(input?.hasVideo != true)
        Button("Clipboard", systemImage: "clipboard") { clipboard.toggle() }
          .labelStyle(.iconOnly).help("Clipboard").disabled(input?.hasVideo != true)
          .popover(isPresented: $clipboard) {
            if let input {
              ClipboardPanel(input: input, name: session.computer.name, board: pasteboard)
            }
          }
        Button("Control Center", systemImage: "slider.horizontal.3") { center.toggle() }
          .labelStyle(.iconOnly).help("Control Center")
          .popover(isPresented: $center) { controlCenter }
      } else if let terminal = session.terminal, terminal.ready {
        if terminal.current == nil {
          Button("New session", systemImage: "plus") { terminal.create() }
            .buttonStyle(.borderedProminent).disabled(terminal.busy || terminal.ids.count >= 16)
        } else {
          Button("Detach", systemImage: "rectangle.portrait.and.arrow.right") {
            session.start(.terminal)
          }.help("Leave this session running and return to the list")
        }
      }
      Button("Full screen", systemImage: "arrow.up.left.and.arrow.down.right", action: fullScreen)
        .labelStyle(.iconOnly).help("Full screen")
      Divider().frame(height: 18)
      Button("Disconnect", systemImage: "power", role: .destructive) { confirmDisconnect = true }
        .disabled(session.error != nil).labelStyle(.iconOnly).help("Disconnect")
    }
    .buttonStyle(.borderless).padding(.horizontal, 16).frame(height: 50)
  }

  private var desktop: some View {
    let input = session.input
    let controlling = input?.controlling == true
    return VStack(spacing: 0) {
      ZStack {
        Color.black
        RemoteCanvas(session: session, controlling: controlling, shortcuts: shortcuts)
        if input?.displays?.active == 0, input?.selecting != true {
          Text("Display unavailable. Select another display.").foregroundStyle(.white)
        } else if input?.hasVideo != true {
          ProgressView(input == nil ? "Connecting…" : "Waiting for screen…").colorScheme(.dark)
        } else if let input {
          ViewportMap(session: session, format: input.format)
        }
      }.clipped()
      HStack(spacing: 10) {
        if let input, input.hasVideo {
          Label(
            controlling ? (session.hand ? "Panning" : "Controlling") : "View only",
            systemImage: controlling ? "cursorarrow" : "eye")
          Button("\(input.format.width) × \(input.format.height)") { center = true }
            .buttonStyle(.plain).help("Change display or quality")
          if controlling && shortcuts.requiresCapture && session.captureUnavailable {
            Image(systemName: "exclamationmark.triangle").foregroundStyle(.orange)
              .help("System shortcuts stay on this Mac. Check Accessibility permission for Okou.")
          }
          Spacer()
          ZoomControls(session: session, controlling: controlling)
        }
        Spacer()
        ConnectionReadout(session: session)
      }
      .font(.caption).foregroundStyle(.secondary).padding(.horizontal, 14).frame(height: 36)
    }
    .onChange(of: controlling) {
      pasteboard = controlling && input?.clipboard != nil ? ViewerPasteboard() : nil
      if !controlling {
        session.hand = false
        clipboard = false
      }
    }
    .onChange(of: clipboard) { if !clipboard { session.surface?.focus() } }
    .onChange(of: center) { if !center { session.surface?.focus() } }
  }

  private var controlCenter: some View {
    let input = session.input
    return VStack(alignment: .leading, spacing: 12) {
      Text("Control Center").font(.headline)
      if let catalog = input?.displays, !catalog.displays.isEmpty {
        Divider()
        Text("Displays").fontWeight(.medium)
        ScrollView(.horizontal) {
          HStack {
            ForEach(Array(catalog.displays.enumerated()), id: \.element.id) { index, display in
              Button {
                input?.select(display.id)
              } label: {
                VStack {
                  Image(
                    systemName: display.id == catalog.active ? "display.and.arrow.down" : "display")
                  Text("Display \(index + 1)")
                  Text("\(display.width) × \(display.height)").font(.caption)
                }.frame(width: 118).padding(.vertical, 4)
              }
              .buttonStyle(.bordered)
              .tint(display.id == catalog.active ? Color.accentColor : nil)
              .disabled(input?.selecting == true)
            }
          }
        }.fixedSize(horizontal: false, vertical: true)
      }
      Divider()
      Text("Video quality").fontWeight(.medium)
      Picker(
        "Capture ceiling", selection: Binding(get: { session.quality }, set: session.chooseQuality)
      ) {
        ForEach(DesktopQuality.allCases, id: \.self) { quality in
          Text(String(quality.height) + "p").tag(quality)
        }
      }.pickerStyle(.segmented).labelsHidden()
      Text("Changing quality reconnects in view-only mode.").font(.caption).foregroundStyle(
        .secondary)
      Divider()
      Text("Keyboard shortcuts").fontWeight(.medium)
      Picker("Shortcut target", selection: $target) {
        Text("This Mac").tag(ViewerShortcutRouting.Target.local)
        Text("Remote computer").tag(ViewerShortcutRouting.Target.remote)
      }.pickerStyle(.segmented).labelsHidden()
      if target == .remote {
        Toggle("Send ⌘ Tab", isOn: $sendTab)
        Toggle("Send ⌘ Space", isOn: $sendSpace)
      }
      if session.captureUnavailable && shortcuts.requiresCapture && input?.controlling == true {
        Text("Shortcut forwarding needs Accessibility permission.").foregroundStyle(.orange)
      }
      Text("Press Esc to stop control.").font(.caption).foregroundStyle(.secondary)
      Divider()
      ConnectionReadout(session: session)
    }.padding().frame(width: 328).toggleStyle(.switch)
  }
}
