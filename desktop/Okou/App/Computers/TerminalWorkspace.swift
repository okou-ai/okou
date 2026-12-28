import OkouCore
import SwiftUI

struct TerminalWorkspace: View {
  let session: ViewerSession
  let terminal: RemoteTerminal
  let console: TerminalConsole
  @ObservedObject var directory: ComputersModel
  @State private var ending: String?

  var body: some View {
    VStack(spacing: 0) {
      HStack(spacing: 12) {
        if directory.fullScreen { Text(session.computer.name).lineLimit(1).fontWeight(.medium) }
        if let name = terminal.agentName {
          Label(name, systemImage: "terminal").lineLimit(1)
          Spacer()
        } else {
          tabs
        }
        FullScreenButton(directory: directory).labelStyle(.iconOnly)
      }
      .buttonStyle(.borderless).padding(.horizontal, 18).frame(height: 46)
      Divider()
      ZStack {
        TerminalCanvas(console: console)
          .frame(maxWidth: .infinity, maxHeight: .infinity)
        if !terminal.ready || terminal.busy {
          ProgressView().controlSize(.small).padding().background(.regularMaterial, in: Capsule())
        } else if terminal.unavailable {
          ContentUnavailableView(
            "Session unavailable", systemImage: "terminal",
            description: Text("Select another session or start a new one.")
          ).background(.background)
        } else if !terminal.controlling {
          Text("Select this tab to resume typing.")
            .padding(10).background(.regularMaterial, in: Capsule())
        }
      }
      Divider()
      HStack(spacing: 10) {
        Label("Anyone with access to this computer can see this terminal.", systemImage: "person.2")
          .fixedSize(horizontal: false, vertical: true)
        Spacer(minLength: 0)
        ConnectionReadout(session: session).fixedSize()
      }
      .font(.caption).foregroundStyle(.secondary).padding(.horizontal, 16)
      .padding(.vertical, 6).frame(minHeight: 36)
    }
    .onChange(of: terminal.finished, initial: true) {
      if terminal.finished && directory.viewer === session { directory.disconnect() }
    }
    .alert(
      "End this session?",
      isPresented: Binding(get: { ending != nil }, set: { if !$0 { ending = nil } }),
      presenting: ending
    ) { id in
      Button("End session", role: .destructive) { terminal.end(id) }
      Button("Cancel", role: .cancel) {}
    } message: { id in
      Text("This stops \(title(id)) and its tasks for everyone. Switch tabs to leave it running.")
    }
  }

  private var tabs: some View {
    ScrollViewReader { reader in
      ScrollView(.horizontal) {
        HStack(spacing: 6) {
          ForEach(terminal.ids, id: \.self) { id in
            let active = id == terminal.current
            HStack(spacing: 8) {
              Button {
                if active {
                  if terminal.controlling { console.focus() } else { terminal.takeControl() }
                } else {
                  terminal.attach(id)
                }
              } label: {
                Label(title(id), systemImage: "terminal").lineLimit(1).frame(maxWidth: 190)
                  .padding(.vertical, 7).contentShape(Rectangle())
              }.buttonStyle(.plain).accessibilityAddTraits(active ? .isSelected : [])
              if active {
                Button("End session", systemImage: "xmark") { ending = id }
                  .labelStyle(.iconOnly).font(.caption).help("End session (⌘D)")
                  .disabled(!terminal.controlling)
              }
            }
            .padding(.horizontal, 10)
            .background(.primary.opacity(active ? 0.08 : 0), in: RoundedRectangle(cornerRadius: 7))
            .id(id)
          }
          Button("New session", systemImage: "plus") { terminal.create() }
            .labelStyle(.iconOnly).padding(.horizontal, 6)
            .help(terminal.ids.count >= 16 ? "All 16 sessions are in use" : "New session")
            .disabled(terminal.ids.count >= 16)
        }
      }
      .scrollIndicators(.hidden)
      .onChange(of: terminal.current, initial: true) {
        if let id = terminal.current { reader.scrollTo(id) }
      }
    }.disabled(!terminal.ready || terminal.busy)
  }

  private func title(_ id: String) -> String {
    let index = (terminal.ids.firstIndex(of: id) ?? terminal.ids.count) + 1
    let title = terminal.titles[id]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    return title.isEmpty ? "Shell \(index)" : "\(index) · \(title.prefix(80))"
  }
}
