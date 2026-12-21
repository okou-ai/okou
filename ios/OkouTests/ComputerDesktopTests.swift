import Foundation
import XCTest

@testable import Okou

/// Exact-length reads and observable bytes at the remote endpoint.
private actor DesktopPeer {
  private var input: Data
  private(set) var received = Data()

  init(_ input: Data = Data()) { self.input = input }

  nonisolated var channel: ComputerChannel {
    ComputerChannel(
      read: { try await self.read($0) },
      write: { await self.receive($0) })
  }

  private func read(_ size: Int) throws -> Data {
    guard input.count >= size else { throw ComputerConnectionFailure.disconnected }
    defer { input.removeFirst(size) }
    return Data(input.prefix(size))
  }

  func receive(_ bytes: Data) {
    received.append(bytes)
  }
}

@MainActor
final class ComputerDesktopTests: XCTestCase {
  private let host = UUID()
  private let endpoint = String(repeating: "a", count: 64)

  private func offer(for id: UUID) throws -> ComputerOffer {
    let json = """
      {"service":"control","ticket":"control-ticket","target":{"nodeId":"\(host)",
        "endpointId":"\(endpoint)","relayUrls":["https://relay.invalid/"],"directAddrs":[]}}
      """
    return try ComputerOffer.parse(Data(json.utf8), host: id)
  }

  private func response(_ json: String) -> Data {
    withUnsafeBytes(of: UInt32(json.utf8.count).bigEndian) { Data($0) } + Data(json.utf8)
  }

  func testOnlyTheSelectedHostAndEndpointCanRequestAStreamGrant() async throws {
    XCTAssertThrowsError(try offer(for: UUID()))
    let connection = try offer(for: host)
    let id = UUID()
    for peer in [String(repeating: "b", count: 64), endpoint] {
      let message = response(
        """
        {"type":"welcome","version":3,"nodeId":"\(host)","endpointId":"\(peer)",
        "kind":"desktop","services":["svc:control"],"sessionId":"\(id)","streamGrants":true}
        """)
      let channel = DesktopPeer(message).channel
      do {
        let welcome = try await channel.hello(connection, version: "1.0")
        XCTAssertEqual(peer, endpoint)
        XCTAssertEqual(welcome.sessionId, id)
      } catch ComputerConnectionFailure.denied {
        XCTAssertNotEqual(peer, endpoint)
      }
    }
  }

  func testRequiresPerStreamAuthorizationFromTheHost() async throws {
    let message = response(
      """
      {"type":"welcome","version":3,"nodeId":"\(host)","endpointId":"\(endpoint)",
      "kind":"desktop","services":["svc:control"],"sessionId":"\(UUID())","streamGrants":false}
      """)
    let channel = DesktopPeer(message).channel
    do {
      _ = try await channel.hello(offer(for: host), version: "1.0")
      XCTFail("A host without stream grants must not open a desktop")
    } catch ComputerConnectionFailure.unsupported {}
  }

  func testTerminalGrantOpensOnlyTheTerminalAndLeavesTheFirstMessageIntact() async throws {
    let first = #"{"type":"list","ids":[]}"#
    let peer = DesktopPeer(response(#"{"type":"opened"}"#) + response(first))
    let channel = peer.channel
    try await channel.open(
      Data("{\"id\":\"\(UUID())\",\"ticket\":\"terminal-only\"}".utf8), operation: .terminal,
      displaySwitch: true)
    let message = try await channel.message()
    XCTAssertEqual(message, Data(first.utf8))
    let sent = await peer.received
    let json = try JSONSerialization.jsonObject(with: sent.dropFirst(4))
    let request = try XCTUnwrap(json as? [String: Any])
    XCTAssertEqual(request["operation"] as? String, "terminal")
    XCTAssertEqual(request["target"] as? String, "svc:control")
    XCTAssertEqual(request["authorization"] as? [String: String], ["ticket": "terminal-only"])
  }

  func testOpensOnlyDesktopAndNegotiatesReliableHEVC() async throws {
    let opened = response(#"{"type":"opened"}"#)
    let peer = DesktopPeer(opened + Data("OKS2".utf8) + Data([7, 128, 4, 56, 2, 0]))
    let channel = peer.channel
    try await channel.open(
      Data("{\"id\":\"\(UUID())\",\"ticket\":\"one-use\"}".utf8), operation: .desktop)
    let format = try await channel.negotiate(pixelScroll: true)
    XCTAssertEqual(format.width, 1920)
    XCTAssertEqual(format.height, 1080)
    XCTAssertEqual(format.codec, 2)
    let sent = await peer.received
    let length = sent.prefix(4).reduce(0) { $0 << 8 | Int($1) }
    let json = try JSONSerialization.jsonObject(with: sent.dropFirst(4).prefix(length))
    let request = try XCTUnwrap(json as? [String: Any])
    XCTAssertEqual(request["operation"] as? String, "desktop")
    XCTAssertEqual(request["target"] as? String, "svc:control")
    XCTAssertEqual(request["authorization"] as? [String: String], ["ticket": "one-use"])
    XCTAssertEqual(Data(sent.dropFirst(4 + length)), Data([11, 0, 0, 0, 0]))
  }

  private func displays(epoch: UInt8, selection: UInt8, active: UInt8) -> Data {
    let size: [UInt8] = active == 0 ? [0, 0, 0, 0] : [1, 64, 0, 180]
    let primary: [UInt8] = [0, 0, 0, 1, 1, 64, 0, 180, 1]
    let secondary: [UInt8] = [0, 0, 0, 2, 0, 180, 1, 64, 0]
    let header: [UInt8] = [0, 0, 0, epoch, 0, 0, 0, selection, 0, 0, 0, active]
    return Data(header + size + primary + (active == 0 ? [] : secondary))
  }

  func testNegotiatedDisplayPacketsAreBoundedAndNeverConsumeFrameCredits() async throws {
    let catalog = displays(epoch: 1, selection: 0, active: 1)
    let packet = Data([4, 0, 0, 0, UInt8(catalog.count)]) + catalog
    let peer = DesktopPeer(response(#"{"type":"opened"}"#) + Data("OKS2".utf8) + packet)
    let channel = peer.channel
    try await channel.open(
      Data("{\"id\":\"\(UUID())\",\"ticket\":\"one-use\"}".utf8), operation: .desktop,
      displaySwitch: true)
    let sent = await peer.received
    XCTAssertEqual(sent.last, 0x2b)
    let parsed = try await channel.receivePicture(
      first: true, displaySwitch: true,
      display: { _, _ in XCTFail("Unexpected frame") },
      acknowledge: { XCTFail("Unexpected picture acknowledgement") })
    XCTAssertEqual(parsed?.current?.id, 1)
    XCTAssertEqual(parsed?.displays.count, 2)
    XCTAssertThrowsError(try ComputerDisplays(displays(epoch: 2, selection: 0, active: 3)))
    XCTAssertThrowsError(try ComputerDisplays(catalog.dropLast()))
    do {
      try await DesktopPeer(packet).channel.receivePicture(
        first: true, display: { _, _ in }, acknowledge: {})
      XCTFail("A legacy connection must reject display packets")
    } catch ComputerConnectionFailure.invalidVideo {}
  }

  func testSwitchingFlushesInputAndWaitsForTheLastChoiceAfterUnplug() async throws {
    let peer = DesktopPeer()
    let desktop = input(peer)
    let initial = try ComputerDisplays(displays(epoch: 1, selection: 0, active: 1))
    XCTAssertEqual(try desktop.configure(initial), .start)
    XCTAssertTrue(desktop.present(control: true))
    XCTAssertEqual(try desktop.configure(initial), .unchanged)
    XCTAssertTrue(desktop.controlling)
    desktop.key("Enter")
    XCTAssertTrue(desktop.select(2))
    XCTAssertEqual(desktop.selected?.id, 2)
    XCTAssertFalse(desktop.select(2))
    XCTAssertTrue(desktop.select(1))
    XCTAssertEqual(
      try desktop.configure(ComputerDisplays(displays(epoch: 2, selection: 1, active: 2))),
      .unchanged)
    XCTAssertEqual(desktop.selected?.id, 1)
    XCTAssertFalse(desktop.present(control: true))
    let paused = try ComputerDisplays(displays(epoch: 3, selection: 2, active: 0))
    XCTAssertTrue(paused.showChoices)
    XCTAssertEqual(try desktop.configure(paused), .paused)
    XCTAssertNil(desktop.selected)
    XCTAssertFalse(desktop.present(control: true))
    XCTAssertFalse(desktop.select(2))
    XCTAssertTrue(desktop.select(1))
    XCTAssertEqual(desktop.selected?.id, 1)
    XCTAssertEqual(
      try desktop.configure(ComputerDisplays(displays(epoch: 4, selection: 3, active: 1))), .start)
    XCTAssertFalse(desktop.hasVideo)
    desktop.control(true)
    XCTAssertFalse(desktop.controlling)
    desktop.click(secondary: false)
    XCTAssertTrue(desktop.present(control: false))
    XCTAssertTrue(desktop.hasVideo)
    XCTAssertFalse(desktop.controlling)
    desktop.control(true)
    desktop.move(to: CGPoint(x: 1, y: 1))
    await desktop.flush()
    let received = await peer.received
    XCTAssertEqual(
      received,
      Data([
        6, 0, 0, 0, 1, 4, 0, 0, 0, 2, 4, 0, 0, 0, 1, 4, 0, 0, 0, 1, 6, 0, 0, 0, 4,
        3, 0, 1, 63, 0, 179
      ]))
  }

  func testProbeIsAcknowledgedBeforeDisplayAndOnlyDecodedPicturesAreAcknowledged() async throws {
    let probe = Data(repeating: 0, count: 5)
    let packets = Data([1, 0, 0, 0, 1, 42, 2, 0, 0, 0, 1, 43])
    let peer = DesktopPeer(probe + packets)
    let channel = peer.channel
    try await channel.receivePicture(
      first: true,
      display: { bytes, key in
        let received = await peer.received
        XCTAssertEqual(received, Data([0]))
        XCTAssertTrue(key)
        XCTAssertEqual(bytes, Data([42]))
      },
      acknowledge: { try await channel.write(Data([0])) })
    do {
      try await channel.receivePicture(
        first: false,
        display: { _, _ in throw ComputerConnectionFailure.invalidVideo },
        acknowledge: { try await channel.write(Data([0])) })
      XCTFail("Decoding failure must terminate the stream")
    } catch ComputerConnectionFailure.invalidVideo {}
    let received = await peer.received
    XCTAssertEqual(received, Data([0, 0]))
  }

  func testRefusesOversizeVideoAndDeltaBeforeFirstKeyFrame() async throws {
    for header in [Data([1, 1, 0, 0, 1]), Data([2, 0, 0, 0, 1])] {
      let peer = DesktopPeer(header)
      do {
        try await peer.channel.receivePicture(
          first: true,
          display: { _, _ in XCTFail("Invalid packet reached the decoder") },
          acknowledge: { XCTFail("Invalid packet was acknowledged") })
        XCTFail("Invalid header must fail before reading the payload")
      } catch ComputerConnectionFailure.invalidVideo {}
    }
  }

  private func input(_ peer: DesktopPeer, watching: Bool = false, pixelScroll: Bool = true)
    -> ComputerDesktopInput
  {
    ComputerDesktopInput(
      format: DesktopFormat(width: 1920, height: 1080, codec: 2, pixelScroll: pixelScroll),
      watching: watching, write: peer.channel.write, disconnected: { XCTFail("Unexpected close") })
  }

  func testDirectTouchUsesTheVisiblePictureAndClampsOnlyDuringDrags() async {
    let anchor = CGPoint(x: 0.25, y: 0.75)
    let portrait = CGRect(x: 0, y: 140, width: 320, height: 180)
    let landscape = CGRect(x: 80, y: 0, width: 640, height: 360)
    for fitted in [portrait, landscape] {
      let fit = DesktopGeometry(fitted: fitted, scale: 1, anchor: anchor)
      XCTAssertNil(fit.point(.zero))
      let focus = CGPoint(
        x: fitted.minX + fitted.width / 4, y: fitted.minY + fitted.height * 3 / 4)
      let zoom = DesktopGeometry(fitted: fitted, scale: 2, anchor: anchor)
      XCTAssertEqual(fit.point(focus), anchor)
      XCTAssertEqual(zoom.point(focus), anchor)
      XCTAssertEqual(
        zoom.point(CGPoint(x: fitted.midX, y: fitted.midY)), CGPoint(x: 0.375, y: 0.625))
      let outside = CGPoint(x: zoom.video.minX - 1, y: zoom.video.maxY + 1)
      XCTAssertNil(zoom.point(outside))
      XCTAssertEqual(zoom.point(outside, clamp: true), CGPoint(x: 0, y: 1))
    }
  }

  func testKeyboardPreservesTouchMappingUntilItWouldCoverTheDesktop() {
    let display = CGSize(width: 320, height: 180)
    let bounds = CGRect(x: 0, y: 0, width: 320, height: 460)
    let center = CGPoint(x: 0.5, y: 0.5)
    func desktop(visibleHeight: CGFloat) -> DesktopGeometry {
      let visible = CGRect(x: 0, y: 0, width: bounds.width, height: visibleHeight)
      return DesktopGeometry(
        fitted: DesktopGeometry.fit(display, in: bounds, visible: visible),
        scale: 1, anchor: center)
    }

    let original = CGPoint(x: 160, y: 230)
    XCTAssertEqual(desktop(visibleHeight: 460).point(original), center)
    XCTAssertEqual(desktop(visibleHeight: 340).point(original), center)
    let shifted = desktop(visibleHeight: 210)
    XCTAssertEqual(shifted.point(CGPoint(x: 160, y: 120)), center)
    XCTAssertNil(shifted.point(original))
    let reduced = desktop(visibleHeight: 135)
    XCTAssertEqual(reduced.point(CGPoint(x: 160, y: 67.5)), center)
    XCTAssertNil(reduced.point(CGPoint(x: 30, y: 60)))
  }

  func testScrollUsesNegotiatedPixelOrWheelEvents() async {
    let mac = DesktopPeer()
    let linux = DesktopPeer()
    let precise = input(mac)
    let wheel = input(linux, pixelScroll: false)
    defer {
      precise.close()
      wheel.close()
    }
    precise.scroll(CGSize(width: -1.5, height: 1))
    precise.scroll(CGSize(width: -0.5, height: 2))
    wheel.scroll(CGSize(width: 0, height: -2))
    await precise.flush()
    await wheel.flush()
    let pixels = await mac.received
    let buttons = await linux.received
    XCTAssertEqual(pixels, Data([5, 3, 192, 2, 28, 255, 254, 0, 3]))
    XCTAssertEqual(buttons, Data([3, 8, 3, 192, 2, 28, 3, 0, 3, 192, 2, 28]))
  }

  func testKeyboardAndAccessoryStopSendingWhenTheReceiverIsRemoved() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    let keys = ComputerKeyInput { action, value in
      switch action {
      case "text": desktop.text(value)
      case "key": desktop.key(value)
      default: XCTFail("Unexpected keyboard action")
      }
    }
    let receiver = ComputerKeyboard.Receiver(keys: keys, close: {})
    receiver.insertText("a")
    keys.shortcut("ArrowLeft")
    receiver.deleteBackward()
    ComputerKeyboard.dismantleUIView(receiver, coordinator: ())
    receiver.insertText("late")
    keys.shortcut("Tab")
    await desktop.flush()
    let bytes = await peer.received
    XCTAssertEqual(
      bytes,
      Data([
        2, 1, 0, 0, 0, 97, 2, 0, 0, 0, 0, 97,
        2, 1, 0, 0, 255, 81, 2, 0, 0, 0, 255, 81,
        2, 1, 0, 0, 255, 8, 2, 0, 0, 0, 255, 8
      ]))
  }

  func testWatchReleasesDragAndDiscardsPendingInputAcrossControlPeriods() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    desktop.beginDrag(at: .zero)
    await desktop.flush()
    desktop.text("discard")
    desktop.acknowledge()
    desktop.control(false)
    desktop.click(secondary: true)
    desktop.text("also discard")
    desktop.control(true)
    desktop.key("Tab")
    await desktop.flush()
    let bytes = await peer.received
    XCTAssertEqual(
      bytes,
      Data([
        3, 0, 0, 0, 0, 0, 3, 1, 0, 0, 0, 0,
        0, 3, 0, 0, 0, 0, 0,
        2, 1, 0, 0, 255, 9, 2, 0, 0, 0, 255, 9
      ]))
  }

  func testRestoredViewerRequiresControlBeforeSendingUnicodeAndPointerInput() async {
    let peer = DesktopPeer()
    let desktop = input(peer, watching: true)
    defer { desktop.close() }
    desktop.click(secondary: false)
    desktop.text("ignored")
    desktop.control(true)
    desktop.move(to: .zero)
    desktop.move(to: CGPoint(x: 1, y: 1))
    desktop.click(secondary: true)
    desktop.text("中")
    await desktop.flush()
    let bytes = await peer.received
    XCTAssertEqual(
      bytes,
      Data([
        3, 0, 7, 127, 4, 55,
        3, 4, 7, 127, 4, 55, 3, 0, 7, 127, 4, 55,
        2, 1, 1, 0, 78, 45, 2, 0, 1, 0, 78, 45
      ]))
  }
}
