import AppKit
import OkouCore
import SwiftUI

struct ViewerView<Navigation: View>: View {
  @Bindable var session: ViewerSession
  @ObservedObject var directory: ComputersModel
  @ViewBuilder let navigation: () -> Navigation
  @State private var pasteboard: ViewerPasteboard?
  @State private var showShortcuts = false
  @State private var explainChange = false
  @AppStorage("viewer.didExplainShortcutChange") private var explainedChange = false
  @AppStorage("viewer.shortcutTarget") private var target: ViewerShortcutTarget = .remote

  var body: some View {
    Group {
      if let error = session.error {
        VStack(spacing: 0) {
          if session.mode == .desktop {
            HStack {
              navigation()
              Spacer()
              if directory.fullScreen { FullScreenButton(directory: directory) }
            }
            .buttonStyle(.plain).padding(.horizontal, 14).frame(height: 56)
            Divider()
          }
          ContentUnavailableView {
            Label("Disconnected from \(session.computer.name)", systemImage: "wifi.slash")
          } description: {
            Text(error)
          } actions: {
            Button("Dashboard") { directory.disconnect() }
            Button("Reconnect") { session.start() }.buttonStyle(.borderedProminent)
          }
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
      .alert(
        "Take over \(session.computer.name)?",
        isPresented: Binding(get: { session.handoff != nil }, set: { _ in }),
        presenting: session.handoff
      ) { request in
        Button("Cancel", role: .cancel) {
          request.answer.yield(false)
          directory.disconnect()
        }
        Button("Take over") { request.answer.yield(true) }
      } message: { request in
        Text("\(request.device) is connected. Taking over will disconnect it.")
      }
  }

  private var toolbar: some View {
    ViewerToolbar(
      input: session.input, paused: session.shortcutStatus == .paused,
      fullScreen: directory.fullScreen, canPan: session.canPan, hand: $session.hand,
      focus: { session.surface?.focus() }, toggleFullScreen: directory.toggleFullScreen,
      disconnect: directory.disconnect, navigation: navigation, panel: panel)
  }

  private func panel(_ item: ViewerPanel) -> some View {
    Group {
      switch item {
      case .shortcuts:
        shortcuts
      case .clipboard:
        if let input = session.input {
          ClipboardPanel(input: input, name: session.computer.name, board: pasteboard)
            .onAppear { session.surface?.suspend() }
        }
      case .display:
        DisplayPanel(session: session)
      }
    }
    .buttonStyle(.automatic)
  }

  private var shortcuts: some View {
    ShortcutPanel(session: session, target: $target, fullScreen: directory.fullScreen)
      .font(.body).lineLimit(nil).foregroundStyle(.primary)
  }

  private var desktop: some View {
    let input = session.input
    let controlling = input?.controlling == true
    return VStack(spacing: 0) {
      ZStack {
        Color.black
        RemoteCanvas(session: session, controlling: controlling, target: target)
        if input?.displays?.active == 0, input?.selecting != true {
          ContentUnavailableView(
            "Display unavailable", systemImage: "display",
            description: Text("Open Display and select another screen.")
          ).colorScheme(.dark)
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
          } else if controlling && session.shortcutStatus == .paused {
            Text(
              session.hand
                ? "Drag to pan. Choose Resume to control." : "Click the desktop to resume input."
            )
            .font(.callout).padding(.horizontal, 12).padding(.vertical, 7)
            .background(.regularMaterial, in: Capsule())
            .padding(.bottom, 16).frame(maxHeight: .infinity, alignment: .bottom)
            .allowsHitTesting(false)
          }
        }
      }.clipped()
      HStack(spacing: 16) {
        if let notice = input?.privacyNotice {
          Label(notice, systemImage: "shield").help(notice)
        } else {
          ViewThatFits(in: .horizontal) {
            Label("Others with access can see this desktop", systemImage: "person.2")
            Label("Shared desktop", systemImage: "person.2")
            Image(systemName: "person.2")
          }
          .help("Anyone with access to this computer can see this desktop.")
          .accessibilityLabel("Anyone with access to this computer can see this desktop.")
        }
        Spacer(minLength: 0)
        if input?.hasVideo == true { shortcutStatus.layoutPriority(1) }
        ConnectionReadout(session: session).fixedSize()
      }
      .font(.caption).foregroundStyle(.secondary).padding(.horizontal, 16)
      .frame(minHeight: 34).lineLimit(1)
    }
    .onChange(of: controlling, initial: true) {
      pasteboard = controlling && input?.clipboard != nil ? ViewerPasteboard() : nil
      if !controlling { session.hand = false }
    }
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
        "Remote shortcuts now include ⌘Tab, ⌘Space, ⌘W and ⌘Q. Choose This Mac in Shortcuts to keep them here."
      )
    }
  }

  private var shortcutStatus: some View {
    let remote = session.shortcutStatus == .remote || session.shortcutStatus == .partial
    return Button {
      showShortcuts.toggle()
    } label: {
      HStack(spacing: 6) {
        Label("Shortcuts", systemImage: "keyboard")
        Image(systemName: "arrow.right")
        Text(remote ? session.computer.name : "This Mac")
          .fontWeight(.semibold).foregroundStyle(.primary).truncationMode(.middle)
          .frame(maxWidth: 146, alignment: .leading).fixedSize()
        Image(systemName: "chevron.up").font(.caption2)
        if session.shortcutStatus == .partial {
          ViewThatFits(in: .horizontal) {
            Label("Some shortcuts stay local", systemImage: "exclamationmark.triangle")
            Image(systemName: "exclamationmark.triangle")
              .accessibilityLabel("Some shortcuts stay local")
          }.foregroundStyle(.orange).padding(.leading, 6)
        } else if remote {
          ViewThatFits(in: .horizontal) {
            Text("Hold Esc to stop control")
            Text("Hold Esc")
          }.padding(.leading, 6)
        }
      }
    }
    .buttonStyle(.plain).popover(isPresented: $showShortcuts) { shortcuts }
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
    .help(title)
  }
}
