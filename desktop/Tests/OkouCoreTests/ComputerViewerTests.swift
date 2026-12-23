import Darwin
import Foundation
import XCTest

@testable import OkouCore

private actor Wire {
  private var bytes: Data
  private(set) var output: [Data] = []

  init(_ bytes: Data = Data()) { self.bytes = bytes }

  func read(_ length: Int) throws -> Data {
    guard length <= bytes.count else { throw ComputerFailure.disconnected }
    defer { bytes.removeFirst(length) }
    return Data(bytes.prefix(length))
  }

  func write(_ data: Data) { output.append(data) }

  nonisolated var channel: ComputerChannel {
    ComputerChannel(
      read: { try await self.read($0) }, write: { await self.write($0) },
      readChunk: { try await self.read(1) })
  }
}

@MainActor
final class ComputerViewerTests: XCTestCase {
  private let host = "50000000-0000-0000-0000-000000000001"
  private let session = "40000000-0000-0000-0000-000000000002"
  private let format = DesktopFormat(width: 1280, height: 720, codec: 1, pixelScroll: true)

  private func device(shared: Bool = false, v3: Bool = true)
    -> RemoteDeviceDirectory.DevicesElement
  {
    .init(
      id: "computer", displayName: "Studio", accessAllowed: false, accessExpiresAt: nil,
      connections: [
        .init(
          supportsTerminal: true, supportsRemoteDesktop: true, id: host, kind: .desktop,
          hostKind: .desktop, displayName: "Studio", lastSeenAt: nil, sshDependencyIds: [])
      ], sharedWithMe: shared, supportsTunnelV3: v3, serviceSessions: true)
  }

  func testDirectoryRequiresLivePresenceOnlyForOwnedComputers() async throws {
    XCTAssertNil(RemoteComputer(device(), excluding: host))
    let owned = try XCTUnwrap(RemoteComputer(device(), excluding: nil))
    let shared = try XCTUnwrap(RemoteComputer(device(shared: true), excluding: nil))
    let old = try XCTUnwrap(RemoteComputer(device(v3: false), excluding: nil))
    XCTAssertFalse(owned.reachable(nil))
    XCTAssertFalse(
      owned.reachable(.init(id: "another", osVersion: "14", status: .online, lastSeenAt: "")))
    XCTAssertTrue(
      owned.reachable(.init(id: host, osVersion: "14", status: .online, lastSeenAt: "")))
    XCTAssertTrue(shared.reachable(nil))
    XCTAssertTrue(shared.supportsDesktop)
    XCTAssertFalse(old.supportsDesktop)
    XCTAssertFalse(old.supportsTerminal)
    let url = try XCTUnwrap(URL(string: "https://example.test"))
    for computer in [owned, shared] {
      XCTAssertEqual(
        computer.terminalURL(platform: url)?.absoluteString,
        "https://example.test/computers?scope=remote-control&terminal=\(host)&sidebar=1")
    }
    XCTAssertNil(old.terminalURL(platform: url))
  }

  func testMuxReadsAcrossRecordsAndStopsAtFin() async throws {
    let pipe = Pipe()
    try pipe.fileHandleForWriting.write(
      contentsOf: Data([
        0, 0, 0, 1, 0, 0, 0, 2, 65, 66, 0, 0, 0, 3, 67, 68, 69, 0, 0, 0, 0,
      ]))
    try pipe.fileHandleForWriting.close()
    let channel = try await ComputerChannel.muxStream(pipe.fileHandleForReading)
    let header = try await channel.read(3)
    let body = try await channel.read(2)
    XCTAssertEqual(header, Data("ABC".utf8))
    XCTAssertEqual(body, Data("DE".utf8))
    do {
      _ = try await channel.read(1)
      XCTFail("FIN must end the session")
    } catch ComputerFailure.disconnected {}
  }

  func testCancelledMuxReadShutsDownTheStreamBeforeTheHelperExits() async throws {
    var pair: [Int32] = [-1, -1]
    guard socketpair(AF_UNIX, SOCK_STREAM, 0, &pair) == 0 else {
      return XCTFail("Could not create a test socket pair")
    }
    let local = FileHandle(fileDescriptor: pair[0], closeOnDealloc: true)
    let remote = FileHandle(fileDescriptor: pair[1], closeOnDealloc: true)
    try remote.write(contentsOf: Data([0, 0, 0, 1]))
    let channel = try await ComputerChannel.muxStream(local)
    let pending = Task { try await channel.read(1) }
    pending.cancel()
    do {
      _ = try await pending.value
      XCTFail("A cancelled stream must stop reading")
    } catch is CancellationError {}
    // The remote end observes EOF while the viewer still retains its handle.
    var byte: UInt8 = 0
    let count = recv(remote.fileDescriptor, &byte, 1, Int32(MSG_DONTWAIT))
    XCTAssertEqual(count, 0)
    XCTAssertGreaterThanOrEqual(local.fileDescriptor, 0)
  }

  func testMismatchedWelcomeCannotRequestAStreamGrant() async throws {
    let welcome: JSONValue = .object([
      "type": .string("welcome"), "nodeId": .string(host), "endpointId": .string("wrong"),
      "kind": .string("desktop"), "services": .array([.string("svc:control")]),
      "version": .number(3), "streamGrants": .bool(true), "sessionId": .string(session),
    ])
    let wire = try Wire(ComputerChannel.packet(welcome))
    let offer = ComputerOffer(
      service: .control, ticket: "connect-only",
      target: .init(
        nodeId: host, endpointId: "expected", relayUrls: [], directAddrs: ["127.0.0.1:1"]))
    do {
      _ = try await wire.channel.hello(offer, version: "1")
      XCTFail("Unexpected endpoint")
    } catch ComputerFailure.denied {}
  }

  func testDesktopUsesSingleUseGrantAndAcknowledgesDecodedPicturesInOrder() async throws {
    var data = try ComputerChannel.packet(["type": "opened"])
    data.append(Data("OKS2".utf8))
    data.append(contentsOf: [5, 0, 2, 208, 1, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1, 42])
    let wire = Wire(data)
    let channel = wire.channel
    try await channel.open(.init(id: session, ticket: "desktop-only"), displaySwitch: true)
    let format = try await channel.negotiate(pixelScroll: true)
    XCTAssertEqual(format.width, 1280)
    XCTAssertEqual(format.height, 720)
    try await channel.receivePicture(
      first: true, displaySwitch: true,
      display: { bytes, key in
        XCTAssertTrue(key)
        await wire.write(bytes)
      }, acknowledge: { await wire.write(Data([0])) })
    let result = await wire.output
    let open = try JSONDecoder().decode(JSONValue.self, from: XCTUnwrap(result.first).dropFirst(4))
    XCTAssertEqual(open["operation"].string, "desktop")
    XCTAssertEqual(open["authorization"]["ticket"].string, "desktop-only")
    XCTAssertEqual(
      Array(result.dropFirst()),
      [
        Data([0x2b]), Data([0, 0, 0, 0]), Data([0]), Data([42]), Data([0]),
      ])
  }

  func testInvalidFirstFrameIsNeverPresentedOrAcknowledged() async throws {
    for bytes: [UInt8] in [[2, 0, 0, 0, 1, 42], [1, 1, 0, 0, 1], [4, 0, 0, 0, 16]] {
      do {
        try await Wire(Data(bytes)).channel.receivePicture(
          first: true, displaySwitch: false, display: { _, _ in XCTFail("Unexpected picture") },
          acknowledge: { XCTFail("Unexpected acknowledgement") })
        XCTFail("Expected a valid key frame")
      } catch ComputerFailure.invalidVideo {}
    }
  }

  private func viewer(_ wire: Wire, control: Bool = true) -> ComputerInput {
    ComputerInput(format: format, control: control, write: wire.channel.write) {
      XCTFail("Unexpected disconnect")
    }
  }

  func testShortcutTargetAndLocalExceptionsRoutePhysicalKeys() {
    let local = ViewerShortcutRouting(target: .local, sendTab: true, sendSpace: true)
    XCTAssertFalse(local.requiresCapture)
    XCTAssertNil(local.shortcut(for: 48))
    XCTAssertNil(local.shortcut(for: 49))

    let remote = ViewerShortcutRouting(target: .remote, sendTab: true, sendSpace: true)
    XCTAssertEqual(remote.shortcut(for: 48), .switchApp)
    XCTAssertEqual(remote.shortcut(for: 49), .spotlight)
    XCTAssertNil(remote.shortcut(for: 12))  // Q
    XCTAssertNil(remote.shortcut(for: 13))  // W

    let keepTab = ViewerShortcutRouting(target: .remote, sendTab: false, sendSpace: true)
    XCTAssertTrue(keepTab.requiresCapture)
    XCTAssertNil(keepTab.shortcut(for: 48))
    XCTAssertEqual(keepTab.shortcut(for: 49), .spotlight)
    let keepSpace = ViewerShortcutRouting(target: .remote, sendTab: true, sendSpace: false)
    XCTAssertTrue(keepSpace.requiresCapture)
    XCTAssertEqual(keepSpace.shortcut(for: 48), .switchApp)
    XCTAssertNil(keepSpace.shortcut(for: 49))

    let keepBoth = ViewerShortcutRouting(target: .remote, sendTab: false, sendSpace: false)
    XCTAssertFalse(keepBoth.requiresCapture)
  }

  func testViewOnlyBlocksInputAndSuspendingReleasesHeldShortcut() async throws {
    let wire = Wire()
    let input = viewer(wire, control: false)
    input.present()
    input.key(65, down: true)
    input.pointer(x: 10, y: 20, buttons: 1, move: false)
    input.scroll(x: 10, y: 20, dx: 1, dy: 5)
    input.acknowledge()
    input.control(true)
    let routing = ViewerShortcutRouting(target: .remote, sendTab: true, sendSpace: true)
    let tab = try XCTUnwrap(routing.shortcut(for: 48))
    input.key(0xffeb, down: true)
    input.key(tab.rawValue, down: true)
    await input.flush()
    input.release()
    await input.flush()
    let result = await wire.output
    XCTAssertEqual(
      result,
      [
        Data([0]),
        Data([2, 1, 0, 0, 255, 235]), Data([2, 1, 0, 0, 255, 9]),
        Data([2, 0, 0, 0, 255, 9, 2, 0, 0, 0, 255, 235]),
      ])
  }

  func testFocusLossReleasesDraggingAndHeldKeysAndDropsUnsentGestures() async {
    let wire = Wire()
    let input = viewer(wire)
    input.present()
    input.key(0xffeb, down: true)
    input.pointer(x: 2, y: 3, buttons: 1, move: false)
    input.pointer(x: 3, y: 4, buttons: 1, move: true)
    input.pointer(x: 4, y: 5, buttons: 1, move: true)
    await input.flush()
    input.key(0x20, down: true)
    input.acknowledge()
    input.control(false)
    input.control(true)
    await input.flush()
    let result = await wire.output
    XCTAssertEqual(
      result,
      [
        Data([2, 1, 0, 0, 255, 235]), Data([3, 1, 0, 2, 0, 3]), Data([3, 1, 0, 4, 0, 5]),
        Data([0]), Data([3, 0, 0, 4, 0, 5, 2, 0, 0, 0, 255, 235]),
      ])
  }

  func testMonitorChangeRequiresMatchingEpochAndFirstPictureBeforeInput() async throws {
    func catalog(_ epoch: UInt8, _ selection: UInt8, _ active: UInt8) throws -> ComputerDisplays {
      try ComputerDisplays(
        Data([
          0, 0, 0, epoch, 0, 0, 0, selection, 0, 0, 0, active, 5, 0, 2, 208,
          0, 0, 0, 1, 5, 0, 2, 208, 1, 0, 0, 0, 2, 5, 0, 2, 208, 0,
        ]))
    }
    let wire = Wire()
    let input = viewer(wire)
    _ = try input.configure(catalog(1, 0, 1))
    input.present()
    input.key(0xffeb, down: true)
    await input.flush()
    input.select(2)
    // Losing keyboard focus must not reorder the release past SELECT.
    input.release()
    input.present()
    XCTAssertFalse(input.controlling)
    input.key(0x20, down: true)
    _ = try input.configure(catalog(1, 0, 1))
    XCTAssertTrue(input.selecting)
    _ = try input.configure(catalog(2, 1, 2))
    XCTAssertFalse(input.controlling)
    input.present()
    XCTAssertTrue(input.controlling)
    XCTAssertThrowsError(try input.configure(catalog(2, 1, 1)))
    XCTAssertThrowsError(try input.configure(catalog(3, 1, 3)))
    await input.flush()
    let result = await wire.output
    XCTAssertEqual(
      result,
      [
        Data([6, 0, 0, 0, 1]), Data([2, 1, 0, 0, 255, 235]), Data([2, 0, 0, 0, 255, 235]),
        Data([4, 0, 0, 0, 2]), Data([6, 0, 0, 0, 2]),
      ])
  }
}
