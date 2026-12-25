import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

@MainActor
final class DiscoveryTests: XCTestCase {
  func testLiteralPlusSignsSurviveSearchAndTheResultKeepsItsMessageCoordinate() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("GET", "/api/chat/search", query: ["keyword": "C++"])
      return .init(
        body: """
          {"results":[{"chatThreadId":"\(fixtureThread)","matchedMessage":{"chatThreadId":"\(fixtureThread)","role":"user","content":"学 C++","createdAt":"\(fixtureDate)","seqId":52},"matchedRanges":[{"start":2,"end":5}]}]}
          """)
    }
    let results = try await ChatSync(client: api.client).searchMessages(keyword: "C++")
    let hit = try XCTUnwrap(results.first)
    XCTAssertTrue(try XCTUnwrap(trace.single().url).absoluteString.contains("C%2B%2B"))
    XCTAssertTrue(String(hit.snippet.characters).contains("C++"))
    XCTAssertEqual(hit.id, "\(fixtureThread):52")
  }

  func testWorkflowDescriptionCanFindACustomCommandButNotAnOfficialOne() async throws {
    let api = ChatHTTPFixture.api { req in
      try req.require("GET", "/api/workflows")
      return .init(
        body:
          #"[{"id":"a","name":"plan","description":"Morning forecast"},{"id":"b","name":"morning","official":{}}]"#
      )
    }
    let results = try await ChatSync(client: api.client).searchWorkflows()
    XCTAssertEqual(results.filter { $0.matches("morning") }.map(\.name), ["plan"])
  }

  func testResultsExcludeSharedConversationsTheDeviceCannotOpen() async throws {
    let api = ChatHTTPFixture.api { req in
      try req.require("GET", "/api/artifacts/catalog", query: ["keyword": "Trip", "limit": "25"])
      return .init(
        body:
          #"{"artifacts":[{"id":"a","kind":"shared-thread","title":"Trip"},{"id":"b","kind":"image","title":"Trip"}]}"#
      )
    }
    let matches = try await ChatSync(client: api.client).searchArtifacts(keyword: "Trip")
    XCTAssertEqual(matches.map(\.id), ["b"])
    XCTAssertEqual(matches.first?.kind, "image")
  }

  func testMovingAChatDuringMentionLookupCannotExposeAnotherProjectsFiles() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require(
        "GET", "/api/chat-threads/\(fixtureThread)/artifact-mention-candidates",
        query: ["keyword": "q4"])
      return .init(
        body: """
          {"projectId":"\(newThread)","artifacts":[{"id":"\(fixtureRun)","title":"q4","sourceChatThread":{"title":"Private"}}]}
          """)
    }
    let results = try await api.commands.artifacts.mentions(
      threadID: fixtureThread, projectID: deletedThread, keyword: "q4")
    XCTAssertTrue(results.isEmpty)
    XCTAssertEqual(try trace.single().httpMethod, "GET")
  }

  func testPreviewOnlyArchiveCannotBeExportedToFiles() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("GET", "/api/artifact-references/abcde12345.zip")
      return .init(
        body:
          #"{"url":"https://file.invalid/a","downloadUrl":"https://file.invalid/b","filename":"q.zip","contentType":"application/zip","downloadAllowed":false}"#
      )
    }
    let item = ChatArtifact(source: .reference("abcde12345.zip", fragment: ""), filename: "q.zip")
    let files = api.commands.artifacts
    let link = try await files.resolve(item)
    XCTAssertFalse(link.downloadAllowed)
    do {
      _ = try await files.download(link)
      XCTFail("Preview allowed export")
    } catch APIClientError.downloadFailed(let status) { XCTAssertEqual(status, 403) }
    XCTAssertEqual(trace.all.count, 1)
  }

  func testExpiredLoginNeverLeaksCredentialsToTheSnapshotStore() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("GET", "/signed")
      return .init(body: "{}")
    }
    let client = APIClient(
      baseURL: api.baseURL, clientVersion: api.clientVersion, session: api.session,
      bearerToken: { throw URLError(.userAuthenticationRequired) })
    let bytes = try await client.downloadSnapshot(api.baseURL.appendingPathComponent("signed"))
    XCTAssertEqual(bytes, Data("{}".utf8))
    let fetch = try trace.single()
    XCTAssertNil(fetch.value(forHTTPHeaderField: "Authorization"))
    XCTAssertNil(fetch.value(forHTTPHeaderField: "X-Client-Session-Id"))
  }

  func testAnInsecureRemoteSnapshotIsRejectedBeforeAnyDownload() async throws {
    let trace = RequestEvidence()
    let api = trace.server { _ in throw URLError(.unsupportedURL) }
    let link = try XCTUnwrap(URL(string: "http://files.invalid/download"))
    do {
      _ = try await api.client.downloadSnapshot(link)
      XCTFail("Cleartext transfer accepted")
    } catch APIClientError.invalidURL { XCTAssertTrue(trace.all.isEmpty) }
  }

  func testThrottledSearchExposesTheServerBackoffWithoutReissuingTheQuery() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("GET", "/api/chat/search", query: ["keyword": "tax"])
      var response = ChatHTTPResponse(status: 429, errorCode: "RATE_LIMITED", message: "Slow down")
      response.headers["Retry-After"] = "17"
      return response
    }
    do {
      _ = try await ChatSync(client: api.client).searchMessages(keyword: "tax")
      XCTFail("Throttle event ignored")
    } catch let error as APIClientError {
      XCTAssertEqual(error.retryAfter, 17)
      XCTAssertEqual(error.statusCode, 429)
    }
    XCTAssertEqual(trace.all.count, 1)
  }
}
