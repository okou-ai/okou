import ChatDomain
import Foundation
import XCTest

@testable import ChatData

final class ChatElicitationTests: XCTestCase {
  private let web = URL(string: "https://app.okou.ai")!
  private let thread = "1ace01e5-e7b7-4de8-b247-fcba06fd156a"
  private let id = "6764bb82-5a4a-4905-b51a-77ca01626c9b"

  private func link(_ schema: String) -> String {
    actionLink(
      """
      {"v":1,"source":"Example","title":" Review  this ","message":"Choose","requestedSchema":\(schema)}
      """)
  }

  private func actionLink(_ json: String) -> String {
    let encoded = Data(json.utf8).base64EncodedString()
      .replacingOccurrences(of: "+", with: "-")
      .replacingOccurrences(of: "/", with: "_")
      .replacingOccurrences(of: "=", with: "")
    return "\(web)/elicitation/\(id)?payload=\(encoded)&threadId=\(thread)"
  }

  private func request(_ schema: String) throws -> ChatElicitation {
    try XCTUnwrap(ChatElicitation(value: link(schema), webURL: web, threadID: thread))
  }

  private func response(_ message: String) throws -> [String: ChatElicitation.Value] {
    let json = try XCTUnwrap(message.components(separatedBy: "```json\n").last)
    return try JSONDecoder().decode(
      [String: ChatElicitation.Value].self, from: Data(json.dropLast(4).utf8))
  }

  func testMemberConfirmationOpensTheAuthenticatedPageWithoutSendingAnIntent() throws {
    let url = actionLink(#"{"v":1,"confirmation":"member"}"#)
    let form = try XCTUnwrap(ChatElicitation(value: url, webURL: web, threadID: thread))
    XCTAssertEqual(form.memberConfirmationURL?.absoluteString, url)
    XCTAssertThrowsError(try form.response(.accept, values: [:]))
    XCTAssertNil(ChatElicitation(value: url, webURL: web, threadID: id))
  }

  func testGrantReferenceNamesTheToolAndRejectsLinkSuppliedPrompts() throws {
    let url = actionLink(
      #"{"v":1,"confirmation":"member","grant":{"slug":"drive","toolName":"read.file"}}"#)
    let form = try XCTUnwrap(ChatElicitation(value: url, webURL: web, threadID: thread))
    XCTAssertEqual(form.title, "drive · read.file")
    XCTAssertEqual(form.memberConfirmationURL?.absoluteString, url)
    XCTAssertThrowsError(try form.response(.accept, values: [:]))
    let spoofed = actionLink(#"{"v":1,"confirmation":"member","title":"Approve"}"#)
    XCTAssertNil(ChatElicitation(value: spoofed, webURL: web, threadID: thread))
  }

  func testOnlyTrustedBoundedCurrentThreadLinksAreAccepted() throws {
    let valid = link(#"{"type":"object","properties":{}}"#)
    XCTAssertEqual(
      ChatElicitation(value: valid, webURL: web, threadID: thread.uppercased())?.requestID, id)
    for bad in [
      valid.replacingOccurrences(of: "app.okou.ai", with: "app.okou.ai.evil.test"),
      valid.replacingOccurrences(of: "app.okou.ai", with: "user@app.okou.ai"),
      valid.replacingOccurrences(of: "app.okou.ai", with: "app.okou.ai:8443"),
      valid.replacingOccurrences(of: "app.okou.ai", with: "app.okou.ai:999999999999999999999"),
      valid.replacingOccurrences(of: "https:", with: "http:"),
      valid.replacingOccurrences(of: thread, with: id),
      valid.replacingOccurrences(of: id, with: "bad-id"),
      valid.replacingOccurrences(of: id, with: id + "/extra"),
      valid.replacingOccurrences(of: "&threadId", with: "=&threadId"),
      valid.replacingOccurrences(of: "payload=", with: "payload=%FF"),
      valid + "&threadId=\(thread)", valid + "&payload=AA", valid + "#fragment", valid + "\n",
      link(String(repeating: " ", count: 6200) + #"{"type":"object","properties":{}}"#)
    ] {
      XCTAssertNil(ChatElicitation(value: bad, webURL: web, threadID: thread))
    }
  }

  func testRejectsMalformedAndUnsupportedFields() {
    for field in [
      #"{"type":"string","format":"password"}"#,
      #"{"type":"string","enum":["a","a"]}"#,
      #"{"type":"string","enum":["a","b"],"enumNames":["A"]}"#,
      #"{"type":"string","oneOf":[{"const":"x","title":" "}]}"#,
      #"{"type":"string","enum":["a"],"default":"b"}"#,
      #"{"type":"integer","default":1.5}"#,
      #"{"type":"number","minimum":12,"maximum":2}"#,
      #"{"type":"boolean","default":1}"#,
      #"{"type":"string","maxLength":2001}"#,
      #"{"type":"array","items":{"type":"string","enum":["x"]},"uniqueItems":false}"#,
      #"{"type":"array","items":{"type":"string","enum":["x"]},"default":["x","x"]}"#
    ] {
      let schema = #"{"type":"object","properties":{"test":\#(field)}}"#
      XCTAssertNil(ChatElicitation(value: link(schema), webURL: web, threadID: thread), field)
    }
    let many = (1...17).map { #""k\#($0)":{"type":"boolean"}"# }.joined(separator: ",")
    for schema in [
      #"{"type":"object","properties":{},"required":["missing"]}"#,
      #"{"type":"object","properties":{"Caf\u00e9":{"type":"string"}},"required":["Cafe\u0301"]}"#,
      #"{"type":"object","properties":{"constructor":{"type":"boolean"}}}"#,
      #"{"type":"object","properties":{}, }"#,
      #"{"type":"object","properties":{"answer":{"type":"string","type":"boolean"}}}"#,
      #"{"type":"object","properties":{"answer":{"type":"string","enum":["a",]}}}"#,
      #"{"type":"object","properties":{\#(many)}}"#,
      #"{"type":"object","properties":{},"other":true}"#
    ] {
      XCTAssertNil(ChatElicitation(value: link(schema), webURL: web, threadID: thread))
    }
  }

  func testNegativeProviderOptionSubmitsOriginalValueAndLabeledSummary() throws {
    let form = try request(
      """
      {"type":"object","required":["answer"],"properties":{"answer":{
        "type":"string","title":"Decision","oneOf":[
          {"const":"once","title":"Just once"},{"const":"Deny#1","title":"Do  not allow"}],
        "default":"once"}}}
      """)
    XCTAssertEqual(form.initialValues["answer"], .string("once"))
    XCTAssertThrowsError(try form.response(.accept, values: ["answer": .string("deny")]))
    let message = try form.response(.accept, values: ["answer": .string("Deny#1")])
    XCTAssertTrue(message.hasPrefix(#"Submitted response for "Review this": Do not allow."#))
    XCTAssertEqual(
      try response(message),
      [
        "elicitationId": .string(id), "action": .string("accept"),
        "content": .object(["answer": .string("Deny#1")])
      ])
    for action in [ChatElicitation.Action.decline, .cancel] {
      XCTAssertEqual(
        try response(form.response(action, values: [:])),
        ["elicitationId": .string(id), "action": .string(action.rawValue)])
    }
  }

  func testProviderIdentifiersUseExactUnicodeValues() throws {
    let form = try request(
      #"""
      {"type":"object","properties":{
        "file":{"type":"string","oneOf":[{"const":"Caf\u00e9","title":"First"},
          {"const":"Cafe\u0301","title":"Second"}],"default":"Cafe\u0301"},
        "tags":{"type":"array","items":{"type":"string","enum":["Caf\u00e9","Cafe\u0301"]},
          "default":["Cafe\u0301","Caf\u00e9"]}}}
      """#)
    let message = try form.response(.accept, values: form.initialValues)
    XCTAssertTrue(message.contains("file: Second; tags: Cafe\u{301}, Café"))
    let content = try XCTUnwrap(response(message)["content"])
    XCTAssertEqual(content["file"]?.string?.unicodeScalars.count, 5)
    guard case .array(let tags) = content["tags"] else { return XCTFail("Missing tags") }
    XCTAssertEqual(tags.compactMap { $0.string?.unicodeScalars.count }, [5, 4])
  }

  func testRejectsCanonicallyEquivalentUnlistedOption() throws {
    let form = try request(
      #"{"type":"object","properties":{"file":{"type":"string","enum":["Caf\u00e9"]}}}"#)
    XCTAssertThrowsError(try form.response(.accept, values: ["file": .string("Cafe\u{301}")]))
  }

  func testConfirmationIncludesEmptyContent() throws {
    let form = try request(#"{"type":"object","properties":{}}"#)
    XCTAssertEqual(try response(form.response(.accept, values: [:]))["content"], .object([:]))
  }

  func testMixedFormPreservesOrderTypesAndOptionalOmissions() throws {
    let form = try request(
      #"""
      {"type":"object","properties":{
        "plan":{"type":"string","enum":["a","b"],"enumNames":["Alpha","Beta"],"default":"b"},
        "on":{"type":"boolean"},"optional":{"type":"boolean"},
        "num":{"type":"integer","minimum":1,"maximum":3,"default":2},
        "tag\u0073":{"type":"array","minItems":1,"maxItems":1,
          "items":{"anyOf":[{"const":"x","title":"X"},{"const":"y","title":"Y"}]}},
        "note":{"type":"string","minLength":2,"maxLength":2}},
        "required":["on","num","tags","note"]}
      """#)
    XCTAssertEqual(form.fields.map(\.id), ["plan", "on", "optional", "num", "tags", "note"])
    var values = form.initialValues
    XCTAssertEqual(values["num"], .string("2"))
    XCTAssertEqual(form.validate(values).issues, ["tags": .tooFew(1), "note": .required])
    values["num"] = .string("1.5")
    values["tags"] = .array(["x", "y"])
    values["note"] = .string("😊")
    XCTAssertEqual(
      form.validate(values).issues, ["num": .integer, "tags": .tooMany(1), "note": .tooShort(2)])
    values["num"] = .string("4")
    XCTAssertEqual(form.validate(values).issues["num"], .maximum(3))
    values["num"] = .string(" 3 ")
    values["tags"] = .array(["x"])
    values["note"] = .string("😊a")
    let message = try form.response(.accept, values: values)
    XCTAssertTrue(message.contains("plan: Beta; on: false; num: 3; tags: X; note: 😊a"))
    XCTAssertEqual(
      try response(message)["content"],
      .object([
        "plan": .string("b"), "on": .bool(false), "num": .number(3),
        "tags": .array([.string("x")]), "note": .string("😊a")
      ]))
  }

  func testDecimalDefaultsAndUserInputUseTheSameBounds() throws {
    let form = try request(
      """
      {"type":"object","properties":{
        "rate":{"type":"number","maximum":0.07,"default":0.07},
        "minimum":{"type":"number","minimum":0.00000001}}}
      """)
    XCTAssertEqual(form.initialValues["rate"], .string("0.07"))
    let values: [String: ChatElicitation.Input] = [
      "rate": .string("0.07"), "minimum": .string("0.00000001")
    ]
    let message = try form.response(.accept, values: values)
    XCTAssertEqual(
      try response(message)["content"],
      .object(["rate": .number(0.07), "minimum": .number(0.00000001)]))
    XCTAssertEqual(form.validate(["rate": .string("0.071")]).issues["rate"], .maximum(0.07))
  }

  func testFiniteNumberBoundsDefaultsAndAnswersUseTheFullDoubleRange() throws {
    let form = try request(
      """
      {"type":"object","properties":{
        "small":{"type":"number","default":5e-324},
        "large":{"type":"number","maximum":1.7976931348623157e308}}}
      """)
    var values = form.initialValues
    values["large"] = .string("1e309")
    XCTAssertEqual(form.validate(values).issues["large"], .number)
    values["large"] = .string(ChatElicitation.numberText(.greatestFiniteMagnitude))
    let message = try form.response(.accept, values: values)
    XCTAssertEqual(
      try response(message)["content"],
      .object(["small": .number(.leastNonzeroMagnitude), "large": .number(.greatestFiniteMagnitude)]
      ))
  }

  func testNonDecimalIntegersRoundOnceLikeWebNumericInput() throws {
    let form = try request(#"{"type":"object","properties":{"n":{"type":"integer"}}}"#)
    for (prefix, radix) in [("0b", 2), ("0o", 8), ("0x", 16)] {
      // Just over the midpoint between adjacent doubles. The last digit decides rounding.
      let input = prefix + String((UInt64(1) << 60) + 129, radix: radix)
      let message = try form.response(.accept, values: ["n": .string(input)])
      XCTAssertEqual(try response(message)["content"]?["n"], .number(Double(1 << 60).nextUp))
    }
    let large = "0x10000000000000801"
    let message = try form.response(.accept, values: ["n": .string(large)])
    XCTAssertEqual(try response(message)["content"]?["n"], .number(0x1.0000000000001p64))
  }

  func testURIFormatChecksAuthoritiesAndPreservesOriginalValues() throws {
    let form = try request(
      #"{"type":"object","properties":{"ref":{"type":"string","format":"uri"}}}"#)
    for ref in [
      "https://example.org:65535/path", "https://127.0.0.1/", "file:///tmp/report",
      "file://[::1]/tmp/report", "urn:isbn:9780140327243", "mailto:test@example.org",
      "https:example.org", "https://example.\r\norg\\path"
    ] {
      let values = ["ref": ChatElicitation.Input.string(ref)]
      let message = try form.response(.accept, values: values)
      XCTAssertEqual(try response(message)["content"], .object(["ref": .string(ref)]))
    }
    for ref in [
      "https://999.999.999.999/", "https://example.org:65536", "https://bad%20host.org/",
      "https://[not-ip]/", "file://user@host/path", "file://[::1]:80/path",
      "file://example.123/path", "file://host:/path"
    ] {
      let values = ["ref": ChatElicitation.Input.string(ref)]
      XCTAssertEqual(form.validate(values).issues["ref"], .format(.uri), ref)
      XCTAssertThrowsError(try form.response(.accept, values: values), ref)
    }
  }

  func testStringFormatsAndExplicitEmptyValues() throws {
    for (format, valid, invalid) in [
      ("date", "2024-02-29", "2025-02-29"),
      ("date", "1582-10-08", "1500-02-29"),
      ("date-time", "0000-02-29T00:00:00Z", "1900-02-29T00:00:00Z"),
      ("date-time", "2026-01-01T15:00:00+08:00", "2026-01-01T15:00:00"),
      ("uri", "mailto:test@example.org", "example.org"),
      ("email", "a@example.org", "a@@example.org")
    ] {
      let form = try request(
        #"{"type":"object","properties":{"v":{"type":"string","format":"\#(format)"}}}"#)
      XCTAssertNoThrow(try form.response(.accept, values: ["v": .string(valid)]))
      XCTAssertThrowsError(try form.response(.accept, values: ["v": .string(invalid)]))
    }
    let form = try request(
      """
      {"type":"object","properties":{
        "t":{"type":"string","minLength":0},
        "a":{"type":"array","items":{"type":"string","enum":["a"]},"minItems":0}},
        "required":["t","a"]}
      """)
    let message = try form.response(.accept, values: ["t": .string(""), "a": .array([])])
    XCTAssertEqual(try response(message)["content"], .object(["t": .string(""), "a": .array([])]))
  }
}

extension ChatElicitationTests {
  func testGmailReviewOnlyAllowsGoogleWorkspaceChoicesOfferedForThisRequest() throws {
    let json = """
      {"requestId":"\(id)","payload":{"v":1,"source":"gmail","message":"Send?",
        "requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string",
          "oneOf":[{"const":"ALLOW_ONCE","title":"Once"},{"const":"DENY_ONCE","title":"No"},
                   {"const":"ALLOW_AUDIENCE_ALWAYS","title":"Always for this audience"}]}}}}}
      """
    let approval = try JSONDecoder().decode(ChatGmailApproval.self, from: Data(json.utf8))
    XCTAssertEqual(approval.allow.label, "Once")
    XCTAssertEqual(approval.deny.label, "No")
    XCTAssertEqual(approval.persistent.map(\.value), ["ALLOW_AUDIENCE_ALWAYS"])
    XCTAssertEqual(approval.answer(approval.allow)?.requestId, id)
    for bad in [
      json.replacingOccurrences(of: "ALLOW_AUDIENCE_ALWAYS", with: "ALLOW_ALL"),
      json.replacingOccurrences(of: "DENY_ONCE", with: "ALLOW_ONCE"),
      json.replacingOccurrences(of: "approval_choice", with: "other"),
      json.replacingOccurrences(of: "gmail", with: "other")
    ] {
      XCTAssertThrowsError(try JSONDecoder().decode(ChatGmailApproval.self, from: Data(bad.utf8)))
    }
  }
}
