import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import XCTest

final class ChatGapCardsLinkTests: XCTestCase {
  private let webURL = URL(string: "https://app.okou.ai")!
  private let threadID = "75000000-0000-4000-8000-000000000001"

  func testBrowserSessionAndInputLinkParsing() {
    let session = ChatBrowserSessionAction.parse(
      "https://app.okou.ai/browsers/\(threadID)", webURL: webURL)
    XCTAssertEqual(session?.threadID, threadID)
    XCTAssertNil(
      ChatBrowserSessionAction.parse(
        "https://evil.example.com/browsers/\(threadID)", webURL: webURL))

    let token = "vm0_browser_user_action_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    let inputURL =
      "https://app.okou.ai/browser/actions/\(token)?threadId=\(threadID)&callbackPrompt=Continue"
    let parsed = ChatBrowserUserActionLink.parse(inputURL, webURL: webURL, threadID: threadID)
    XCTAssertEqual(parsed?.requestToken, token)
    XCTAssertEqual(parsed?.callbackPrompt, "Continue")

    for candidate in [
      inputURL + "&extra=1", inputURL.replacingOccurrences(of: threadID, with: UUID().uuidString),
      inputURL.replacingOccurrences(of: "app.okou.ai", with: "other.example.invalid")
    ] {
      XCTAssertNil(ChatBrowserUserActionLink.parse(candidate, webURL: webURL, threadID: threadID))
    }
  }

  func testBankingWalletSubscriptionAndPlanUpgradeParsing() {
    let banking = ChatBankingAction.parse(
      "https://app.okou.ai/banking/access?reason=Review+invoices&threadId=\(threadID)&callbackPrompt=Continue",
      webURL: webURL, threadID: threadID)
    XCTAssertEqual(banking?.reason, "Review invoices")
    XCTAssertEqual(banking?.callbackPrompt, "Continue")

    let state = String(repeating: "a", count: 48)
    let routes: [(String, ChatWalletAction.Kind)] = [
      ("https://login.link.com/auth?scope=payment_methods.agentic&state=" + state, .connect),
      ("https://app.link.com/approve/sp_123", .approve),
      ("https://hooks.stripe.com/3d_secure_2/hosted/test_123", .continue)
    ]
    for (address, kind) in routes {
      let action = ChatWalletAction.parse(address)
      XCTAssertEqual(action?.kind, kind)
      XCTAssertEqual(action?.oauthState, kind == .connect ? state : nil)
      XCTAssertEqual(action?.originalURL.absoluteString, address)
      XCTAssertNil(
        ChatWalletAction.parse(address.replacingOccurrences(of: "https:", with: "http:")))
    }
    XCTAssertNil(ChatWalletAction.parse("https://evil.example.com/approve/sp_123"))

    let reset = ChatSubscriptionResetAction.parse(
      "https://app.okou.ai/subscriptions/75000000-0000-4000-8000-000000000009/reset?idempotencyKey=75000000-0000-4000-8000-000000000010",
      webURL: webURL)
    XCTAssertEqual(reset?.accountID, "75000000-0000-4000-8000-000000000009")
    XCTAssertEqual(reset?.idempotencyKey, "75000000-0000-4000-8000-000000000010")

    let upgrade = ChatPlanUpgradeAction.parse(
      "https://app.okou.ai/?settings=billing&billingView=plans", webURL: webURL)
    XCTAssertNotNil(upgrade)
    XCTAssertNil(
      ChatPlanUpgradeAction.parse(
        "https://app.okou.ai/?settings=billing&billingView=usage", webURL: webURL))
  }
}
