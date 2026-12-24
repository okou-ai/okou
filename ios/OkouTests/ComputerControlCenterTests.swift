import Foundation
import XCTest

@testable import Okou

@MainActor
final class ComputerControlCenterTests: XCTestCase {
  private var opened: Data {
    let json = Data(#"{"type":"opened"}"#.utf8)
    return Data([0, 0, 0, UInt8(json.count)]) + json
  }

  func testQualityNegotiationAndCatalogAgreeOnMaximumCaptureSize() async throws {
    let grant = UUID()
    let ticket = Data(#"{"id":"\#(grant)","ticket":"desktop"}"#.utf8)
    for (quality, flag) in [(DesktopQuality.fullHD, 0x2b), (.quadHD, 0x33), (.ultraHD, 0x3b)] {
      let peer = DesktopPeer(opened + Data("OKS2".utf8))
      let id = try await peer.channel.open(
        ticket, operation: .desktop, displaySwitch: true, quality: quality)
      XCTAssertEqual(id, grant)
      let sent = await peer.received
      XCTAssertEqual(sent.last, UInt8(flag))
    }
    let catalog = Data([
      0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 15, 0, 8, 112,
      0, 0, 0, 1, 15, 0, 8, 112, 1
    ])
    XCTAssertThrowsError(try ComputerDisplays(catalog))
    XCTAssertThrowsError(try ComputerDisplays(catalog, quality: .quadHD))
    let displays = try ComputerDisplays(catalog, quality: .ultraHD)
    XCTAssertEqual(displays.width, 3840)
    XCTAssertEqual(displays.height, 2160)
    XCTAssertFalse(DesktopQuality.ultraHD.accepts(width: 3841, height: 2160))
  }

  private func desktopInput(_ peer: DesktopPeer) -> ComputerDesktopInput {
    ComputerDesktopInput(
      format: DesktopFormat(width: 1920, height: 1080, codec: 2, pixelScroll: true),
      watching: false, write: peer.channel.write, disconnected: { XCTFail("Unexpected close") })
  }

  func testWindowActionsReleasePriorModifiersAndSendCompleteMacShortcuts() async {
    let peer = DesktopPeer()
    let desktop = desktopInput(peer)
    defer { desktop.close() }
    XCTAssertTrue(desktop.present(control: true))
    desktop.lock(.command)
    desktop.key("Tab")
    await desktop.flush()
    desktop.tap(.shift)
    desktop.windowAction(.allWindows)
    desktop.windowAction(.showDesktop)
    desktop.key("Escape")
    await desktop.flush()

    func edge(_ symbol: UInt16, down: Bool) -> Data {
      Data([2, down ? 1 : 0, 0, 0, UInt8(symbol >> 8), UInt8(symbol & 255)])
    }
    func stroke(_ key: UInt16) -> Data {
      edge(key, down: true) + edge(key, down: false)
    }
    func chord(_ modifier: UInt16, _ key: UInt16) -> Data {
      edge(modifier, down: true) + stroke(key) + edge(modifier, down: false)
    }

    let sent = await peer.received
    let commandTab = chord(0xffeb, 0xff09)
    let controlUp = chord(0xffe3, 0xff52)
    let fnF11 = chord(0xfe11, 0xffc8)
    XCTAssertEqual(sent, commandTab + controlUp + fnF11 + stroke(0xff1b))
  }

  func testWindowActionsRequireVideoAndUninterruptedControlOutsideDrags() async {
    let peer = DesktopPeer()
    let desktop = desktopInput(peer)
    defer { desktop.close() }
    desktop.windowAction(.allWindows)
    XCTAssertTrue(desktop.present(control: true))
    desktop.beginDrag(at: .zero)
    desktop.windowAction(.showDesktop)
    desktop.endDrag()
    await desktop.flush()

    desktop.windowAction(.allWindows)
    desktop.control(false)
    desktop.windowAction(.showDesktop)
    desktop.control(true)
    await desktop.flush()
    let sent = await peer.received
    XCTAssertEqual(sent, Data([3, 0, 0, 0, 0, 0, 3, 1, 0, 0, 0, 0, 3, 0, 0, 0, 0, 0]))
  }

  func testMapCentersAndClampsTheVisibleRegionWithoutChangingScale() {
    let bounds = CGRect(x: 0, y: 0, width: 400, height: 200)
    let picture = DesktopGeometry(fitted: bounds, scale: 2, anchor: .zero)
    XCTAssertEqual(picture.visibleRegion(in: bounds), CGRect(x: 0, y: 0, width: 0.5, height: 0.5))
    let moved = picture.centered(on: CGPoint(x: 1, y: 0.5), in: bounds)
    XCTAssertEqual(moved.scale, 2)
    XCTAssertEqual(
      moved.visibleRegion(in: bounds), CGRect(x: 0.5, y: 0.25, width: 0.5, height: 0.5))
    XCTAssertEqual(moved.centered(on: .zero, in: bounds).anchor, .zero)
    let portrait = CGRect(x: 0, y: 0, width: 400, height: 800)
    let letterboxed = DesktopGeometry(
      fitted: bounds.offsetBy(dx: 0, dy: 300), scale: 2, anchor: .zero)
    let region = letterboxed.centered(on: CGPoint(x: 1, y: 1), in: portrait).visibleRegion(
      in: portrait)
    XCTAssertEqual(region, CGRect(x: 0.5, y: 0, width: 0.5, height: 1))
  }

  func testClipboardBindsToDesktopAndRejectsOversizedOrUnexpectedPackets() async throws {
    let id = UUID()
    let peer = DesktopPeer(opened)
    try await peer.channel.openClipboard(desktop: id)
    let sent = await peer.received
    let request = try XCTUnwrap(
      JSONSerialization.jsonObject(with: sent.dropFirst(4)) as? [String: Any])
    XCTAssertEqual(request["operation"] as? String, "desktop")
    XCTAssertEqual(
      request["authorization"] as? [String: String], ["desktop": id.uuidString.lowercased()])
    for header in [
      Data([1, 0, 16, 0, 1]), Data([2, 1, 0, 0, 1]), Data([2, 0, 0, 0, 7]),
      Data([6, 0, 0, 0, 0]), Data([13, 0, 0, 0, 0])
    ] {
      do {
        _ = try await DesktopPeer(header).channel.clipboardMessage()
        XCTFail("Unbounded or unknown clipboard packet")
      } catch ComputerConnectionFailure.unsupported {}
    }
    XCTAssertNil(ComputerClipboard.Item(text: String(repeating: "é", count: 524_289)))
    XCTAssertNil(ComputerClipboard.Item(png: Data("not png".utf8)))
  }

  func testClipboardSuspensionAndCloseDiscardContentWithoutReplaying() throws {
    let clipboard = ComputerClipboard { throw CancellationError() }
    try clipboard.receive(9, Data())
    XCTAssertTrue(clipboard.ready)
    try clipboard.receive(1, Data("hello".utf8))
    XCTAssertEqual(clipboard.remote, .text("hello"))
    try clipboard.receive(10, Data())
    XCTAssertFalse(clipboard.ready)
    XCTAssertNil(clipboard.remote)
    try clipboard.receive(7, Data())
    try clipboard.receive(11, Data())
    XCTAssertTrue(clipboard.ready)
    XCTAssertNil(clipboard.remote)
    XCTAssertThrowsError(try clipboard.receive(1, Data([0xff])))
    try clipboard.receive(1, Data("again".utf8))
    clipboard.close()
    XCTAssertNil(clipboard.remote)
    XCTAssertFalse(clipboard.ready)
  }

  func testResourceSubscriptionUsesOnlyResourcesAndParsesFragmentedEvents() async throws {
    let peer = DesktopPeer(opened)
    try await peer.channel.openResources()
    let sent = await peer.received
    let size = sent.prefix(4).reduce(0) { $0 << 8 | Int($1) }
    let message = sent.dropFirst(4).prefix(size)
    let request = try JSONDecoder().decode([String: String].self, from: message)
    XCTAssertEqual(request, ["target": "svc:control", "operation": "resources"])
    let http = try XCTUnwrap(String(bytes: sent.dropFirst(size + 4), encoding: .utf8))
    XCTAssertTrue(http.hasPrefix("GET /v1/resources HTTP/1.1\r\n"))
    XCTAssertTrue(http.hasSuffix("Accept: text/event-stream\r\n\r\n"))

    var parser = ResourceStream()
    let data = Data(
      """
      HTTP/1.1 200 OK\r
      Content-Type: text/event-stream\r
      \r
      data: {"os":"macOS","host":"主机","cores":8,"load":1,"cpuIdle":78,"memoryAvailable":20,"memoryTotal":80,"tx":12,"rx":34}

      : keepalive

      """.utf8)
    let result = try data.flatMap { try parser.consume(Data([$0])) }
    XCTAssertEqual(result.count, 2)
    let first = try XCTUnwrap(result.first)
    XCTAssertEqual(first.cpu, 22)
    XCTAssertEqual(first.memory?.percent, 75)
    XCTAssertNil(first.disk)
    var traffic = ComputerTraffic()
    let now = ContinuousClock.now
    for i in 0...32 { traffic.append(first, at: now.advanced(by: .seconds(i))) }
    XCTAssertEqual(traffic.points.count, 30)
    XCTAssertEqual(traffic.points.first?.time, now.advanced(by: .seconds(3)))
    XCTAssertEqual(traffic.points.last?.download, 34)
    XCTAssertEqual(traffic.points.last?.upload, 12)
  }

  func testResourceStreamFailsClosedOnPolicyDenialAndMalformedEvents() {
    var parser = ResourceStream()
    XCTAssertThrowsError(try parser.consume(Data("HTTP/1.1 403 Forbidden\r\n\r\n".utf8))) {
      XCTAssertEqual($0 as? ComputerConnectionFailure, .denied)
    }
    var malformed = ResourceStream()
    XCTAssertThrowsError(try malformed.consume(Data("HTTP/1.1 200 OK\r\n\r\ndata: {}\n".utf8)))
    var large = ResourceStream()
    XCTAssertThrowsError(try large.consume(Data(repeating: 1, count: 65_536)))
  }
}
