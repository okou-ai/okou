import OkouCore
import SwiftUI

struct TerminalWorkspace: View {
  let session: ViewerSession
  let terminal: RemoteTerminal
  let console: TerminalConsole
  @State private var ending: String?

  var body: some View {
    VStack(spacing: 0) {
      if let current = terminal.current {
        HStack {
          ScrollViewReader { reader in
            ScrollView(.horizontal) {
              HStack {
                ForEach(terminal.ids, id: \.self) { id in
                  Button {
                    if id == current { console.focus() } else { terminal.attach(id) }
                  } label: {
                    Label(title(id), systemImage: "terminal")
                      .lineLimit(1).frame(maxWidth: 190).padding(.horizontal, 10).padding(
                        .vertical, 5
                      )
                      .background(
                        current == id ? Color.accentColor.opacity(0.16) : Color.clear,
                        in: RoundedRectangle(cornerRadius: 6))
                  }.buttonStyle(.plain).id(id)
                }
              }
            }.scrollIndicators(.hidden)
              .onChange(of: current, initial: true) { reader.scrollTo(current) }
          }
          Button("New session", systemImage: "plus") { terminal.create() }
            .labelStyle(.iconOnly).help("New session").disabled(terminal.ids.count >= 16)
          Divider().frame(height: 16)
          if !terminal.controlling {
            Button("Take control") { terminal.takeControl() }
          }
          Button("End session…", role: .destructive) { ending = current }
        }
        .buttonStyle(.borderless).disabled(terminal.busy)
        .padding(.horizontal, 12).frame(height: 39)
        Divider()
      }
      ZStack {
        TerminalCanvas(console: console)
          .frame(maxWidth: .infinity, maxHeight: .infinity)
        if !terminal.ready || terminal.busy {
          ProgressView().controlSize(.small).padding().background(.regularMaterial, in: Capsule())
        } else if terminal.current == nil {
          list
        }
      }
      Divider()
      HStack {
        Label(
          terminal.current == nil ? "Sessions" : terminal.controlling ? "Controlling" : "View only",
          systemImage: "terminal")
        if let id = terminal.current { Text(title(id)).lineLimit(1) }
        Spacer()
        ConnectionReadout(session: session)
      }.font(.caption).foregroundStyle(.secondary).padding(.horizontal, 14).frame(height: 36)
    }
    .alert(
      "End this session?",
      isPresented: Binding(get: { ending != nil }, set: { if !$0 { ending = nil } }),
      presenting: ending
    ) { id in
      Button("End session", role: .destructive) { terminal.end(id) }
      Button("Cancel", role: .cancel) {}
    } message: { id in
      Text("This stops the shell and its tasks in \(title(id)). Use Detach to keep them running.")
    }
  }

  private var list: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: 14) {
        Text("Terminal sessions").font(.title2.bold())
        Text("Detached sessions keep running on \(session.computer.name).")
          .foregroundStyle(.secondary)
        if terminal.unavailable {
          Text("Session unavailable. Choose another session.").foregroundStyle(.orange)
        }
        if terminal.ids.isEmpty {
          Button("New session", systemImage: "plus") { terminal.create() }.buttonStyle(
            .borderedProminent)
        }
        ForEach(terminal.ids, id: \.self) { id in
          Divider()
          HStack {
            Label(title(id), systemImage: "terminal").lineLimit(1)
            Spacer()
            Button("Resume") { terminal.attach(id) }.accessibilityHint(title(id))
          }
        }
        if terminal.ids.count >= 16 {
          Text("All 16 sessions are in use. End a session to start another.").font(.caption)
        }
      }.padding(24).frame(maxWidth: 460, alignment: .leading)
    }.frame(maxWidth: .infinity, maxHeight: .infinity).background(.background)
  }

  private func title(_ id: String) -> String {
    let index = (terminal.ids.firstIndex(of: id) ?? terminal.ids.count) + 1
    let title = terminal.titles[id]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    return title.isEmpty ? "Shell \(index)" : "\(index) · \(title.prefix(80))"
  }
}
