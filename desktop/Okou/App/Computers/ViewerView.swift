import AppKit
import OkouCore
import SwiftUI

struct ViewerView: View {
  @Bindable var session: ViewerSession
  @ObservedObject var directory: ComputersModel
  @State private var center = false
  @State private var pasteboard: ViewerPasteboard?
  @State private var clipboard = false
  @State private var showingShortcuts = false
  @AppStorage("viewer.shortcutTarget") private var target: ViewerShortcutRouting.Target = .remote
  @AppStorage("viewer.sendAppSwitch") private var sendTab = true
  @AppStorage("viewer.sendSpotlight") private var sendSpace = true

  private var shortcuts: ViewerShortcutRouting {
    ViewerShortcutRouting(target: target, sendTab: sendTab, sendSpace: sendSpace)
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
      Menu {
        Button(control ? "Switch to view only" : "Take control") {
          session.hand = false
          input?.control(!control)
          session.surface?.focus()
        }
      } label: {
        HStack(spacing: 6) {
          Circle().fill(control ? Color.green : .secondary).frame(width: 7, height: 7)
          Text(input?.hasVideo == true ? (control ? "In control" : "View only") : "Connecting…")
        }
      }.menuStyle(.borderlessButton).fixedSize().disabled(input?.hasVideo != true)
      Spacer()
      Button("Shortcut exceptions", systemImage: "keyboard") { showingShortcuts.toggle() }
        .popover(isPresented: $showingShortcuts) { ShortcutExceptions() }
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
        RemoteCanvas(session: session, controlling: controlling, shortcuts: shortcuts)
        if input?.displays?.active == 0, input?.selecting != true {
          Text("Display unavailable. Select another display.").foregroundStyle(.white)
        } else if input?.hasVideo != true {
          ProgressView(input == nil ? "Connecting…" : "Waiting for screen…").colorScheme(.dark)
        } else if let input {
          ViewportMap(session: session, format: input.format)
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
    .onChange(of: clipboard) { if !clipboard { session.surface?.focus() } }
    .onChange(of: showingShortcuts) { if !showingShortcuts { session.surface?.focus() } }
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
      Text("Keyboard shortcuts").fontWeight(.medium)
      Picker("Shortcut target", selection: $target) {
        Text("This Mac").tag(ViewerShortcutRouting.Target.local)
        Text("Remote computer").tag(ViewerShortcutRouting.Target.remote)
      }.pickerStyle(.segmented).labelsHidden()
      if session.captureUnavailable && shortcuts.requiresCapture && input?.controlling == true {
        Text("Shortcut forwarding needs Accessibility permission.").foregroundStyle(.orange)
      }
      Text(directory.fullScreen ? "Press Esc to exit full screen." : "Press Esc to stop control.")
        .font(.caption).foregroundStyle(.secondary)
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
      Label(
        session.mode == .terminal
          ? "Anyone with access to this computer can see this terminal."
          : "Anyone with access to this computer can see this desktop.", systemImage: "person.2"
      )
      .fixedSize(horizontal: false, vertical: true)
      Spacer(minLength: 0)
      if let input = session.input, input.hasVideo {
        if input.controlling && session.captureUnavailable {
          Image(systemName: "exclamationmark.triangle").foregroundStyle(.orange)
            .help("System shortcuts stay on this Mac. Check Accessibility permission for Okou.")
        }
        Text("\(input.format.width) × \(input.format.height)").fixedSize()
      }
      ConnectionReadout(session: session).fixedSize()
    }
    .font(.caption).foregroundStyle(.secondary).padding(.horizontal, 16)
    .padding(.vertical, 6).frame(minHeight: 36)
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
