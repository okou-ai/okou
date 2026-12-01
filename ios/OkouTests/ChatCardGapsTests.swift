import ChatData
import ChatDomain
import Foundation
import SwiftUI
import XCTest

@testable import Okou

@MainActor
final class ChatCardGapsTests: XCTestCase {
  func testMessageActionBodyParsesAllNewCardFamilies() {
    let webURL = URL(string: "https://app.okou.ai")!
    let threadID = "75000000-0000-4000-8000-000000000001"
    let token = "vm0_browser_user_action_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    let urls = [
      "https://app.okou.ai/vnc/authorize/75000000-0000-4000-8000-000000000002",
      "https://app.okou.ai/browsers/\(threadID)",
      "https://app.okou.ai/browser/actions/\(token)?threadId=\(threadID)&callbackPrompt=Continue",
      "https://app.okou.ai/banking/access?reason=Check+balance&threadId=\(threadID)&callbackPrompt=Continue",
      "https://app.link.com/approve/sp_123",
      "https://app.okou.ai/subscriptions/75000000-0000-4000-8000-000000000009/reset?idempotencyKey=75000000-0000-4000-8000-000000000010",
      "https://app.okou.ai/?settings=billing&billingView=plans"
    ]
    var attributed = AttributedString()
    for (index, raw) in urls.enumerated() {
      if index > 0 { attributed.append(AttributedString("\n")) }
      var part = AttributedString(raw)
      part.link = URL(string: raw)
      attributed.append(part)
    }
    let blocks = MessageActionBody.blocks(
      attributed, webURL: webURL, threadID: threadID, permissionMember: nil)
    XCTAssertTrue(blocks.contains { if case .vncAuthorization = $0 { true } else { false } })
    XCTAssertTrue(blocks.contains { if case .browserSession = $0 { true } else { false } })
    XCTAssertTrue(blocks.contains { if case .browserUserAction = $0 { true } else { false } })
    XCTAssertTrue(blocks.contains { if case .bankingAction = $0 { true } else { false } })
    XCTAssertTrue(blocks.contains { if case .walletAction = $0 { true } else { false } })
    XCTAssertTrue(blocks.contains { if case .subscriptionReset = $0 { true } else { false } })
    XCTAssertTrue(blocks.contains { if case .planUpgrade = $0 { true } else { false } })
  }

  func testZipReaderListsSafeEntriesExtractsContentAndRejectsTraversal() async throws {
    let tempURL = FileManager.default.temporaryDirectory
      .appendingPathComponent(UUID().uuidString)
      .appendingPathExtension("zip")
    let data = makeTestZip(entries: [
      ("docs/README.md", Data("# Hello".utf8)),
      ("../escape.txt", Data("bad".utf8)),
      ("__MACOSX/._README.md", Data("junk".utf8)),
      ("data/metrics.csv", Data("a,b\n1,2\n".utf8))
    ])
    try data.write(to: tempURL)
    defer { try? FileManager.default.removeItem(at: tempURL) }

    let archive = try await ArtifactZipReader.shared.readArchive(at: tempURL)
    XCTAssertEqual(archive.entries.map(\.path), ["data/metrics.csv", "docs/README.md"])
    let readme = try XCTUnwrap(archive.entries.first { $0.path == "docs/README.md" })
    XCTAssertTrue(readme.isPreviewable)
    let extracted = try await ArtifactZipReader.shared.extract(readme, from: archive)
    XCTAssertEqual(String(data: extracted, encoding: .utf8), "# Hello")
  }

  func testVNCCardSummaryMaintainsConsistentHeightAcrossStates() throws {
    let action = try XCTUnwrap(
      ChatVNCAuthorizationAction.parse(
        "https://app.okou.ai/vnc/authorize/75000000-0000-4000-8000-000000000002",
        webURL: URL(string: "https://app.okou.ai")!,
        threadID: "75000000-0000-4000-8000-000000000001"))
    let decoder = JSONDecoder()
    decoder.dateDecodingStrategy = .iso8601
    let pending = try decoder.decode(
      ChatVNCAuthorization.self,
      from: Data(
        """
        {"id":"\(action.id)","chatThreadId":"\(action.threadID)",
        "connectionId":"75000000-0000-4000-8000-000000000012",
        "displayName":"design Mac Studio","host":"studio.example.com","port":5900,
        "reason":"Inspect UI","status":"pending","requestExpiresAt":"2099-01-01T00:00:00Z",
        "enabled":false,"continuationPending":false,"requiredPermissions":[],"requiredSshHosts":[]}
        """.utf8))
    let approved = try decoder.decode(
      ChatVNCAuthorization.self,
      from: Data(
        """
        {"id":"\(action.id)","chatThreadId":"\(action.threadID)",
        "connectionId":"75000000-0000-4000-8000-000000000012",
        "displayName":"design Mac Studio","host":"studio.example.com","port":5900,
        "reason":"Inspect UI","status":"approved","requestExpiresAt":"2099-01-01T00:00:00Z",
        "enabled":true,"continuationPending":false,"requiredPermissions":[],"requiredSshHosts":[]}
        """.utf8))
    for size in [DynamicTypeSize.large, .accessibility3] {
      let loadingHeight = vncCardHeight(action: action, request: nil, size: size)
      XCTAssertEqual(
        vncCardHeight(action: action, request: pending, size: size), loadingHeight, accuracy: 0.5)
      XCTAssertEqual(
        vncCardHeight(action: action, request: approved, size: size), loadingHeight, accuracy: 0.5)
    }
  }

  private func vncCardHeight(
    action: ChatVNCAuthorizationAction, request: ChatVNCAuthorization?, size: DynamicTypeSize
  ) -> CGFloat {
    let host = UIHostingController(
      rootView: VNCAuthorizationCardContent(
        action: action, request: request, loading: request == nil, working: false, error: nil,
        decide: { _ in }, refresh: {}
      )
      .environment(\.dynamicTypeSize, size))
    return host.sizeThatFits(in: CGSize(width: 340, height: CGFloat.greatestFiniteMagnitude)).height
  }

  private func makeTestZip(entries: [(String, Data)]) -> Data {
    var output = Data()
    var central = Data()
    for (name, content) in entries {
      let nameData = Data(name.utf8)
      let localOffset = UInt32(output.count)
      let size = UInt32(content.count)
      appendUInt32(&output, 0x0403_4b50)
      appendUInt16(&output, 20)
      appendUInt16(&output, 0)
      appendUInt16(&output, 0)
      appendUInt16(&output, 0)
      appendUInt16(&output, 0)
      appendUInt32(&output, 0)
      appendUInt32(&output, size)
      appendUInt32(&output, size)
      appendUInt16(&output, UInt16(nameData.count))
      appendUInt16(&output, 0)
      output.append(nameData)
      output.append(content)
      appendUInt32(&central, 0x0201_4b50)
      appendUInt16(&central, 20)
      appendUInt16(&central, 20)
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt32(&central, 0)
      appendUInt32(&central, size)
      appendUInt32(&central, size)
      appendUInt16(&central, UInt16(nameData.count))
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt16(&central, 0)
      appendUInt32(&central, 0)
      appendUInt32(&central, localOffset)
      central.append(nameData)
    }
    let centralOffset = UInt32(output.count)
    output.append(central)
    appendUInt32(&output, 0x0605_4b50)
    appendUInt16(&output, 0)
    appendUInt16(&output, 0)
    appendUInt16(&output, UInt16(entries.count))
    appendUInt16(&output, UInt16(entries.count))
    appendUInt32(&output, UInt32(central.count))
    appendUInt32(&output, centralOffset)
    appendUInt16(&output, 0)
    return output
  }

  private func appendUInt16(_ data: inout Data, _ value: UInt16) {
    data.append(UInt8(value & 0xff))
    data.append(UInt8((value >> 8) & 0xff))
  }

  private func appendUInt32(_ data: inout Data, _ value: UInt32) {
    data.append(UInt8(value & 0xff))
    data.append(UInt8((value >> 8) & 0xff))
    data.append(UInt8((value >> 16) & 0xff))
    data.append(UInt8((value >> 24) & 0xff))
  }
}
