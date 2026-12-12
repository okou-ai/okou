import ChatData
import XCTest

final class SSHAuthorizationLinkTests: XCTestCase {
  func testOnlyAnUndecoratedReviewURLCanIdentifyTheRequestInTheOriginatingChat() throws {
    let web = try XCTUnwrap(URL(string: "https://app.example.invalid"))
    let request = UUID().uuidString
    let thread = UUID().uuidString
    let path = "/ssh/authorize/" + request
    func parse(_ target: String) -> ChatSSHAuthorizationAction? {
      ChatSSHAuthorizationAction.parse(target, webURL: web, threadID: thread)
    }
    for target in [path, web.absoluteString + path] {
      let action = try XCTUnwrap(parse(target))
      XCTAssertEqual(action.id, request.lowercased())
      XCTAssertEqual(action.threadID, thread.lowercased())
      XCTAssertEqual(action.originalURL.absoluteString, web.absoluteString + path)
    }
    let origins = [
      "https://foreign.invalid", "http://app.example.invalid",
      "https://app.example.invalid:444", "https://user@app.example.invalid"
    ]
    let decorated = ["?callbackPrompt=anything", "#fragment", "/extra", "/"].map { path + $0 }
    for target in origins.map({ $0 + path }) + decorated { XCTAssertNil(parse(target), target) }
    XCTAssertNil(ChatSSHAuthorizationAction.parse(path, webURL: web, threadID: "malformed"))
  }
}
