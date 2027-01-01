import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

extension View {
  func chatProjectMembershipPicker(workspace: WorkspaceStore, thread: Binding<ChatThread?>)
    -> some View
  {
    sheet(item: thread) { source in
      ChatProjectSheet(workspace: workspace, thread: source)
        .id(ObjectIdentifier(workspace))
    }
  }
}

/// Membership uses the same native searchable list and dismissal controls as other pickers.
struct ChatProjectPicker: View {
  let workspace: WorkspaceStore
  let thread: ChatThread
  let create: () -> Void
  @LoadableValue private var projectRead: Loadable<[ChatProject]>
  /// Confirmed Projects and the last action error, kept in the workspace session's Store.
  @ResolvedValue private var resolvedProjects: ChatProjectStore.Presentation?
  /// The workspace's status, for an update requirement, kept in the same Store.
  @ResolvedValue private var actionStatus: WorkspaceStore.ActionStatus?

  init(workspace: WorkspaceStore, thread: ChatThread, create: @escaping () -> Void) {
    self.workspace = workspace
    self.thread = thread
    self.create = create
    _projectRead = LoadableValue(task: workspace.projects.listValue, keepLast: true)
    _resolvedProjects = ResolvedValue(workspace.projects.presentation)
    _actionStatus = ResolvedValue(workspace.actionStatusValue)
  }

  private var needsUpgrade: Bool { (actionStatus ?? workspace.actionStatus).needsUpgrade }

  private var projectState: ChatProjectStore.Presentation {
    resolvedProjects ?? workspace.projects.currentPresentation
  }
  @Environment(\.dismiss) private var dismiss
  @State private var query = ""
  @State private var moving = false
  @State private var moveTask: Task<Void, Never>?

  var body: some View {
    List {
      if projectState.needsRetry(afterFailure: projectRead.error != nil) {
        OkouBanner(Text("Couldn’t load projects"), icon: "folder", tone: .problem) {
          Button("Retry") { Task { await workspace.projects.refresh() } }
        }
      }
      ForEach(
        projectState.projects.filter {
          query.isEmpty || $0.name.localizedCaseInsensitiveContains(query)
        }
      ) { project in
        Button {
          move(to: project.id)
        } label: {
          HStack {
            OkouRowLabel(Text(verbatim: project.name)) {
              OkouIcon("folder", size: OkouIconSize.standard)
            }
            Spacer()
            if project.id == thread.projectId {
              OkouIcon("check", size: OkouIconSize.standard)
            }
          }
        }
        .disabled(moving || project.id == thread.projectId || needsUpgrade)
      }
      Section {
        Button("New project", okouSymbol: "folder-plus", action: create)
        if thread.projectId != nil {
          Button("Remove from project", okouSymbol: "folder-minus") { move(to: nil) }
        }
      }
      if let error = projectState.actionError {
        Text(error).font(.okou(.footnote)).foregroundStyle(OkouColor.mutedForeground)
      }
    }
    .font(.okou(.body))
    .foregroundStyle(OkouColor.foreground)
    .disabled(moving || needsUpgrade)
    .searchable(text: $query, prompt: "Search projects")
    .navigationTitle("Move to project")
    .navigationBarTitleDisplayMode(.inline)
    .task { await workspace.projects.activate() }
    .onDisappear { moveTask?.cancel() }
  }

  private func move(to projectID: String?) {
    moving = true
    moveTask = Task {
      // The list retains the mutation before the picker dismisses and cancels its waiter.
      await workspace.moveToProject(thread.id, projectID: projectID) { dismiss() }
      guard !Task.isCancelled else { return }
      moving = false
    }
  }
}
