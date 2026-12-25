import XCTest

@testable import Okou

final class WorkspaceApprovalTextTests: XCTestCase {
  func testGmailReadPreservesTheQuotedSubjectAndExternalWarning() {
    let text =
      #"This agent wants to read **"Re: This agent & [plans](example.org)"** from an external user. Do you want to allow this?"#
    XCTAssertEqual(
      GmailApprovalReason(tool: "get_thread", message: text),
      .externalSender("Re: This agent & [plans](example.org)"))
  }

  func testOnlyCompleteSearchResultsCanBeCollapsed() {
    let text =
      #"To answer your request, this agent needs permission to read **3 external items**: **"Re: Budget, Q1"**, **"Updates"**, **"Updates"**. Do you want to allow this?"#
    XCTAssertEqual(
      GmailApprovalReason(tool: "search_threads", message: text),
      .externalResults(["Re: Budget, Q1", "Updates", "Updates"]))
    let incomplete = #"Okou needs permission to read **3 external items**: **"Budget"**."#
    XCTAssertEqual(
      GmailApprovalReason(tool: "search_threads", message: incomplete), .message(incomplete))
    let warning =
      #"Okou needs permission to read **2 external items**: **"A"**, **"B"**. Confidential."#
    XCTAssertEqual(GmailApprovalReason(tool: "search_threads", message: warning), .message(warning))
  }

  func testProviderCopyNeverRewritesDraftBodiesOrHidesCustomRestrictions() {
    let draft =
      "To: team@example.org\nBody: The agents want to read this. Do you want to allow this?"
    XCTAssertEqual(approvalPrompt(draft), draft)
    XCTAssertEqual(
      approvalPrompt("The agents need permission under the external sharing policy."),
      "Okou needs permission under the external sharing policy.")
    let custom = "Allow access only to this message until Friday?"
    XCTAssertEqual(GmailApprovalReason(tool: "get_message", message: custom), .message(custom))
  }
}
