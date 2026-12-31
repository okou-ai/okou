import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ProjectFolderTests: XCTestCase {
  func testCancellingPathEntryRestoresTheFailedChildAndRetrySelectsOnlyThatFolder() throws {
    let target = ProjectFolderTarget(connectionID: UUID(), name: "Studio", path: nil)
    var browser = ProjectFolderBrowser(target: target)
    let home = ComputerFolderListing(
      path: "/home", parentPath: "/", homePath: "/home",
      directories: [.init(name: "Atlas", path: "/home/Atlas")], truncated: false)
    let initial = try XCTUnwrap(browser.request)
    browser.complete(initial, with: .success(home))
    XCTAssertEqual(browser.selection?.path, "/home")
    let homeList = browser.listID

    browser.open("/home/Atlas")
    let child = try XCTUnwrap(browser.request)
    XCTAssertEqual(browser.listing?.path, "/home")
    XCTAssertEqual(browser.listID, homeList)
    XCTAssertNil(browser.selection)
    browser.complete(child, with: .failure(FolderReadError.denied))
    XCTAssertNotEqual(browser.listID, homeList)
    let failedList = browser.listID
    browser.edit()
    browser.address = "/other"
    browser.open(browser.address)
    browser.complete(try XCTUnwrap(browser.request), with: .failure(FolderReadError.missing))
    XCTAssertEqual(browser.listID, failedList)
    browser.cancelEdit()
    XCTAssertNil(browser.request)
    XCTAssertEqual(browser.listing?.path, "/home")
    XCTAssertNil(browser.selection)

    browser.retry()
    let retry = try XCTUnwrap(browser.request)
    XCTAssertEqual(retry.path, "/home/Atlas")
    let atlas = ComputerFolderListing(
      path: "/home/Atlas", parentPath: "/home", homePath: "/home", directories: [],
      truncated: false)
    browser.complete(retry, with: .success(atlas))
    let folder = try XCTUnwrap(browser.selection)
    XCTAssertEqual(folder.connectionID, target.connectionID)
    XCTAssertEqual(folder.path, "/home/Atlas")
  }

  func testAListingForATrimmedSiblingCannotReplaceTheRequestedFolder() throws {
    let target = ProjectFolderTarget(connectionID: UUID(), name: "Studio", path: nil)
    var browser = ProjectFolderBrowser(target: target)
    let home = ComputerFolderListing(
      path: "/home", parentPath: "/", homePath: "/home",
      directories: [.init(name: "Atlas ", path: "/home/Atlas ")], truncated: false)
    let sibling = ComputerFolderListing(
      path: "/home/Atlas", parentPath: "/home", homePath: "/home", directories: [],
      truncated: false)
    browser.complete(try XCTUnwrap(browser.request), with: .success(home))
    browser.open(home.directories[0].path)
    browser.complete(try XCTUnwrap(browser.request), with: .success(sibling))
    XCTAssertNil(browser.selection)
    XCTAssertEqual(browser.listing?.path, "/home")
    browser.edit()
    browser.address = "~/Atlas "
    browser.open(browser.address)
    browser.complete(try XCTUnwrap(browser.request), with: .success(sibling))
    XCTAssertNil(browser.selection)
    XCTAssertEqual(browser.address, "~/Atlas ")
    browser.address = "~/Atlas/"
    browser.open(browser.address)
    browser.complete(try XCTUnwrap(browser.request), with: .success(sibling))
    XCTAssertEqual(browser.selection?.path, "/home/Atlas")
  }

  func testEditingAFailedPathRemovesItsErrorAndRetryTarget() throws {
    let target = ProjectFolderTarget(connectionID: UUID(), name: "Studio", path: "/saved")
    var browser = ProjectFolderBrowser(target: target)
    let initial = try XCTUnwrap(browser.request)
    browser.complete(initial, with: .failure(FolderReadError.denied))
    browser.edit()
    browser.address = "/é"
    browser.open(browser.address)
    let attempt = try XCTUnwrap(browser.request)
    browser.complete(attempt, with: .failure(FolderReadError.missing))
    XCTAssertNotNil(browser.read)

    browser.address = "/e\u{301}"
    XCTAssertNil(browser.read)
    browser.retry()
    XCTAssertNil(browser.request)
    browser.cancelEdit()
    browser.retry()
    XCTAssertEqual(browser.request?.path, "/saved")
  }

  func testCancelledReadCannotReplaceAFailedReopenAndRevocationDiscardsTheEdit() throws {
    let target = ProjectFolderTarget(connectionID: UUID(), name: "Studio", path: "/saved")
    var browser = ProjectFolderBrowser(target: target)
    let initial = try XCTUnwrap(browser.request)
    browser.complete(initial, with: .failure(FolderReadError.missing))
    browser.edit()
    browser.open("/other")
    let cancelled = try XCTUnwrap(browser.request)
    browser.cancelEdit()
    let other = ComputerFolderListing(
      path: "/other", parentPath: "/", homePath: "/home", directories: [], truncated: false)
    browser.complete(cancelled, with: .success(other))
    XCTAssertNil(browser.request)
    XCTAssertNil(browser.selection)
    browser.retry()
    let retry = try XCTUnwrap(browser.request)
    XCTAssertEqual(retry.path, "/saved")
    let saved = ComputerFolderListing(
      path: "/saved", parentPath: "/", homePath: "/home", directories: [], truncated: false)
    browser.complete(retry, with: .success(saved))
    XCTAssertEqual(browser.selection?.path, "/saved")

    browser.edit()
    browser.open("/private")
    let attempt = try XCTUnwrap(browser.request)
    browser.complete(attempt, with: .failure(FolderReadError.access))
    browser.cancelEdit()
    XCTAssertTrue(browser.lostAccess)
    XCTAssertFalse(browser.editing)
    XCTAssertNil(browser.listing)
    XCTAssertNil(browser.selection)
  }

  func testOnlyConfirmedAbsoluteFoldersCanBecomeBindings() throws {
    let host = UUID()
    for path in [
      "", "relative", "~/Project", "/x\n", "/a\rb", "/a\0b", "/Atlas ", "/Atlas\u{FEFF}"
    ] {
      XCTAssertNil(ChatProjectFolder(connectionID: host, path: path))
    }
    var draft = ProjectCreationDraft()
    draft.name = "\u{FEFF}"
    XCTAssertFalse(draft.canCreate)
    let folder = try XCTUnwrap(ChatProjectFolder(connectionID: host, path: "/Users/you/Atlas"))
    draft.select(folder, on: "Mac", home: "/Users/you")
    XCTAssertEqual(draft.displayPath, "~/Atlas")
    XCTAssertEqual(draft.name, "Atlas")
    draft.name = "Field notes"
    let root = try XCTUnwrap(ChatProjectFolder(connectionID: host, path: "/"))
    draft.select(root, on: "Mac", home: "/Users/you")
    XCTAssertEqual(draft.name, "Field notes")
    draft.revoke(host)
    XCTAssertFalse(draft.canCreate)
    draft.clearFolder()
    XCTAssertTrue(draft.canCreate)
    XCTAssertNil(draft.folder)
    XCTAssertEqual(draft.name, "Field notes")
  }

  func testProjectFolderPathLimitCountsUnicodeCodePoints() {
    let host = UUID()
    let path = "/📁" + String(repeating: "/folder", count: 146)
    XCTAssertEqual(ChatProjectFolder(connectionID: host, path: path)?.path, path)
    XCTAssertNil(ChatProjectFolder(connectionID: host, path: path + "\u{301}"))
  }

  func testFolderRowsAndBindingsKeepDistinctBytesForEquivalentNames() throws {
    let host = UUID()
    let first = ComputerFolderListing.Directory(name: "é", path: "/é")
    let second = ComputerFolderListing.Directory(name: "e\u{301}", path: "/e\u{301}")
    XCTAssertEqual(first.path, second.path)
    XCTAssertNotEqual(first.id, second.id)
    XCTAssertNotEqual(
      try XCTUnwrap(ChatProjectFolder(connectionID: host, path: first.path)),
      try XCTUnwrap(ChatProjectFolder(connectionID: host, path: second.path)))

    var draft = ProjectCreationDraft()
    let sibling = try XCTUnwrap(ChatProjectFolder(connectionID: host, path: second.path + "/Notes"))
    draft.select(sibling, on: "Studio", home: first.path)
    XCTAssertEqual(draft.displayPath, sibling.path)
  }

  func testFolderAddressesKeepExactNamesAndStopAtHomeOrRoot() throws {
    func checkFolder(
      _ home: String, _ path: String, _ address: String, _ name: String?, _ trail: [String]
    ) throws {
      let target = ProjectFolderTarget(connectionID: UUID(), name: "Studio", path: address)
      var browser = ProjectFolderBrowser(target: target)
      let listing = ComputerFolderListing(
        path: path, parentPath: trail.dropLast().last, homePath: home, directories: [],
        truncated: false)
      browser.complete(try XCTUnwrap(browser.request), with: .success(listing))
      let selected = try XCTUnwrap(browser.selection)
      XCTAssertEqual(browser.listing?.breadcrumbs, trail)
      var draft = ProjectCreationDraft()
      draft.select(selected, on: "Studio", home: home)
      XCTAssertEqual(draft.displayPath, address)
      XCTAssertEqual(draft.name, name ?? "")
    }
    try checkFolder("/", "/", "~", nil, ["/"])
    try checkFolder("/", "/Atlas", "~/Atlas", "Atlas", ["/", "/Atlas"])
    try checkFolder("/home", "/home", "~", "home", ["/home"])
    try checkFolder(
      "/home", "/home2/Atlas", "/home2/Atlas", "Atlas", ["/", "/home2", "/home2/Atlas"])
    try checkFolder(
      "/", "/Atlas /notes", "~/Atlas /notes", "notes", ["/", "/Atlas ", "/Atlas /notes"])
  }

  func testAFolderReplyMustMatchTheRequestedSpelling() throws {
    let listing = ComputerFolderListing(
      path: "/home/é", parentPath: "/home", homePath: "/home", directories: [], truncated: false)
    for address in ["~/e\u{301}", "~/é ", "~/é//"] {
      let target = ProjectFolderTarget(connectionID: UUID(), name: "Studio", path: address)
      var browser = ProjectFolderBrowser(target: target)
      browser.complete(try XCTUnwrap(browser.request), with: .success(listing))
      XCTAssertNil(browser.selection)
      XCTAssertNil(browser.listing)
    }
  }

  func testFolderSeparatorsSurviveAdjacentCombiningCharacters() throws {
    let home = "/\u{301}team\u{600}"
    let name = "\u{301}Work"
    let path = home + "/" + name
    let body =
      #"{"path":"\#(path)","parentPath":"\#(home)","homePath":"\#(home)","directories":[],"truncated":false}"#
    let response = "HTTP/1.1 200 OK\r\nContent-Length: \(body.utf8.count)\r\n\r\n" + body
    let listing = try ComputerFileSearch.listing(from: Data(response.utf8))
    XCTAssertEqual(listing.breadcrumbs, [home, path])
    let folder = try XCTUnwrap(ChatProjectFolder(connectionID: UUID(), path: listing.path))
    var draft = ProjectCreationDraft()
    draft.select(folder, on: "Studio", home: listing.homePath)
    XCTAssertEqual(draft.name, name)
    XCTAssertEqual(draft.displayPath, "~/" + name)
  }

  func testBrowseRequestsHomeAndEncodesOnePath() throws {
    let initial = try ComputerFileSearch.directoryRequest(nil)
    XCTAssertTrue(
      try XCTUnwrap(String(data: initial, encoding: .utf8)).hasPrefix(
        "GET /v1/fs/list HTTP/1.1\r\n"))
    let request = try ComputerFileSearch.directoryRequest("/a b+c&d/中 ")
    XCTAssertTrue(
      try XCTUnwrap(String(data: request, encoding: .utf8)).hasPrefix(
        "GET /v1/fs/list?path=/a%20b%2Bc%26d/%E4%B8%AD%20 HTTP/1.1\r\n"))
  }

  func testDirectoryResponseRetainsParentAndTruncationAndReportsReadFailure() throws {
    let body =
      #"{"path":"/home","parentPath":"/","homePath":"/home","directories":[{"name":"Atlas","path":"/home/Atlas"}],"truncated":true}"#
    let response = "HTTP/1.1 200 OK\r\nContent-Length: \(body.utf8.count)\r\n\r\n" + body
    let result = try ComputerFileSearch.listing(from: Data(response.utf8))
    XCTAssertEqual(result.directories.map(\.path), ["/home/Atlas"])
    XCTAssertEqual(result.parentPath, "/")
    XCTAssertTrue(result.truncated)
    let failures: [(Int, FolderReadError)] = [
      (400, .invalidPath), (403, .denied), (404, .missing), (409, .invalidPath)
    ]
    for (status, expected) in failures {
      let failure = Data("HTTP/1.1 \(status) Error\r\nContent-Length: 0\r\n\r\n".utf8)
      XCTAssertThrowsError(try ComputerFileSearch.listing(from: failure)) { error in
        XCTAssertEqual(error as? FolderReadError, expected)
      }
    }
    XCTAssertThrowsError(try ComputerFileSearch.listing(from: Data(response.utf8.dropLast())))
  }

  func testMissingBoundProjectTargetRefreshesTheSelectedComputer() async throws {
    let host = UUID()
    let shared = Mutex(true)
    let fixture = workspaceStoreFixture { request in
      if matchesChatRequest(request, method: "GET", path: "/api/feature-switches/enabled") {
        return .init(body: #"{"enabled":[]}"#)
      }
      if request.url?.path == "/api/remote-devices/sync" {
        let visible = shared.withLock { $0 }
        let query = visible ? ["live": "1"] : ["live": "1", "since": "0"]
        guard
          matchesChatRequest(request, method: "GET", path: "/api/remote-devices/sync", query: query)
        else { throw URLError(.unsupportedURL) }
        let device = """
          {"id":"\(host)","displayName":"Studio","sharedWithMe":true,
          "connections":[{"id":"\(host)","kind":"standalone","displayName":"Studio"}]}
          """
        return .init(
          body: """
            {"userId":"\(ChatHTTPFixture.userID)","orgId":"\(ChatHTTPFixture.workspaceID)",
            "throughSeq":0,"more":false,"reset":\(visible),"upserts":[],"deletes":[],
            "live":{"owned":[],"shared":[\(visible ? device : "")]}}
            """)
      }
      guard matchesChatRequest(request, method: "POST", path: "/api/projects") else {
        throw URLError(.unsupportedURL)
      }
      shared.withLock { $0 = false }
      return .init(
        status: 404, body: #"{"error":{"code":"NOT_FOUND","message":"Project not found"}}"#)
    }
    let cache = CacheTestDirectory(owner: self).cache(scope: fixture.memberScope)
    let workspace = WorkspaceStore(client: fixture.client, webURL: fixture.baseURL, cache: cache)
    defer { workspace.close() }
    let resources = workspace.settingsResources
    let computers = resources.remoteDevices.computers
    let before = try await resources.store.get(computers).value
    XCTAssertEqual(before.shared.first?.computer.connection?.id, host)
    let folder = try XCTUnwrap(ChatProjectFolder(connectionID: host, path: "/home/Atlas"))
    let created = await workspace.projects.create(
      name: "Field notes", fromThreadID: storeThreadID, folder: folder)
    XCTAssertNil(created)
    let after = try await resources.store.get(computers).value
    XCTAssertTrue(after.shared.isEmpty)
  }

  func testAnExplicitRetryUsesTheSameIDOnlyForTheSameSubmittedNameAndFolder() async throws {
    let attempts = ProjectAttempts()
    let fixture = workspaceStoreFixture { request in
      guard matchesChatRequest(request, method: "POST", path: "/api/projects") else {
        throw URLError(.unsupportedURL)
      }
      let fields = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
      let id = try XCTUnwrap(fields["id"])
      let name = try XCTUnwrap(fields["name"])
      attempts.value.withLock { $0.append((id, Data(name.utf8))) }
      return .init(status: 400, body: #"{"error":{"message":"Rejected"}}"#)
    }
    let workspace = fixture.workspace()
    defer { workspace.close() }
    let host = UUID()
    let first = try XCTUnwrap(ChatProjectFolder(connectionID: host, path: "/one"))
    let other = try XCTUnwrap(ChatProjectFolder(connectionID: host, path: "/two"))
    let switched = try XCTUnwrap(ChatProjectFolder(connectionID: UUID(), path: "/two"))
    let decomposed = "Cafe\u{301}"
    for (name, folder) in [
      ("\u{FEFF}Café ", first), ("Café", first), (decomposed, first),
      (decomposed, other), (decomposed, switched)
    ] {
      let result = await workspace.projects.create(name: name, folder: folder)
      XCTAssertNil(result)
    }
    let writes = attempts.value.withLock { $0 }
    let expectedNames = ["Café", "Café", decomposed, decomposed, decomposed]
    XCTAssertEqual(writes.map(\.name), expectedNames.map { Data($0.utf8) })
    let ids = writes.map(\.id)
    XCTAssertEqual(ids.first, ids.dropFirst().first)
    XCTAssertEqual(Set(ids).count, 4)
  }
}

private final class ProjectAttempts: Sendable {
  let value = Mutex<[(id: String, name: Data)]>([])
}
