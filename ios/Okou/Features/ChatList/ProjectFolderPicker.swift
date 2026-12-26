import CCStateSwiftUI
import ChatData
import SwiftUI

/// Only mounted after the user chooses a folder. An ordinary create never subscribes to devices.
struct SelectedProjectComputer: View {
  let connectionID: UUID
  let revoked: () -> Void
  @LoadableValue private var directory: Loadable<ComputerDirectoryRead>

  init(resources: RemoteDeviceResources, connectionID: UUID, revoked: @escaping () -> Void) {
    self.connectionID = connectionID
    self.revoked = revoked
    _directory = LoadableValue(task: resources.computers, keepLast: true)
  }

  private var computer: ChatComputer? {
    directory.data?.directory.computers.first { $0.connection?.id == connectionID && !$0.isAndroid }
  }

  private var unavailable: Bool {
    switch directory {
    case .hasData: computer == nil
    case .hasError(let error): accessLost(error)
    case .loading: false
    }
  }

  var body: some View {
    Group {
      if let computer {
        ComputerImage(computer: computer).frame(width: 48)
      } else {
        OkouIcon("monitor", size: OkouIconSize.standard)
      }
    }
    .onChange(of: unavailable, initial: true) { _, missing in
      if missing { revoked() }
    }
  }
}

struct ProjectComputerPicker: View {
  let resources: RemoteDeviceResources
  let choose: (ProjectFolderTarget) -> Void
  @LoadableValue private var directory: Loadable<ComputerDirectoryRead>
  @LoadableStatus<ComputerDirectoryRead> private var refresh: LoadableState
  @State private var query = ""

  init(resources: RemoteDeviceResources, choose: @escaping (ProjectFolderTarget) -> Void) {
    self.resources = resources
    self.choose = choose
    _directory = LoadableValue(task: resources.computers, keepLast: true)
    _refresh = LoadableStatus(task: resources.computers)
  }

  var body: some View {
    List {
      switch directory {
      case .loading: OkouLoadingRow("\(computerText("Loading computers…"))")
      case .hasError: ComputerLoadError(resources: resources)
      case .hasData(let list):
        let mine = filtered(list.mine)
        let shared = filtered(list.shared)
        if mine.isEmpty && shared.isEmpty {
          Text(
            query.isEmpty
              ? computerText(
                "No computers available. You can still create a project without a folder.")
              : String(localized: "No results"))
        }
        group(computerText("My computers"), mine)
        group(computerText("Shared with me"), shared)
      }
    }
    .font(.okou(.body))
    .searchable(text: $query, prompt: Text(computerText("Search computers")))
    .navigationTitle(computerText("Choose computer"))
    .navigationBarTitleDisplayMode(.inline)
    .refreshable { await resources.reload() }
    .onAppear { resources.refresh() }
  }

  private func filtered(_ entries: [ComputerRead]) -> [ComputerRead] {
    entries.filter { entry in
      let item = entry.computer
      return !item.isAndroid && item.connection != nil
        && (query.isEmpty || item.device.displayName.localizedCaseInsensitiveContains(query))
    }
  }

  @ViewBuilder private func group(_ title: String, _ entries: [ComputerRead]) -> some View {
    if !entries.isEmpty {
      Section(title) {
        ForEach(entries) { entry in
          ComputerPresence(entry, refresh: refresh, request: nil) { computer, checking in
            if let connection = computer.connection {
              Button {
                choose(
                  ProjectFolderTarget(
                    connectionID: connection.id, name: computer.device.displayName, path: nil))
              } label: {
                ComputerLabel(computer: computer, checking: checking, chevron: true)
              }.disabled(!computer.shared && computer.host?.status == "offline")
            }
          }
        }
      }
    }
  }
}

private func accessLost(_ error: Error) -> Bool {
  if let error = error as? FolderReadError { return error == .access }
  guard let status = (error as? APIClientError)?.statusCode else { return false }
  return status == 401 || status == 403 || status == 404
}

struct ProjectDirectoryPicker: View {
  let resources: RemoteDeviceResources
  let target: ProjectFolderTarget
  let revoked: () -> Void
  let choose: (ChatProjectFolder, String) -> Void

  private struct Request: Equatable {
    let path: String?
    let id = UUID()
  }

  @LoadableValue private var directory: Loadable<ComputerDirectoryRead>
  @State private var request: Request?
  @State private var listing: ComputerFolderListing?
  @State private var editing = false
  @State private var address = ""
  @State private var failure: String?
  @State private var lostAccess = false
  @State private var failedPath: String?

  init(
    resources: RemoteDeviceResources, target: ProjectFolderTarget, revoked: @escaping () -> Void,
    choose: @escaping (ChatProjectFolder, String) -> Void
  ) {
    self.resources = resources
    self.target = target
    self.revoked = revoked
    self.choose = choose
    _directory = LoadableValue(task: resources.computers, keepLast: true)
    _request = State(initialValue: Request(path: target.path))
  }

  private var missing: Bool {
    switch directory {
    case .hasData(let snapshot):
      !snapshot.directory.computers.contains {
        !$0.isAndroid && $0.connection?.id == target.connectionID
      }
    case .hasError(let error): accessLost(error)
    case .loading: false
    }
  }

  private var selection: ChatProjectFolder? {
    guard let listing else { return nil }
    return ChatProjectFolder(connectionID: target.connectionID, path: listing.path)
  }

  var body: some View {
    Group {
      if missing || lostAccess {
        Text(
          computerText(
            "You no longer have access to this computer. Choose another or clear the folder.")
        )
        .padding(OkouSpace.lg)
        .onAppear(perform: revoke)
      } else {
        List {
          Section {
            location
            if let failure {
              OkouLoadErrorRow(message: failure) { open(failedPath) }
            } else if request != nil {
              OkouLoadingRow("\(computerText("Loading…"))")
            } else if selection == nil && !editing {
              Text(computerText("This path can’t be used for a project. Choose another folder."))
            }
          } header: {
            Text(verbatim: target.name)
          }
          if let listing, !editing {
            children(listing)
          }
        }
        .id(listing?.path)
        .font(.okou(.body))
        .safeAreaInset(edge: .bottom) { actions }
        .task(id: request) {
          if let request { await read(request) }
        }
      }
    }
    .navigationTitle(computerText("Choose folder"))
    .navigationBarTitleDisplayMode(.inline)
  }

  @ViewBuilder private var location: some View {
    if editing {
      TextField(computerText("Folder path"), text: $address)
        .autocorrectionDisabled()
        .textInputAutocapitalization(.never)
        .submitLabel(.go)
        .onSubmit(openAddress)
        .disabled(request != nil)
      Button("Cancel") {
        request = nil
        failure = nil
        editing = false
        if listing == nil { open(target.path) }
      }
    } else {
      HStack {
        ScrollView(.horizontal) {
          HStack(spacing: OkouSpace.xs) {
            ForEach(components, id: \.self) { path in
              let label =
                path == listing?.homePath ? "~" : String(path.split(separator: "/").last ?? "/")
              if path == listing?.path || listing == nil {
                Text(verbatim: label)
              } else {
                Button {
                  open(path)
                } label: {
                  Text(verbatim: label).frame(minWidth: 44, minHeight: 44)
                }
                OkouIcon("chevron-right", size: OkouIconSize.accessory)
              }
            }
          }
        }
        .scrollIndicators(.hidden)
        .defaultScrollAnchor(.trailing, for: .initialOffset)
        Button {
          address = listing?.path ?? target.path ?? "~"
          failure = nil
          editing = true
        } label: {
          OkouIcon("pencil", size: OkouIconSize.standard).frame(minWidth: 44, minHeight: 44)
        }
        .accessibilityLabel(computerText("Folder path"))
      }
      .buttonStyle(.plain)
      .disabled(request != nil)
    }
  }

  private var components: [String] {
    guard let listing else { return ["~"] }
    var path = listing.path
    var paths = [path]
    while path != listing.homePath && path != "/" {
      guard let slash = path.lastIndex(of: "/") else { break }
      path = slash == path.startIndex ? "/" : String(path[..<slash])
      paths.append(path)
    }
    return paths.reversed()
  }

  @ViewBuilder private func children(_ current: ComputerFolderListing) -> some View {
    if let parent = current.parentPath {
      Button {
        open(parent)
      } label: {
        Label {
          Text(computerText("Parent folder"))
        } icon: {
          OkouIcon("arrow-up", size: OkouIconSize.standard)
        }
      }
      .disabled(request != nil)
    }
    if current.truncated {
      Text(computerText("Some folders may be missing. Enter a path to open another folder."))
    } else if current.directories.isEmpty {
      Text(computerText("No subfolders"))
    }
    ForEach(current.directories, id: \.path) { folder in
      Button {
        open(folder.path)
      } label: {
        HStack {
          OkouRowLabel(Text(verbatim: folder.name)) {
            OkouIcon("folder", size: OkouIconSize.standard)
          }
          Spacer()
          OkouIcon("chevron-right", size: OkouIconSize.accessory)
        }
      }.disabled(request != nil)
    }
  }

  @ViewBuilder private var actions: some View {
    if editing {
      Button(computerText("Open folder"), action: openAddress)
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
        .disabled(!canOpenAddress)
        .padding(OkouSpace.lg)
    } else if let selection, let listing {
      let component = selection.path.split(separator: "/").last.map { String($0) } ?? "/"
      Button(computerText("Select “\(component)”")) { choose(selection, listing.homePath) }
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
        .disabled(request != nil || failure != nil)
        .padding(OkouSpace.lg)
    }
  }

  private var canOpenAddress: Bool {
    request == nil && !address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
  }

  private func openAddress() {
    if canOpenAddress { open(address) }
  }

  private func open(_ path: String?) {
    failure = nil
    request = Request(path: path)
  }

  private func revoke() {
    listing = nil
    request = nil
    address = ""
    failedPath = nil
    lostAccess = true
    revoked()
  }

  private func read(_ current: Request) async {
    do {
      let value = try await resources.folders(on: target.connectionID, path: current.path)
      guard !Task.isCancelled, request == current else { return }
      listing = value
      editing = false
      request = nil
    } catch {
      guard !Task.isCancelled, request == current else { return }
      request = nil
      if accessLost(error) {
        revoke()
        return
      }
      failedPath = current.path
      failure = message(for: error)
    }
  }

  private func message(for error: Error) -> String {
    if let issue = error as? FolderReadError {
      switch issue {
      case .invalidPath:
        return computerText("This path can’t be used for a project. Choose another folder.")
      case .denied: return computerText("You don’t have permission to open this folder.")
      case .missing: return computerText("Folder not found. Check the path.")
      case .access:
        return computerText(
          "You no longer have access to this computer. Choose another or clear the folder.")
      }
    }
    let api = error as? APIClientError
    if api?.serverCode == "HOST_OFFLINE" { return computerText("Offline") }
    if api?.serverCode == "HOST_UNSUPPORTED"
      || (error as? ComputerConnectionFailure) == .unsupported
    {
      return computerText("Update Okou on this computer to browse folders.")
    }
    return computerText("Couldn’t read folders. Check the connection and try again.")
  }
}
