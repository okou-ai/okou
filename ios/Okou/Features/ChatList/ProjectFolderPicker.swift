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

struct ProjectFolderBrowser {
  struct Request: Equatable {
    let path: String?
    let id = UUID()
  }

  enum Read {
    case loading(Request, previous: ComputerFolderListing?)
    case loaded(ComputerFolderListing)
    case failed(path: String?, error: Error, previous: ComputerFolderListing?)
    case revoked
  }

  // A typed path only replaces the browsing result after a successful read.
  private struct PathEdit {
    var address: String
    var attempt: Read?
  }

  private let connectionID: UUID
  private var browse: Read
  private var editor: PathEdit?
  private(set) var listID: UUID?

  init(target: ProjectFolderTarget) {
    connectionID = target.connectionID
    browse = .loading(Request(path: target.path), previous: nil)
  }

  var read: Read? {
    guard let editor else { return browse }
    if case .failed(let path?, _, _) = editor.attempt,
      !path.utf8.elementsEqual(editor.address.utf8)
    {
      return nil
    }
    return editor.attempt
  }

  var request: Request? {
    guard case .loading(let request, _) = read else { return nil }
    return request
  }

  var listing: ComputerFolderListing? {
    switch browse {
    case .loading(_, let previous), .failed(_, _, let previous): previous
    case .loaded(let value): value
    case .revoked: nil
    }
  }

  var selection: ChatProjectFolder? {
    guard case .loaded(let value) = read else { return nil }
    return ChatProjectFolder(connectionID: connectionID, path: value.path)
  }

  var lostAccess: Bool {
    if case .revoked = browse { return true }
    return false
  }

  var editing: Bool { editor != nil }
  var address: String {
    get { editor?.address ?? "" }
    set { editor?.address = newValue }
  }

  mutating func edit() {
    let path: String?
    if case .failed(let failedPath, _, _) = browse {
      path = listing?.path ?? failedPath
    } else {
      path = listing?.path
    }
    editor = PathEdit(address: path ?? "~")
  }

  mutating func cancelEdit() {
    editor = nil
  }

  mutating func open(_ path: String?) {
    update(.loading(Request(path: path), previous: listing))
  }

  mutating func retry() {
    guard case .failed(let path, _, _) = read else { return }
    open(path)
  }

  private mutating func update(_ result: Read) {
    if editing { editor?.attempt = result } else { browse = result }
  }

  mutating func revoke() {
    browse = .revoked
    editor = nil
  }

  mutating func complete(_ current: Request, with result: Result<ComputerFolderListing, Error>) {
    guard request == current else { return }
    switch result {
    case .success(let value) where value.matches(current.path):
      browse = .loaded(value)
      editor = nil
    case .success:
      update(.failed(path: current.path, error: FolderReadError.invalidPath, previous: listing))
    case .failure(let error) where accessLost(error):
      revoke()
    case .failure(let error):
      update(.failed(path: current.path, error: error, previous: listing))
    }
    // Reveal the new listing or its retry row, keeping the text field mounted on edit errors.
    if !editing { listID = current.id }
  }
}

extension ComputerFolderListing {
  static func abbreviatedPath(_ path: String, home: String) -> String {
    if path.utf8.elementsEqual(home.utf8) { return "~" }
    if home == "/" { return "~" + path }
    guard path.utf8.starts(with: (home + "/").utf8) else { return path }
    return "~" + String(path.unicodeScalars.dropFirst(home.unicodeScalars.count))
  }

  // Some hosts trim the requested name and return a different directory.
  fileprivate func matches(_ requested: String?) -> Bool {
    guard let requested else { return true }
    let address = requested.hasPrefix("~") ? Self.abbreviatedPath(path, home: homePath) : path
    return requested.utf8.elementsEqual(address.utf8)
      || (address != "/" && requested.utf8.elementsEqual((address + "/").utf8))
  }

  // A combining mark can join a slash into one Swift Character. Split at the slash scalar.
  static func name(of path: String) -> String? {
    path.unicodeScalars.split(separator: "/").last.map(String.init)
  }

  func isHome(_ path: String) -> Bool {
    path.utf8.elementsEqual(homePath.utf8)
  }

  var breadcrumbs: [String] {
    var current = path
    var paths = [current]
    while !isHome(current) && current != "/" {
      let scalars = current.unicodeScalars
      guard let slash = scalars.lastIndex(of: "/") else { break }
      current = slash == scalars.startIndex ? "/" : String(scalars[..<slash])
      paths.append(current)
    }
    return paths.reversed()
  }
}

struct ProjectDirectoryPicker: View {
  let resources: RemoteDeviceResources
  let target: ProjectFolderTarget
  let revoked: () -> Void
  let choose: (ChatProjectFolder, String) -> Void

  @LoadableValue private var directory: Loadable<ComputerDirectoryRead>
  @State private var browser: ProjectFolderBrowser

  init(
    resources: RemoteDeviceResources, target: ProjectFolderTarget, revoked: @escaping () -> Void,
    choose: @escaping (ChatProjectFolder, String) -> Void
  ) {
    self.resources = resources
    self.target = target
    self.revoked = revoked
    self.choose = choose
    _directory = LoadableValue(task: resources.computers, keepLast: true)
    _browser = State(initialValue: ProjectFolderBrowser(target: target))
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

  var body: some View {
    let request = browser.request
    Group {
      if missing || browser.lostAccess {
        Text(
          computerText(
            "You no longer have access to this computer. Choose another or clear the folder.")
        )
        .padding(OkouSpace.lg)
        .onAppear {
          browser.revoke()
          revoked()
        }
      } else {
        List {
          Section {
            location
            if case .failed(_, let error, _) = browser.read {
              OkouLoadErrorRow(message: message(for: error)) { browser.retry() }
            } else if request != nil {
              OkouLoadingRow("\(computerText("Loading…"))")
            } else if browser.selection == nil && !browser.editing {
              Text(computerText("This path can’t be used for a project. Choose another folder."))
            }
          } header: {
            Text(verbatim: target.name)
          }
          if let listing = browser.listing, !browser.editing {
            children(listing)
          }
        }
        .id(browser.listID)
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
    if browser.editing {
      TextField(computerText("Folder path"), text: $browser.address)
        .autocorrectionDisabled()
        .textInputAutocapitalization(.never)
        .submitLabel(.go)
        .onSubmit(openAddress)
        .disabled(browser.request != nil)
      Button("Cancel") { browser.cancelEdit() }
    } else {
      let listing = browser.listing
      HStack {
        ScrollView(.horizontal) {
          HStack(spacing: OkouSpace.xs) {
            ForEach(listing?.breadcrumbs ?? ["~"], id: \.self) { path in
              let label =
                listing?.isHome(path) == true ? "~" : ComputerFolderListing.name(of: path) ?? "/"
              if path == listing?.path || listing == nil {
                Text(verbatim: label)
              } else {
                Button {
                  browser.open(path)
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
          browser.edit()
        } label: {
          OkouIcon("pencil", size: OkouIconSize.standard).frame(minWidth: 44, minHeight: 44)
        }
        .accessibilityLabel(computerText("Folder path"))
      }
      .buttonStyle(.plain)
      .disabled(browser.request != nil)
    }
  }

  @ViewBuilder private func children(_ current: ComputerFolderListing) -> some View {
    if let parent = current.parentPath {
      Button {
        browser.open(parent)
      } label: {
        Label {
          Text(computerText("Parent folder"))
        } icon: {
          OkouIcon("arrow-up", size: OkouIconSize.standard)
        }
      }
      .disabled(browser.request != nil)
    }
    if current.truncated {
      Text(computerText("Some folders may be missing. Enter a path to open another folder."))
    } else if current.directories.isEmpty {
      Text(computerText("No subfolders"))
    }
    ForEach(current.directories) { folder in
      Button {
        browser.open(folder.path)
      } label: {
        HStack {
          OkouRowLabel(Text(verbatim: folder.name)) {
            OkouIcon("folder", size: OkouIconSize.standard)
          }
          Spacer()
          OkouIcon("chevron-right", size: OkouIconSize.accessory)
        }
      }.disabled(browser.request != nil)
    }
  }

  @ViewBuilder private var actions: some View {
    if browser.editing {
      Button(computerText("Open folder"), action: openAddress)
        .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
        .disabled(!canOpenAddress)
        .padding(OkouSpace.lg)
    } else if let listing = browser.listing {
      let component = ComputerFolderListing.name(of: listing.path) ?? "/"
      Button(computerText("Select “\(component)”")) {
        if let selection = browser.selection { choose(selection, listing.homePath) }
      }
      .buttonStyle(OkouButtonStyle(isPrimary: true, isCapsule: true))
      .disabled(browser.selection == nil)
      .padding(OkouSpace.lg)
    }
  }

  private var canOpenAddress: Bool {
    browser.request == nil
      && !browser.address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
  }

  private func openAddress() {
    if canOpenAddress { browser.open(browser.address) }
  }

  private func read(_ current: ProjectFolderBrowser.Request) async {
    let result: Result<ComputerFolderListing, Error>
    do {
      let value = try await resources.folders(on: target.connectionID, path: current.path)
      result = .success(value)
    } catch {
      result = .failure(error)
    }
    guard !Task.isCancelled else { return }
    browser.complete(current, with: result)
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
