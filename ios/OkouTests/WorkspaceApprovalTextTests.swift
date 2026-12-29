import ChatData
import Foundation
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

  func testWorkspaceFileActionsUseTheVerifiedSourceAndAccount() throws {
    for (tool, server, key) in [
      ("share_file", "drive", "_googleDriveOAuthRemediation"),
      ("update_presentation", "slides", "_googleSlidesOAuthRemediation"),
      ("update_doc", "docs", "_googleDocsOAuthRemediation"),
      ("get_values", "sheets", "_googleSheetsOAuthRemediation"),
    ] {
      let source = "google-workspace-\(server)-mcp"
      let context = "\(source) · \(tool) · \(server) · user@example.com"
      let action = try XCTUnwrap(WorkspaceApprovalAction(source: source, context: context))
      XCTAssertEqual(action.account, "user@example.com")
      XCTAssertEqual(action.name, tool)
      XCTAssertFalse(action.gmail)
      XCTAssertEqual(WorkspaceApprovalAction.remediationKey(source: source), key)
      XCTAssertNil(WorkspaceApprovalAction(source: "google-drive", context: context))
    }
  }

  func testGmailReviewShowsTheScopeOfASinglePersistentChoice() throws {
    let cases = [
      (
        "send_message",
        String(localized: "Always allow for any recipient", table: "ElicitationFeedback")
      ),
      ("get_draft", String(localized: "Always allow", table: "ElicitationFeedback"))
    ]
    for (tool, expected) in cases {
      let data = Data(
        """
        {
          "requestId": "c6700fc5-4c00-4db0-a7ab-9531f61bca77",
          "payload": {
            "v": 1, "source": "gmail", "message": "To: reader@example.org",
            "requestedSchema": {
              "type": "object", "required": ["approval_choice"],
              "properties": {
                "approval_choice": {
                  "type": "string", "title": "Allow Okou to use \(tool)?",
                  "enum": ["ALLOW_ONCE", "ALLOW_TOOL_ALWAYS", "DENY_ONCE"],
                  "enumNames": ["Allow once", "Always allow this tool", "Don't allow"]
                }
              }
            }
          }
        }
        """.utf8)
      let approval = try JSONDecoder().decode(ChatGmailApproval.self, from: data)
      let action = try XCTUnwrap(WorkspaceApprovalAction(sendQuestion: approval.title))
      let scope = try XCTUnwrap(approval.persistent.first)
      XCTAssertEqual(action.label(scope, in: approval), expected, tool)
      XCTAssertEqual(approval.answer(scope)?.choice, "ALLOW_TOOL_ALWAYS")
    }
  }
}
