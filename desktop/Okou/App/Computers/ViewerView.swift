import AppKit
import OkouCore
import SwiftUI

struct ViewerView: View {
  @Bindable var session: ViewerSession
  @ObservedObject var directory: ComputersModel
  @State private var center = false
  @State private var pasteboard: ViewerPasteboard?
  @State private var clipboard = false
  @State private var explainChange = false
  @AppStorage("viewer.didExplainShortcutChange") private var explainedChange = false
  @AppStorage("viewer.shortcutTarget") private var target: ViewerShortcutTarget = .remote

  private var remoteShortcuts: Binding<Bool> {
    Binding(get: { target == .remote }, set: { target = $0 ? .remote : .local })
  }

  var body: some View {
    Group {
      if let error = session.error {
        ContentUnavailableView {
          Label("Disconnected", systemImage: "wifi.slash")
        } description: {
          Text(error)
        } actions: {
          Button("Reconnect") { session.start() }
          Button("Dashboard") { directory.disconnect() }
        }
      } else if session.mode == .desktop {
        VStack(spacing: 0) {
          toolbar
          Divider()
          desktop
        }
      } else if let terminal = session.terminal, let console = session.console {
        TerminalWorkspace(
          session: session, terminal: terminal, console: console, directory: directory
        )
        .id(ObjectIdentifier(terminal))
      } else {
        ProgressView("Connecting…")
      }
    }.frame(maxWidth: .infinity, maxHeight: .infinity)
  }

  private var toolbar: some View {
    let input = session.input
    let control = input?.controlling == true
    return HStack(spacing: 14) {
      if directory.fullScreen { Text(session.computer.name).lineLimit(1).fontWeight(.medium) }
      if input?.hasVideo != true {
        Text("Connecting…")
      } else if control {
        Menu {
          Button("Switch to view only") { input?.control(false) }
        } label: {
          HStack(spacing: 6) {
            Circle().fill(.green).frame(width: 7, height: 7)
            Text("In control")
          }
        }.menuStyle(.borderlessButton).fixedSize()
      } else {
        Text("View only").foregroundStyle(.secondary)
        Button("Take control") {
          input?.control(true)
          session.surface?.focus()
        }
      }
      Spacer()
      Toggle(isOn: remoteShortcuts) {
        Label("Remote shortcuts", systemImage: "keyboard")
      }
      .toggleStyle(.switch).controlSize(.small)
      .help("Send shortcuts to the remote computer while controlling the focused desktop.")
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
      FullScreenButton(directory: directory)
      Divider().frame(height: 18)
      Button("Disconnect", systemImage: "rectangle.portrait.and.arrow.right") {
        session.stop()
        session.error = "You’ve released control of \(session.computer.name)."
        if directory.fullScreen { directory.toggleFullScreen() }
      }
    }
    .buttonStyle(.borderless).padding(.horizontal, 18).frame(height: 46)
  }

  private var desktop: some View {
    let input = session.input
    let controlling = input?.controlling == true
    return VStack(spacing: 0) {
      ZStack {
        Color.black
        RemoteCanvas(session: session, controlling: controlling, target: target)
        if input?.displays?.active == 0, input?.selecting != true {
          Text("Display unavailable. Select another display.").foregroundStyle(.white)
        } else if input?.hasVideo != true {
          ProgressView(input == nil ? "Connecting…" : "Waiting for screen…").colorScheme(.dark)
        } else if let input {
          ViewportMap(session: session, format: input.format)
          if let interval = input.escapeProgress {
            VStack(spacing: 8) {
              Text("Keep holding Esc to stop control")
              ProgressView(timerInterval: interval, countsDown: false) {
                EmptyView()
              } currentValueLabel: {
                EmptyView()
              }
            }
            .padding().frame(width: 260).background(
              .regularMaterial, in: RoundedRectangle(cornerRadius: 12)
            )
            .allowsHitTesting(false)
          }
        }
      }.clipped()
      ViewerFooter(session: session)
    }
    .onChange(of: controlling, initial: true) {
      pasteboard = controlling && input?.clipboard != nil ? ViewerPasteboard() : nil
      if !controlling {
        session.hand = false
        clipboard = false
      }
    }
    .onChange(of: clipboard) { if clipboard { session.surface?.suspend() } }
    .onChange(of: center) { if center { session.surface?.suspend() } }
    .onAppear {
      let defaults = UserDefaults.standard
      if !explainedChange,
        defaults.object(forKey: "viewer.sendAppSwitch") as? Bool == false
          || defaults.object(forKey: "viewer.sendSpotlight") as? Bool == false
      {
        explainChange = true
      }
    }
    .alert("Remote shortcuts have changed", isPresented: $explainChange) {
      Button("Got it") { explainedChange = true }
    } message: {
      Text(
        "Remote shortcuts now include ⌘Tab, ⌘Space, ⌘W and ⌘Q. Turn the switch off to keep shortcuts on this Mac."
      )
    }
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
      Picker("Capture ceiling", selection: $session.quality) {
        ForEach(DesktopQuality.allCases, id: \.self) { quality in
          Text(String(quality.height) + "p").tag(quality)
        }
      }.pickerStyle(.segmented).labelsHidden()
      Text("Changing quality reconnects in view-only mode.").font(.caption).foregroundStyle(
        .secondary)
      Divider()
      if let input, input.hasVideo {
        Text("Zoom").fontWeight(.medium)
        ZoomControls(session: session, controlling: input.controlling)
        Divider()
      }
      Text(
        target == .remote
          ? "Click the desktop to send shortcuts. Press Esc to send it, or hold for 0.6 seconds to stop control."
          : "Shortcuts stay on this Mac."
      ).font(.caption).foregroundStyle(.secondary)
      Divider()
      ConnectionReadout(session: session)
    }.padding().frame(width: 328).toggleStyle(.switch)
  }
}

struct FullScreenButton: View {
  @ObservedObject var directory: ComputersModel

  var body: some View {
    let title = directory.fullScreen ? "Exit full screen" : "Full screen"
    Button(
      title,
      systemImage: directory.fullScreen
        ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right",
      action: directory.toggleFullScreen
    )
    .labelStyle(.iconOnly).help(title)
  }
}

struct ViewerFooter: View {
  let session: ViewerSession

  var body: some View {
    HStack(spacing: 10) {
      VStack(alignment: .leading, spacing: 4) {
        if session.mode == .desktop, session.input?.hasVideo == true {
          shortcutStatus
        }
        Label(
          session.mode == .terminal
            ? "Anyone with access to this computer can see this terminal."
            : "Anyone with access to this computer can see this desktop.", systemImage: "person.2"
        )
        .fixedSize(horizontal: false, vertical: true)
      }
      Spacer(minLength: 0)
      if let input = session.input, input.hasVideo {
        Text("\(input.format.width) × \(input.format.height)").fixedSize()
      }
      ConnectionReadout(session: session).fixedSize()
    }
    .font(.caption).foregroundStyle(.secondary).padding(.horizontal, 16)
    .padding(.vertical, 6).frame(minHeight: 36)
  }

  @ViewBuilder private var shortcutStatus: some View {
    switch session.shortcutStatus {
    case .local:
      Label("Shortcuts stay on this Mac", systemImage: "keyboard")
    case .remote:
      HStack {
        Label("Shortcuts to \(session.computer.name)", systemImage: "keyboard")
          .lineLimit(1).truncationMode(.middle)
        Text("Hold Esc to stop control").fixedSize()
      }
    case .partial:
      Label(
        "Some system shortcuts stay on this Mac. Hold Esc to stop control.",
        systemImage: "exclamationmark.triangle"
      )
      .foregroundStyle(.orange)
      .help("Check Accessibility permission for Okou on this Mac.")
    }
  }
}
