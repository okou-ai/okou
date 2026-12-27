import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

struct ProjectFolderTarget: Hashable {
  let connectionID: UUID
  let name: String
  let path: String?
}

/// Only an explicitly selected listing becomes part of the create intent.
struct ProjectCreationDraft {
  var name = ""
  private(set) var folder: ChatProjectFolder?
  private(set) var computerName = ""
  private(set) var displayPath = ""
  private(set) var revoked = false
  var trimmed: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
  var dirty: Bool { !trimmed.isEmpty || folder != nil }
  var canCreate: Bool { !trimmed.isEmpty && trimmed.utf16.count <= 120 && !revoked }

  mutating func select(_ choice: ChatProjectFolder, on computer: String, home: String) {
    folder = choice
    computerName = computer
    revoked = false
    let path = choice.path
    let inHome = path.utf8.elementsEqual(home.utf8) || path.utf8.starts(with: (home + "/").utf8)
    displayPath =
      inHome ? "~" + String(decoding: path.utf8.dropFirst(home.utf8.count), as: UTF8.self) : path
    guard trimmed.isEmpty, let component = ComputerFolderListing.name(of: path) else { return }
    name = ""
    for character in component {
      if name.utf16.count + String(character).utf16.count > 120 { break }
      name.append(character)
    }
  }

  mutating func clearFolder() {
    folder = nil
    computerName = ""
    displayPath = ""
    revoked = false
  }

  mutating func revoke(_ id: UUID) {
    guard id == folder?.connectionID else { return }
    revoked = true
    displayPath = ""
  }
}

struct ChatProjectSheet: View {
  let workspace: WorkspaceStore
  let thread: ChatThread?

  private enum Page: Hashable {
    case create
    case computers
    case folder(ProjectFolderTarget)
  }

  @Environment(\.dismiss) private var dismiss
  @State private var path: [Page] = []
  @State private var draft = ProjectCreationDraft()
  @State private var discarding = false
  @State private var saving: Task<Void, Never>?
  @State private var error: String?

  private var resources: RemoteDeviceResources { workspace.settingsResources.remoteDevices }

  var body: some View {
    StoreProvider(workspace.projects.stateStore) {
      NavigationStack(path: $path) {
        Group {
          if let thread {
            ChatProjectPicker(workspace: workspace, thread: thread) { path.append(.create) }
          } else {
            form
          }
        }
        .toolbar { OkouCloseToolbarItem(action: close) }
        .navigationDestination(for: Page.self) { page in
          Group {
            switch page {
            case .create: form
            case .computers:
              ProjectComputerPicker(resources: resources) { target in path.append(.folder(target)) }
            case .folder(let target):
              ProjectDirectoryPicker(
                resources: resources, target: target,
                revoked: { draft.revoke(target.connectionID) },
                choose: { choice, home in select(choice, on: target, home: home) })
            }
          }
          .toolbar { OkouCloseToolbarItem(action: close) }
        }
      }
      .interactiveDismissDisabled(draft.dirty || saving != nil)
      .confirmationDialog(
        computerText("Discard unsaved changes?"), isPresented: $discarding,
        titleVisibility: .visible
      ) {
        Button("Discard", role: .destructive) { dismiss() }
        Button("Cancel", role: .cancel) {}
      } message: {
        Text(computerText("Your project name and folder selection will be discarded."))
      }
    }
    .presentationDetents([.medium, .large])
    .presentationDragIndicator(.visible)
    .okouSheetBackground()
    .onDisappear { saving?.cancel() }
  }

  private var form: some View {
    Form {
      if let thread {
        Section { Text(verbatim: thread.title).font(.okou(.subheadline)) }
      }
      Section {
        TextField("Project name", text: $draft.name)
          .accessibilityIdentifier("project-name")
          .submitLabel(.done)
          .onSubmit(create)
          .frame(minHeight: 52)
      } header: {
        Text("Project name")
      } footer: {
        if draft.trimmed.utf16.count > 120 {
          Text(computerText("Project name must be 120 characters or fewer."))
            .foregroundStyle(OkouColor.destructive)
        }
      }
      Section {
        HStack(spacing: OkouSpace.sm) {
          Button(action: browse) {
            folderLabel.frame(minHeight: 52).contentShape(Rectangle())
          }
          .buttonStyle(.plain)
          if draft.folder != nil {
            Button {
              draft.clearFolder()
            } label: {
              OkouIcon("circle-x", size: OkouIconSize.standard)
                .foregroundStyle(OkouColor.mutedForeground)
                .frame(minWidth: 44, minHeight: 44)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(computerText("Clear folder"))
          }
        }
      } footer: {
        if draft.revoked {
          Text(
            computerText(
              "You no longer have access to this computer. Choose another or clear the folder."))
        } else if draft.folder != nil {
          Text(computerText("You can’t change or remove the folder after creating the project."))
        }
      }
      if let error {
        Section { Text(verbatim: error).foregroundStyle(OkouColor.mutedForeground) }
      }
    }
    .font(.okou(.body))
    .disabled(saving != nil)
    .navigationTitle("New project")
    .navigationBarTitleDisplayMode(.inline)
    .navigationBarBackButtonHidden(saving != nil)
    .safeAreaInset(edge: .bottom) {
      Button(action: create) {
        if saving != nil {
          Text(computerText("Creating…"))
        } else {
          Text(thread == nil ? computerText("Create") : computerText("Create and move"))
        }
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      .disabled(saving != nil || !draft.canCreate)
      .padding(OkouSpace.lg)
    }
  }

  private var folderLabel: some View {
    HStack(spacing: OkouSpace.md) {
      if let folder = draft.folder {
        SelectedProjectComputer(resources: resources, connectionID: folder.connectionID) {
          draft.revoke(folder.connectionID)
        }
        VStack(alignment: .leading, spacing: OkouSpace.xs) {
          Text(verbatim: draft.computerName)
          if !draft.revoked {
            Text(verbatim: draft.displayPath).font(.okou(.footnote))
              .lineLimit(2).truncationMode(.middle).foregroundStyle(OkouColor.mutedForeground)
          }
        }
        Spacer(minLength: 0)
      } else {
        OkouIcon("monitor", size: OkouIconSize.standard)
        Text(computerText("Computer folder"))
        Spacer(minLength: 0)
        Text("Optional").foregroundStyle(OkouColor.mutedForeground)
      }
      OkouIcon("chevron-right", size: OkouIconSize.standard).foregroundStyle(
        OkouColor.mutedForeground)
    }
  }

  private func select(_ choice: ChatProjectFolder, on target: ProjectFolderTarget, home: String) {
    draft.select(choice, on: target.name, home: home)
    path = thread == nil ? [] : [.create]
  }

  private func browse() {
    path.append(.computers)
    if let folder = draft.folder, !draft.revoked {
      path.append(
        .folder(
          ProjectFolderTarget(
            connectionID: folder.connectionID, name: draft.computerName, path: folder.path)))
    }
  }

  private func close() {
    guard saving == nil else { return }
    if draft.dirty { discarding = true } else { dismiss() }
  }

  private func create() {
    guard saving == nil, draft.canCreate, !workspace.actionStatus.needsUpgrade else { return }
    error = nil
    saving = Task { [draft] in
      let created = await workspace.projects.create(
        name: draft.trimmed, fromThreadID: thread?.id, folder: draft.folder)
      guard !Task.isCancelled else { return }
      saving = nil
      if created != nil {
        dismiss()
      } else {
        error =
          workspace.projects.actionError ?? computerText("Couldn’t create the project. Try again.")
      }
    }
  }
}
