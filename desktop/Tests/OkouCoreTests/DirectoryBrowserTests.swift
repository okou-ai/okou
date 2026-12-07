import Foundation
import XCTest

@testable import OkouCore

@MainActor
final class DirectoryBrowserTests: XCTestCase {
  private func makeFixture() throws -> URL {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(
      "okou-dir-browser-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    return root
  }

  func testListsOnlyVisibleSubdirectoriesAndResolvesTildeAndParent() async throws {
    let home = try makeFixture()
    defer { try? FileManager.default.removeItem(at: home) }

    try FileManager.default.createDirectory(
      at: home.appendingPathComponent("workspace/coffee-watch"),
      withIntermediateDirectories: true)
    try FileManager.default.createDirectory(
      at: home.appendingPathComponent("Downloads"),
      withIntermediateDirectories: true)
    try FileManager.default.createDirectory(
      at: home.appendingPathComponent(".hidden"),
      withIntermediateDirectories: true)
    try "notes".write(
      to: home.appendingPathComponent("readme.txt"), atomically: true, encoding: .utf8)

    let linkedTarget = try makeFixture()
    defer { try? FileManager.default.removeItem(at: linkedTarget) }
    try FileManager.default.createSymbolicLink(
      at: home.appendingPathComponent("linked-repo"),
      withDestinationURL: linkedTarget)

    let browser = DirectoryBrowser(home: home)
    let homeReply = await browser.list(path: nil, budget: 5)
    XCTAssertEqual(homeReply["status"].string, "succeeded")
    XCTAssertEqual(homeReply["result"]["path"].string, home.standardizedFileURL.path)
    XCTAssertEqual(
      homeReply["result"]["parentPath"].string,
      home.deletingLastPathComponent().standardizedFileURL.path)
    XCTAssertEqual(homeReply["result"]["homePath"].string, home.standardizedFileURL.path)
    XCTAssertEqual(homeReply["result"]["truncated"].bool, false)

    let names = (homeReply["result"]["directories"].array ?? []).compactMap { $0["name"].string }
    XCTAssertEqual(names, ["Downloads", "linked-repo", "workspace"])

    let nestedReply = await browser.list(path: "~/workspace", budget: 5)
    XCTAssertEqual(nestedReply["status"].string, "succeeded")
    XCTAssertEqual(
      nestedReply["result"]["path"].string,
      home.appendingPathComponent("workspace").standardizedFileURL.path)
    XCTAssertEqual(nestedReply["result"]["parentPath"].string, home.standardizedFileURL.path)
    let nestedNames = (nestedReply["result"]["directories"].array ?? []).compactMap {
      $0["name"].string
    }
    XCTAssertEqual(nestedNames, ["coffee-watch"])
  }

  func testReportsTruncationAndRejectsMissingOrFilePaths() async throws {
    let home = try makeFixture()
    defer { try? FileManager.default.removeItem(at: home) }

    for name in ["alpha", "beta", "gamma"] {
      try FileManager.default.createDirectory(
        at: home.appendingPathComponent(name), withIntermediateDirectories: true)
    }
    let fileURL = home.appendingPathComponent("file.txt")
    try "hello".write(to: fileURL, atomically: true, encoding: .utf8)

    let browser = DirectoryBrowser(home: home, maxDirectories: 2)
    let reply = await browser.list(path: home.path, budget: 5)
    XCTAssertEqual(reply["status"].string, "succeeded")
    XCTAssertEqual(reply["result"]["truncated"].bool, true)
    let names = (reply["result"]["directories"].array ?? []).compactMap { $0["name"].string }
    XCTAssertEqual(names, ["alpha", "beta"])

    let missing = await browser.list(path: home.appendingPathComponent("does-not-exist").path, budget: 5)
    XCTAssertEqual(missing["status"].string, "failed")
    XCTAssertEqual(missing["error"]["code"].string, "invalid_arguments")

    let notADir = await browser.list(path: fileURL.path, budget: 5)
    XCTAssertEqual(notADir["status"].string, "failed")
    XCTAssertEqual(notADir["error"]["code"].string, "invalid_arguments")

    let relative = await browser.list(path: "workspace/coffee-watch", budget: 5)
    XCTAssertEqual(relative["status"].string, "failed")
    XCTAssertEqual(relative["error"]["code"].string, "invalid_arguments")
  }

  func testRootHasNullParentPath() async {
    let browser = DirectoryBrowser()
    let reply = await browser.list(path: "/", budget: 5)
    XCTAssertEqual(reply["status"].string, "succeeded")
    XCTAssertEqual(reply["result"]["path"].string, "/")
    XCTAssertEqual(reply["result"]["parentPath"], .null)
  }

  func testCommandExecutorRunsDirectoryListingWithoutGuiHelperOrShell() async throws {
    let home = try makeFixture()
    defer { try? FileManager.default.removeItem(at: home) }
    try FileManager.default.createDirectory(
      at: home.appendingPathComponent("project-a"), withIntermediateDirectories: true)

    let executor = CommandExecutor(
      helper: NativeProcess(executable: home.appendingPathComponent("missing-gui-helper")),
      directories: DirectoryBrowser(home: home))
    let capabilities = await executor.supportedCapabilities()
    XCTAssertTrue(capabilities.contains("directories.list"))

    let time = "2026-12-07T00:00:00.000Z"
    let claim = ComputerUseCommandClaim.Command(
      id: "dir-list-1",
      kind: .directoriesList,
      status: .running,
      hostId: "host-1",
      hostName: "Mac",
      payload: .init(path: "~"),
      timeoutMs: 15_000,
      createdAt: time,
      claimedAt: time,
      completedAt: nil)
    let response = await executor.execute(claim, claimStarted: .now)
    XCTAssertEqual(response["status"].string, "succeeded")
    let names = (response["result"]["directories"].array ?? []).compactMap { $0["name"].string }
    XCTAssertEqual(names, ["project-a"])
  }
}
