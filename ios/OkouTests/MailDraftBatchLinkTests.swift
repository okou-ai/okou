import CCState
import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

/// A batch card reads only the stored batch: its title, members, and their recorded statuses.
@MainActor
final class MailDraftBatchLinkTests: XCTestCase {
  private typealias Fixture = MailDraftBatchHTTPFixture

  func testOnlyCanonicalBatchReadsReachTheResponseAndReadCount() async throws {
    let rejected = Mutex<[String]>([])
    let responses = Mutex<[String]>([])
    let fixture = Fixture(
      onUnhandledRequest: { message in rejected.withLock { $0.append(message) } },
      beforeResponse: { request, _ in responses.withLock { $0.append(request.url!.path) } })
    let client = fixture.http.client
    let path = Fixture.batchPath(Fixture.batchID)
    for (method, target) in [
      ("POST", path), ("GET", Fixture.batchPath("not-a-uuid")), ("GET", path + "/extra")
    ] {
      do {
        _ = try await client.data(target, method: method)
        XCTFail("Expected \(method) \(target) to be rejected")
      } catch let error as URLError {
        XCTAssertEqual(error.code, .unsupportedURL)
      }
    }
    let errors = rejected.withLock { $0 }
    XCTAssertEqual(errors.count, 3)
    XCTAssertTrue(errors[0].contains("POST"))
    XCTAssertTrue(responses.withLock { $0.isEmpty })
    XCTAssertEqual(fixture.batchReadCount(), 0)

    let missing = try await client.mailDraftBatch(id: Fixture.otherBatchID)
    let stored = try await client.mailDraftBatch(id: Fixture.batchID)
    XCTAssertNil(missing)
    XCTAssertEqual(stored?.drafts.map(\.mailDraftId), Fixture.ids)
    XCTAssertEqual(responses.withLock { $0 }, [Fixture.batchPath(Fixture.otherBatchID), path])
    XCTAssertEqual(fixture.batchReadCount(), 1)
  }

  func testCardReadsOnlyTheStoredBatchAndReadsItAgainWhenReactivated() async throws {
    let fixture = Fixture()
    fixture.state.withLock { $0.drafts[Fixture.ids[1]]?.status = "sent" }
    let registry = activeRegistry(fixture)
    let link = try registry.mailDraftBatchLink(action(fixture))
    let read = try await registry.stateStore.get(link.batch).value
    let stored = try XCTUnwrap(read)
    XCTAssertEqual(stored.title, "Batch email")
    XCTAssertEqual(stored.drafts.map(\.mailDraftId), Fixture.ids)
    XCTAssertEqual(stored.drafts.map(\.status), [.draft, .sent, .draft, .draft])
    XCTAssertEqual(stored.drafts.map(\.provider), ["gmail", "gmail", "gmail", "outlook"])
    // Every observer shares that read until the conversation reactivates the card.
    _ = try await registry.stateStore.get(link.batch).value
    XCTAssertEqual(fixture.batchReadCount(), 1)

    fixture.state.withLock { $0.drafts[Fixture.ids[0]]?.status = "sent" }
    registry.deactivate()
    registry.activate()
    let reread = try await registry.stateStore.get(link.batch).value
    XCTAssertEqual(reread?.drafts.map(\.status), [.sent, .sent, .draft, .draft])
    XCTAssertEqual(fixture.batchReadCount(), 2)
    XCTAssertTrue(fixture.postedIDs.isEmpty)
    XCTAssertEqual(reread?.drafts.map(\.mailDraftId), Fixture.ids)
    XCTAssertEqual(Fixture.ids.map(fixture.readCount), [0, 0, 0, 0], "The card reads no email")
  }

  func testClosingTheConversationCancelsAndInvalidatesSharedLogoReads() async throws {
    let registry = activeRegistry(Fixture())
    let icon = try XCTUnwrap(registry.mailBatchIcon(for: Fixture.batch()))
    let read = try registry.stateStore.get(icon)
    registry.close()
    do {
      _ = try await read.value
      XCTFail("The logo request outlived its conversation")
    } catch is CancellationError {}
    XCTAssertThrowsError(try registry.stateStore.get(icon)) { error in
      XCTAssertTrue(error is CancellationError)
    }
  }

  func testEnglishReviewCountUsesTheCompiledPluralForms() throws {
    let url = try XCTUnwrap(Bundle.main.url(forResource: "en", withExtension: "lproj"))
    let bundle = try XCTUnwrap(Bundle(url: url))
    for (count, expected) in [(1, "Review 1 draft"), (5, "Review 5 drafts")] {
      XCTAssertEqual(
        String(
          localized: "Review \(count) drafts", table: "MailBatch", bundle: bundle,
          locale: Locale(identifier: "en")), expected)
    }
  }

  func testChineseDeliveryCountsUseTheCompiledStringCatalog() throws {
    let count = 2
    let labels: [String.LocalizationValue] = [
      "Review \(count) drafts", "\(count) emails", "\(count) sent", "\(count) queued",
      "\(count) not sent",
      "\(count) bounced", "\(count) failed", "\(count) check status", "\(count) skipped"
    ]
    let expectations = [
      "zh-Hans": [
        "审阅 2 封草稿", "2 封邮件", "已发 2 封", "2 封排队中", "未发 2 封",
        "已退信 2 封", "发送失败 2 封", "2 封待确认", "已跳过 2 封"
      ],
      "zh-Hant": [
        "檢閱 2 封草稿", "2 封郵件", "已寄 2 封", "2 封排隊中", "未寄 2 封",
        "已退信 2 封", "傳送失敗 2 封", "2 封待確認", "已略過 2 封"
      ]
    ]
    for (language, expected) in expectations {
      let url = try XCTUnwrap(Bundle.main.url(forResource: language, withExtension: "lproj"))
      let bundle = try XCTUnwrap(Bundle(url: url))
      XCTAssertEqual(
        labels.map { String(localized: $0, table: "MailBatch", bundle: bundle) }, expected, language
      )
    }
  }

  func testBatchLogoUsesOnlyTheSharedProviderAndDoesNotReadDrafts() async throws {
    let fixture = Fixture()
    let registry = activeRegistry(fixture)
    let link = try registry.mailDraftBatchLink(action(fixture))
    let mixed = try await registry.stateStore.get(link.batch).value
    XCTAssertNil(registry.mailBatchIcon(for: mixed))

    for (provider, slug) in [("gmail", "gmail"), ("outlook", "outlook-mail")] {
      fixture.state.withLock { state in
        for id in Fixture.ids { state.drafts[id]?.provider = provider }
      }
      link.refresh()
      let batch = try await registry.stateStore.get(link.batch).value
      let icon = try XCTUnwrap(registry.mailBatchIcon(for: batch))
      let result = try await registry.stateStore.get(icon).value
      XCTAssertEqual(result?.url.lastPathComponent, "\(slug).svg")
    }

    fixture.state.withLock { $0.drafts[Fixture.ids[0]] = nil }
    link.refresh()
    let missing = try await registry.stateStore.get(link.batch).value
    XCTAssertNil(registry.mailBatchIcon(for: missing))
    XCTAssertEqual(Fixture.ids.map(fixture.readCount), [0, 0, 0, 0])
    XCTAssertEqual(fixture.batchReviewCount(), 0)
  }

  private func action(
    _ fixture: Fixture, batch: String = Fixture.batchID
  ) throws -> ChatMailDraftBatchAction {
    try XCTUnwrap(
      ChatMailDraftBatchAction(value: Fixture.link(batch: batch), webURL: fixture.http.baseURL))
  }

  private func activeRegistry(_ fixture: Fixture) -> ApprovalCardRegistry {
    let sync = ChatSync(client: fixture.http.client)
    let registry = ApprovalCardRegistry(
      thread: ChatThread(
        id: Fixture.threadID, title: "Batch mail links",
        createdAt: .now, updatedAt: .now, sortAt: .now, pinnedAt: nil, pinOrder: nil),
      commands: ChatCommands(client: fixture.http.client, sync: sync), sync: sync,
      graph: makeTestWorkspaceGraph(), didFail: { _ in }, didContinue: {})
    addTeardownBlock { @MainActor in
      registry.close()
      fixture.http.session.invalidateAndCancel()
    }
    registry.activate()
    return registry
  }
}
