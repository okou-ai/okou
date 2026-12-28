import Foundation
import XCTest

@testable import Okou

@MainActor
final class ComputerPrivacyTests: XCTestCase {
  private let format = DesktopFormat(width: 1024, height: 768, codec: 1, pixelScroll: true)

  private func catalog(epoch: UInt8, selection: UInt8) throws -> ComputerDisplays {
    try ComputerDisplays(
      Data([
        0, 0, 0, epoch, 0, 0, 0, selection, 0, 0, 0, 1, 4, 0, 3, 0,
        0, 0, 0, 1, 4, 0, 3, 0, 1
      ]))
  }

  func testHandoffConfirmsBeforeVideoAndConsumesReplacementWithoutAck() async throws {
    let peer = DesktopPeer(Data([1, 4, 7, 0, 0, 0, 1, 3]))
    let inherited = try await peer.channel.claimDesktop { owner in
      XCTAssertEqual(owner, .mac)
      return true
    }
    let privacy = ComputerPrivacy(
      saved: .cloud, inherited: inherited,
      remember: { _ in XCTFail("An inherited cover is not a new preference") }, locked: {})
    XCTAssertEqual(privacy.current, .black)
    XCTAssertEqual(privacy.last, .black)
    XCTAssertNil(privacy.pending)
    do {
      try await peer.channel.receivePicture(
        first: false, displaySwitch: true, display: { _, _ in XCTFail("Stale video") },
        acknowledge: { XCTFail("Unexpected ACK") })
      XCTFail("A replacement must end the viewer")
    } catch ComputerConnectionFailure.replaced(let device) {
      XCTAssertEqual(device, .tablet)
    }
    let sent = await peer.received
    XCTAssertEqual(sent, Data([1]))
  }

  func testIdleAndDeclinedClaimsSendNoConfirmation() async throws {
    let idle = DesktopPeer(Data([0]))
    let style = try await idle.channel.claimDesktop { _ in
      XCTFail("Idle host should not prompt")
      return false
    }
    XCTAssertNil(style)
    let peer = DesktopPeer(Data([2]))
    do {
      _ = try await peer.channel.claimDesktop { _ in false }
      XCTFail("Cancelled handoff started a viewer")
    } catch is CancellationError {
      let sent = await peer.received
      XCTAssertTrue(sent.isEmpty)
    }
  }

  func testCoverCanRestartCaptureBeforeConfirmationAndQualityKeepsTheStream() async throws {
    // A status is followed by the first picture. Only that picture earns an ACK.
    let peer = DesktopPeer(Data([6, 0, 0, 0, 2, 4, 0, 1, 0, 0, 0, 1, 42]))
    var saved: ComputerPrivacy.Style?
    let viewer = ComputerDesktopInput(
      format: format, watching: false,
      privacy: ComputerPrivacy(
        saved: nil, remember: { saved = $0 }, locked: { XCTFail("Unexpected local lock") }),
      write: peer.channel.write, disconnected: { XCTFail("Unexpected disconnection") })
    defer { viewer.close() }
    _ = try viewer.configure(catalog(epoch: 1, selection: 0))
    viewer.setPrivacyScreen(.black)
    viewer.setPrivacyScreen(.cloud)
    _ = try viewer.configure(catalog(epoch: 2, selection: 0))
    await viewer.flush()
    XCTAssertNil(saved)
    XCTAssertEqual(viewer.privacy?.current, .off)
    try await peer.channel.receivePicture(
      first: true, displaySwitch: true,
      privacy: { try await viewer.receivePrivacy($0) },
      display: { data, key in
        XCTAssertEqual(data, Data([42]))
        XCTAssertTrue(key)
      }, acknowledge: { await viewer.acknowledge() })
    XCTAssertEqual(saved, .black)
    XCTAssertTrue(viewer.present(control: true))
    XCTAssertTrue(viewer.changeQuality(.quadHD))
    viewer.text("ignored")
    _ = try viewer.configure(catalog(epoch: 3, selection: 1), quality: .quadHD)
    await viewer.flush()
    XCTAssertEqual(viewer.privacy?.current, .black)
    XCTAssertFalse(viewer.controlling)
    let sent = await peer.received
    XCTAssertEqual(sent, Data([6, 0, 0, 0, 1, 8, 4, 6, 0, 0, 0, 2, 0, 9, 2, 6, 0, 0, 0, 3]))
  }

  func testLocalExitStopsInputOnlyAfterLockAndDoesNotOverwriteTheConfirmedChoice() throws {
    let peer = DesktopPeer()
    var saved: ComputerPrivacy.Style?
    var locked = false
    let viewer = ComputerDesktopInput(
      format: format, watching: false,
      privacy: ComputerPrivacy(saved: nil, remember: { saved = $0 }, locked: { locked = true }),
      write: peer.channel.write, disconnected: { XCTFail("Unexpected disconnection") })
    defer { viewer.close() }
    viewer.setPrivacyScreen(.work)
    try viewer.receivePrivacy(Data([0, 1]))
    XCTAssertNil(saved)
    viewer.setPrivacyScreen(.peek)
    try viewer.receivePrivacy(Data([3, 0]))
    try viewer.receivePrivacy(Data([3, 3]))
    XCTAssertEqual(viewer.privacy?.current, .peek)
    XCTAssertTrue(viewer.controlling)
    XCTAssertFalse(locked)
    try viewer.receivePrivacy(Data([0, 2]))
    XCTAssertFalse(viewer.controlling)
    XCTAssertTrue(locked)
    XCTAssertEqual(viewer.privacy?.current, .off)
    XCTAssertEqual(saved, .peek)
  }

  func testLegacyHostNeverReceivesPrivacyOrQualityCommands() async throws {
    let peer = DesktopPeer()
    let viewer = ComputerDesktopInput(
      format: format, watching: true, write: peer.channel.write,
      disconnected: { XCTFail("Unexpected disconnection") })
    defer { viewer.close() }
    _ = try viewer.configure(catalog(epoch: 1, selection: 0))
    viewer.setPrivacyScreen(.work)
    XCTAssertFalse(viewer.changeQuality(.quadHD))
    XCTAssertThrowsError(try viewer.receivePrivacy(Data([1, 0])))
    await viewer.flush()
    let sent = await peer.received
    XCTAssertEqual(sent, Data([6, 0, 0, 0, 1]))
  }
}
