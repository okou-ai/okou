import ChatData
import Foundation
import XCTest

@testable import Okou

final class GmailSendActionTests: XCTestCase {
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
      let action = try XCTUnwrap(GmailSendAction(sendQuestion: approval.title))
      let scope = try XCTUnwrap(approval.persistent.first)
      XCTAssertEqual(action.label(scope, in: approval), expected, tool)
      XCTAssertEqual(approval.answer(scope)?.choice, "ALLOW_TOOL_ALWAYS")
    }
  }
}
