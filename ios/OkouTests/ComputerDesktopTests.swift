import AVFoundation
import Foundation
import UIKit
import XCTest

@testable import Okou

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

  func testFolderIndexUsesOnlyTheFileStreamAndQuotesTheWholeQuery() async throws {
    let peer = DesktopPeer(response(#"{"type":"opened"}"#))
    let entries = try await ComputerFileSearch.search(
      peer.channel, root: "/my work", query: "A+B&x"
    ) {
      let body = """
        {"items":[{"path":"docs","kind":"directory"},{"path":"docs/A+B&x","kind":"file"}],"truncated":false}
        """
      return Data("HTTP/1.1 200 OK\r\ncontent-length: \(body.utf8.count)\r\n\r\n\(body)".utf8)
    }
    let sent = await peer.received
    let length = sent.prefix(4).reduce(0) { $0 << 8 | Int($1) }
    let header = try JSONDecoder().decode(
      [String: String].self, from: sent.dropFirst(4).prefix(length))
    XCTAssertEqual(header, ["target": "svc:control", "operation": "fs"])
    let request = try XCTUnwrap(String(bytes: sent.dropFirst(4 + length), encoding: .utf8))
    XCTAssertTrue(
      request.hasPrefix("GET /v1/fs/search?workspace=/my%20work&q=A%2BB%26x&limit=8 HTTP/1.1\r\n"))
    XCTAssertEqual(entries.map(\.path), ["docs", "docs/A+B&x"])
    XCTAssertEqual(entries.map(\.kind), [.directory, .file])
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

  func testRepeatedPinchesAndPanningMapBackToTheSameDesktopPoint() throws {
    let fitted = CGRect(x: 0, y: 50, width: 320, height: 180)
    let zoom = DesktopGeometry(fitted: fitted, scale: 2, anchor: CGPoint(x: 0.5, y: 0.5))
    let start = CGPoint(x: 80, y: 185)
    let target = try XCTUnwrap(zoom.point(start))
    let pinch = zoom.placing(target, at: start, magnification: 3)
    XCTAssertEqual(pinch.point(start), target)
    XCTAssertEqual(pinch.point(CGPoint(x: 240, y: 185)), CGPoint(x: 0.5, y: 0.625))

    let end = CGPoint(x: 240, y: 95)
    let pan = pinch.placing(target, at: end, magnification: 1)
    XCTAssertEqual(pan.point(end), target)
    let edge = pan.placing(target, at: CGPoint(x: 1000, y: 1000), magnification: 1)
    XCTAssertEqual(edge.point(fitted.origin), .zero)
    let fit = edge.placing(target, at: end, magnification: 0.1)
    XCTAssertEqual(fit.point(end), CGPoint(x: 0.75, y: 0.25))
  }

  func testTrackpadPreservesThePinchFocusUntilThePointerCrossesAnEdge() throws {
    let bounds = CGRect(x: 0, y: 0, width: 360, height: 225)
    let fit = DesktopGeometry(fitted: bounds, scale: 1, anchor: .zero)
    let focus = CGPoint(x: 270, y: 112)
    let target = try XCTUnwrap(fit.point(focus))
    let zoom = fit.placing(target, at: focus, magnification: 2)
    let small = CGPoint(x: 3, y: 0)
    let cursor = try XCTUnwrap(zoom.point(CGPoint(x: 93, y: 112)))
    let still = zoom.following(cursor, delta: small, in: bounds)
    XCTAssertEqual(still.point(focus), target)

    let edge = try XCTUnwrap(still.point(CGPoint(x: 370, y: 112)))
    let moved = still.following(edge, delta: CGPoint(x: 40, y: 0), in: bounds)
    XCTAssertTrue(bounds.contains(moved.location(of: edge)))
    XCTAssertEqual(try XCTUnwrap(moved.point(focus)).y, target.y, accuracy: 0.00001)
    XCTAssertGreaterThan(try XCTUnwrap(moved.point(focus)).x, target.x)
    XCTAssertTrue(bounds.contains(moved.location(of: moved.visiblePointer(.zero, in: bounds))))
  }

  func testDoubleTapReusesTheFirstPixelAndSecondaryTapTargetsItsOwnPoint() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    desktop.tap(at: .zero, secondary: false, repeated: false)
    await desktop.flush()
    let first = await peer.received
    let click = Data([3, 0, 0, 0, 0, 0, 3, 1, 0, 0, 0, 0, 3, 0, 0, 0, 0, 0])
    XCTAssertEqual(first, click)
    desktop.tap(at: CGPoint(x: 0.01, y: 0.02), secondary: false, repeated: true)
    desktop.tap(at: CGPoint(x: 0.5, y: 0.5), secondary: true, repeated: false)
    await desktop.flush()
    let bytes = await peer.received
    let middle = Data([3, 0, 3, 192, 2, 28])
    let right = Data([3, 4, 3, 192, 2, 28])
    XCTAssertEqual(bytes, click + click + middle + right + middle)
  }

  func testWatchSuppressesPointerEventsAndBreaksTheDoubleTapSequence() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    desktop.tap(at: .zero, secondary: false, repeated: false)
    await desktop.flush()
    desktop.control(false)
    desktop.tap(at: .zero, secondary: true, repeated: false)
    desktop.scroll(CGSize(width: 1, height: 2))
    desktop.control(true)
    desktop.tap(at: CGPoint(x: 0.5, y: 0.5), secondary: false, repeated: true)
    await desktop.flush()
    let bytes = await peer.received
    XCTAssertEqual(
      bytes,
      Data([
        3, 0, 0, 0, 0, 0, 3, 1, 0, 0, 0, 0, 3, 0, 0, 0, 0, 0,
        3, 0, 3, 192, 2, 28, 3, 1, 3, 192, 2, 28, 3, 0, 3, 192, 2, 28
      ]))
  }

  func testLandscapeCanvasResizesWithTheKeyboardWithoutNeedingAnotherFrameOrTouch() {
    let viewport = UIView(frame: CGRect(x: 0, y: 0, width: 800, height: 400))
    let canvas = DesktopCanvas(frame: viewport.bounds)
    viewport.addSubview(canvas)
    canvas.dimensions = CGSize(width: 1600, height: 800)
    canvas.layoutIfNeeded()
    let lowerTouch = CGPoint(x: 400, y: 300)
    let upperTouch = CGPoint(x: 400, y: 100)
    let lowerTarget = CGPoint(x: 0.5, y: 0.75)
    XCTAssertEqual(canvas.geometry.point(lowerTouch), lowerTarget)
    XCTAssertNotNil(canvas.video.hitTest(lowerTouch))

    canvas.frame.size.height = 200
    canvas.layoutIfNeeded()
    XCTAssertEqual(canvas.geometry.point(upperTouch), CGPoint(x: 0.5, y: 0.5))
    XCTAssertNotNil(canvas.video.hitTest(upperTouch))
    XCTAssertNil(canvas.geometry.point(lowerTouch))
    XCTAssertNil(canvas.video.hitTest(lowerTouch))
    let margin = CGPoint(x: 100, y: 100)
    XCTAssertNil(canvas.geometry.point(margin))
    XCTAssertNil(canvas.video.hitTest(margin))

    canvas.frame = viewport.bounds
    canvas.layoutIfNeeded()
    XCTAssertEqual(canvas.geometry.point(lowerTouch), lowerTarget)
    XCTAssertNotNil(canvas.video.hitTest(lowerTouch))
    canvas.frame = .zero
    canvas.layoutIfNeeded()
    XCTAssertNotNil(canvas.video.hitTest(lowerTouch), "PiP keeps the last usable picture")
  }

  func testKeyboardMapsDirectTouchesToTheDesktopCenteredInTheVisibleCanvas() {
    let viewport = UIView(frame: CGRect(x: 0, y: 0, width: 320, height: 460))
    let canvas = DesktopCanvas(frame: viewport.bounds)
    viewport.addSubview(canvas)
    canvas.dimensions = CGSize(width: 320, height: 180)
    let center = CGPoint(x: 0.5, y: 0.5)
    let original = CGPoint(x: 160, y: 230)
    XCTAssertEqual(canvas.geometry.point(original), center)

    // Recenter even when the keyboard would not cover the original picture.
    canvas.frame.size.height = 340
    XCTAssertEqual(canvas.geometry.point(CGPoint(x: 160, y: 170)), center)
    canvas.frame.size.height = 300
    XCTAssertEqual(canvas.geometry.point(CGPoint(x: 160, y: 150)), center)
    XCTAssertEqual(canvas.geometry.point(CGPoint(x: 0, y: 60)), .zero)
    XCTAssertNil(canvas.geometry.point(CGPoint(x: 160, y: 59)))
    XCTAssertNil(canvas.geometry.point(CGPoint(x: 160, y: 241)))

    canvas.frame.size.height = 210
    XCTAssertEqual(canvas.geometry.point(CGPoint(x: 160, y: 105)), center)
    XCTAssertNil(canvas.geometry.point(CGPoint(x: 160, y: 200)))
    XCTAssertNil(canvas.geometry.point(original))
    canvas.frame.size.height = 135
    XCTAssertEqual(canvas.geometry.point(CGPoint(x: 160, y: 67.5)), center)
    XCTAssertNil(canvas.geometry.point(CGPoint(x: 30, y: 60)))

    canvas.frame = viewport.bounds
    XCTAssertEqual(canvas.geometry.point(original), center)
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
    let keys = ComputerKeyInput(desktop: desktop, isMac: true) { true }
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
    XCTAssertFalse(desktop.dragging)
    XCTAssertTrue(desktop.feedbackModifiers.isEmpty)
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

extension ComputerDesktopTests {
  private func down(_ code: UInt16) -> Data {
    Data([2, 1, 0, 0, UInt8(code >> 8), UInt8(code & 255)])
  }

  private func up(_ code: UInt16) -> Data {
    Data([2, 0, 0, 0, UInt8(code >> 8), UInt8(code & 255)])
  }

  private func stroke(_ code: UInt16) -> Data { down(code) + up(code) }

  func testOneShotModifiersStackAndApplyOnlyToTheNextExplicitKey() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    desktop.tap(.command)
    desktop.key("l")
    desktop.key("Tab")
    desktop.tap(.command)
    desktop.tap(.shift)
    desktop.key("z")
    desktop.key("ArrowLeft")
    await desktop.flush()

    let address = down(0xffeb) + stroke(108) + up(0xffeb)
    let redo = down(0xffeb) + down(0xffe1) + stroke(90) + up(0xffe1) + up(0xffeb)
    let bytes = await peer.received
    XCTAssertEqual(bytes, address + stroke(0xff09) + redo + stroke(0xff51))
  }

  func testNativeKeystrokesCompleteShortcutsAndResumePlainTyping() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    let keys = ComputerKeyInput(desktop: desktop, isMac: true) { true }
    let receiver = ComputerKeyboard.Receiver(keys: keys, close: {})
    keys.tap(.command)
    receiver.insertText("L")
    receiver.insertText("a")
    keys.tap(.command)
    keys.tap(.shift)
    receiver.insertText("z")
    keys.tap(.option)
    receiver.deleteBackward()
    keys.tap(.command)
    receiver.insertText("ab")
    // UIKit can deliver software keyboard edits through the field alone.
    keys.tap(.control)
    receiver.text = "c"
    receiver.sendActions(for: .editingChanged)
    receiver.insertText("d")
    await desktop.flush()

    let address = down(0xffeb) + stroke(108) + up(0xffeb)
    let redo = down(0xffeb) + down(0xffe1) + stroke(90) + up(0xffe1) + up(0xffeb)
    let erase = down(0xffe9) + stroke(0xff08) + up(0xffe9)
    let interrupt = down(0xffe3) + stroke(99) + up(0xffe3)
    let bytes = await peer.received
    let typed = address + stroke(97) + redo + erase + stroke(97) + stroke(98)
    XCTAssertEqual(bytes, typed + interrupt + stroke(100))
  }

  func testNativeSymbolsUsePhysicalKeysWithoutLeakingOrUnlockingShift() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    let keys = ComputerKeyInput(desktop: desktop, isMac: true) { true }
    let receiver = ComputerKeyboard.Receiver(keys: keys, close: {})
    keys.lock(.command)
    receiver.insertText("+")
    receiver.insertText("1")
    keys.lock(.shift)
    receiver.insertText("?")
    keys.tap(.command)
    receiver.insertText("1")
    keys.release()
    await desktop.flush()

    let zoom = down(0xffeb) + down(0xffe1) + stroke(61) + up(0xffe1)
    let help = down(0xffe1) + stroke(47) + up(0xffeb)
    let bytes = await peer.received
    XCTAssertEqual(bytes, zoom + stroke(49) + help + stroke(33) + up(0xffe1))
  }

  func testNativeCompositionAndSingleLetterPasteStayLiteralWithModifiers() async throws {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    let keys = ComputerKeyInput(desktop: desktop, isMac: true) { true }
    let receiver = ComputerKeyboard.Receiver(keys: keys, close: {})
    let host = UIViewController()
    let window = try await mountNativeHost(host)
    defer { unmount(window) }
    host.view.addSubview(receiver)

    keys.tap(.command)
    receiver.setMarkedText("zhong", selectedRange: NSRange(location: 5, length: 0))
    receiver.setMarkedText("中", selectedRange: NSRange(location: 1, length: 0))
    await desktop.flush()
    let pending = await peer.received
    XCTAssertTrue(pending.isEmpty)
    receiver.unmarkText()
    keys.tap(.command)
    receiver.setMarkedText("a", selectedRange: NSRange(location: 1, length: 0))
    receiver.unmarkText()
    keys.lock(.command)
    keys.shortcut("Tab")
    receiver.paste(itemProviders: [NSItemProvider(object: "v" as NSString)])
    try await waitForBusinessResult { desktop.modifiers.isEmpty }
    await desktop.flush()

    let chinese = Data([2, 1, 1, 0, 78, 45, 2, 0, 1, 0, 78, 45])
    let tab = down(0xffeb) + stroke(0xff09) + up(0xffeb)
    let bytes = await peer.received
    XCTAssertEqual(bytes, chinese + stroke(97) + tab + stroke(118))
  }

  func testDoubleTapHoldsCommandAcrossTabsAndReleasesOnlyShiftAfterReverseTab() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    let start = ContinuousClock.now
    desktop.tap(.command, at: start)
    desktop.tap(.command, at: start + .milliseconds(180))
    desktop.key("Tab")
    desktop.key("Tab")
    desktop.tap(.shift)
    desktop.key("Tab")
    desktop.tap(.command)
    desktop.key("Tab")
    await desktop.flush()

    let tab = stroke(0xff09)
    let reverse = down(0xffe1) + tab + up(0xffe1)
    let bytes = await peer.received
    XCTAssertEqual(bytes, down(0xffeb) + tab + tab + reverse + up(0xffeb) + tab)
  }

  func testOnlyClickConsumesAOneShotModifierWhilePointingOrScrolling() async {
    let peer = DesktopPeer()
    let desktop = input(peer, pixelScroll: false)
    defer { desktop.close() }
    desktop.tap(.command)
    desktop.move(to: .zero)
    desktop.scroll(CGSize(width: 0, height: -1))
    desktop.click(secondary: false)
    desktop.click(secondary: false)
    await desktop.flush()

    let move = Data([3, 0, 0, 0, 0, 0])
    let scroll = Data([3, 8, 0, 0, 0, 0]) + move
    let click = Data([3, 1, 0, 0, 0, 0]) + move
    let bytes = await peer.received
    XCTAssertEqual(bytes, move + scroll + down(0xffeb) + click + up(0xffeb) + click)
  }

  func testHoldingShiftWhilePointingAndClickingDoesNotArmTheNextClick() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    let keys = ComputerKeyInput(desktop: desktop, isMac: true) { true }
    keys.press(.shift)
    desktop.move(to: .zero)
    desktop.click(secondary: false)
    desktop.click(secondary: true)
    keys.lift(.shift, inside: true)
    desktop.click(secondary: false)
    await desktop.flush()

    let move = Data([3, 0, 0, 0, 0, 0])
    let left = Data([3, 1, 0, 0, 0, 0]) + move
    let right = Data([3, 4, 0, 0, 0, 0]) + move
    let bytes = await peer.received
    XCTAssertEqual(bytes, down(0xffe1) + move + left + right + up(0xffe1) + left)
  }

  func testOneShotShiftSpansTheDragAndLeavesLockedCommandDown() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    desktop.lock(.command)
    desktop.tap(.shift)
    desktop.beginDrag(at: .zero)
    XCTAssertTrue(desktop.dragging)
    XCTAssertEqual(desktop.feedbackModifiers, [.command: .locked, .shift: .once])
    desktop.move(to: CGPoint(x: 0.5, y: 0.5))
    desktop.endDrag()
    XCTAssertFalse(desktop.dragging)
    XCTAssertEqual(desktop.feedbackModifiers, [.command: .locked])
    desktop.click(secondary: false)
    desktop.releaseModifiers()
    await desktop.flush()

    let start = Data([3, 0, 0, 0, 0, 0]) + down(0xffeb) + down(0xffe1)
    let drag = Data([3, 1, 0, 0, 0, 0, 3, 1, 3, 192, 2, 28])
    let release = Data([3, 0, 3, 192, 2, 28])
    let click = Data([3, 1, 3, 192, 2, 28]) + release
    let bytes = await peer.received
    XCTAssertEqual(bytes, start + drag + release + up(0xffe1) + click + up(0xffeb))
  }

  func testLosingControlReleasesAPhysicalPressAndIgnoresItsLaterLift() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    let keys = ComputerKeyInput(desktop: desktop, isMac: true) { true }
    keys.press(.shift)
    desktop.move(to: .zero)
    await desktop.flush()
    desktop.control(false)
    desktop.control(true)
    keys.lift(.shift, inside: true)
    desktop.click(secondary: false)
    await desktop.flush()

    let move = Data([3, 0, 0, 0, 0, 0])
    let click = Data([3, 1, 0, 0, 0, 0]) + move
    let bytes = await peer.received
    XCTAssertEqual(bytes, down(0xffe1) + move + up(0xffe1) + click)
  }

  func testLateTapCancelsAndCommittedTextNeverBecomesAShortcut() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    let start = ContinuousClock.now
    desktop.tap(.option, at: start)
    desktop.tap(.option, at: start + .seconds(1))
    desktop.key("Home")
    desktop.tap(.command)
    desktop.text("a")
    desktop.lock(.control)
    desktop.key("c")
    desktop.text("中ab")
    await desktop.flush()

    let controlC = down(0xffe3) + stroke(99) + up(0xffe3)
    let chinese = Data([2, 1, 1, 0, 78, 45, 2, 0, 1, 0, 78, 45])
    let bytes = await peer.received
    XCTAssertEqual(
      bytes, stroke(0xff50) + stroke(97) + controlC + chinese + stroke(97) + stroke(98))
  }

  func testLosingControlDropsQueuedChordsAndReleasesOnlyDeliveredLocks() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    desktop.lock(.option)
    desktop.key("ArrowRight")
    await desktop.flush()
    desktop.lock(.command)
    desktop.key("Tab")
    desktop.control(false)
    desktop.tap(.control)
    desktop.lock(.shift)
    desktop.key("PageUp")
    desktop.control(true)
    desktop.key("PageDown")
    await desktop.flush()

    let bytes = await peer.received
    XCTAssertEqual(bytes, down(0xffe9) + stroke(0xff53) + up(0xffe9) + stroke(0xff56))
  }

  func testDisplayChangeReleasesLocksBeforeSelectingTheNextDisplay() async throws {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    _ = try desktop.configure(ComputerDisplays(displays(epoch: 1, selection: 0, active: 1)))
    XCTAssertTrue(desktop.present(control: true))
    desktop.lock(.command)
    desktop.key("1")
    await desktop.flush()
    XCTAssertTrue(desktop.select(2))
    await desktop.flush()

    let bytes = await peer.received
    let chord = down(0xffeb) + stroke(49) + up(0xffeb)
    XCTAssertEqual(bytes, Data([6, 0, 0, 0, 1]) + chord + Data([4, 0, 0, 0, 2]))
  }

  func testKeyboardDismissalReleasesLocksAndIgnoresStaleOrNonMacModifiers() async {
    let peer = DesktopPeer()
    let desktop = input(peer)
    defer { desktop.close() }
    let keys = ComputerKeyInput(desktop: desktop, isMac: true) { true }
    let receiver = ComputerKeyboard.Receiver(keys: keys, close: {})
    keys.lock(.command)
    keys.shortcut("Tab")
    ComputerKeyboard.dismantleUIView(receiver, coordinator: ())
    keys.tap(.option)
    keys.shortcut("Tab")
    let other = ComputerKeyInput(desktop: desktop, isMac: false) { true }
    other.lock(.command)
    other.tap(.shift)
    other.shortcut("ArrowDown")
    await desktop.flush()

    let bytes = await peer.received
    XCTAssertEqual(bytes, down(0xffeb) + stroke(0xff09) + up(0xffeb) + stroke(0xff54))
  }
}
