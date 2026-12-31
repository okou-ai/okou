import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

private let projectsPath = "/api/projects/events"
private func baseline(_ req: URLRequest) throws -> ChatHTTPResponse {
  try req.require("GET", "/api/projects/snapshot")
  return .init(body: #"{"projects":[],"latestEventId":null,"latestSeqId":0}"#)
}

private func projectEvent(_ seq: Int, _ action: String, id: String = fixtureRun, fields: String)
  -> String
{
  """
  {"id":"\(eventIdentity(seq))","seqId":\(seq),"projectId":"\(id)","createdAt":"\(fixtureDate)","kind":"\(action)",\(fields)}
  """
}

@MainActor
final class ProjectContinuityTests: XCTestCase {
  func testPreviousProjectSnapshotRetainsTheFolderAfterUpgrade() throws {
    let archive = """
      {"id":"art","name":"Art","createdAt":0,"updatedAt":0,"connectionId":"\(newThread)","path":"/art"}
      """
    let project = try JSONDecoder().decode(ChatProject.self, from: Data(archive.utf8))
    XCTAssertEqual(project.deviceId, UUID(uuidString: newThread))
    XCTAssertEqual(project.path, "/art")
    let encoded = try JSONEncoder().encode(project)
    let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: encoded) as? [String: Any])
    XCTAssertNotNil(fields["deviceId"])
    XCTAssertNil(fields["connectionId"])
  }

  func testRenamingABoundFolderCannotSilentlySwitchTheRemoteDirectory() async throws {
    let files = CacheTestDirectory(owner: self)
    let trace = RequestEvidence()
    let api = trace.server { req in
      if req.url?.path != projectsPath { return try baseline(req) }
      let key =
        req.value(forHTTPHeaderField: "X-Okou-Device-Fields") == "1" ? "deviceId" : "connectionId"
      let create = projectEvent(
        4, "created", fields: "\"name\":\"Art\",\"\(key)\":\"\(newThread)\",\"path\":\"/art\""
      )
      let rename = projectEvent(8, "renamed", fields: #""name":"Design","path":"/forged""#)
      return try listEventsResponse(
        req, path: projectsPath, events: trace.all.count == 2 ? [create] : [create, rename])
    }
    let first = try await files.open(api).projectList()
    XCTAssertEqual(first.first?.name, "Art")
    let next = try await files.open(api).projectList()
    XCTAssertEqual(next.map(\.name), ["Design"])
    XCTAssertEqual(next.first?.deviceId, UUID(uuidString: newThread))
    XCTAssertEqual(next.first?.path, "/art")
    XCTAssertEqual(trace.all.compactMap { chatQueryValue("sinceSeqId", in: $0) }, ["0", "4"])
  }

  func testProjectRankingUsesTheServerOrderEvenAcrossPageBreaks() async throws {
    let api = ChatHTTPFixture.api { req in
      if req.url?.path != projectsPath { return try baseline(req) }
      return try listEventsResponse(
        req, path: projectsPath,
        events: [
          projectEvent(1, "created", fields: #""name":"First","sortOrder":"a1""#),
          projectEvent(3, "created", id: newThread, fields: #""name":"Second","sortOrder":"b1""#),
          projectEvent(4, "sort_updated", id: newThread, fields: #""sortOrder":"Z1""#)
        ], pageSize: 1)
    }
    let projects = try await ChatSync(client: api.client).projectList()
    XCTAssertEqual(projects.map(\.name), ["Second", "First"])
    XCTAssertEqual(projects.first?.sortOrder, "Z1")
  }

  func testARejectedProjectPageDoesNotPersistAHalfFinishedMove() async throws {
    let files = CacheTestDirectory(owner: self)
    let trace = RequestEvidence()
    let api = trace.server { req in
      if req.url?.path != projectsPath { return try baseline(req) }
      let create = projectEvent(1, "created", fields: #""name":"Photos""#)
      let missing = projectEvent(2, "renamed", id: newThread, fields: #""name":"Ghost""#)
      return try listEventsResponse(
        req, path: projectsPath, events: trace.all.count < 4 ? [create, missing] : [create],
        pageSize: 1)
    }
    do {
      _ = try await files.open(api).projectList()
      XCTFail("Rename without a project succeeded")
    } catch ChatError.invalidContract(let message) { XCTAssertTrue(message.contains("baseline")) }
    let restored = try await files.open(api).projectList()
    XCTAssertEqual(restored.map(\.name), ["Photos"])
    XCTAssertEqual(trace.all.compactMap { chatQueryValue("sinceSeqId", in: $0) }, ["0", "1", "0"])
  }

  func testCreatingAProjectFromAnOpenChatUsesOneRetryIdentityForBoth() async throws {
    let trace = RequestEvidence()
    let key = ChatProjects.operationID()
    let api = trace.server { req in
      try req.require("POST", "/api/projects")
      return try .init(json: [
        "id": key, "name": "Field notes", "createdAt": fixtureDate, "updatedAt": fixtureDate
      ])
    }
    let project = try await ChatProjects(client: api.client).create(
      name: "Field notes", eventID: key, fromThreadID: fixtureThread)
    let fields = try trace.single().fields()
    XCTAssertNil(fields["deviceId"])
    XCTAssertNil(fields["path"])
    XCTAssertEqual(fields["fromThreadId"]?.string, fixtureThread)
    XCTAssertEqual(fields["id"]?.string, project.id)
    XCTAssertEqual(fields["eventId"]?.string, project.id)
  }

  func testCreatingAndMovingIntoABoundProjectUsesOneRequest() async throws {
    let trace = RequestEvidence()
    let key = ChatProjects.operationID()
    let host = UUID()
    let connection = host.uuidString.lowercased()
    let path = "/Users/you/资料 + Test"
    let folder = try XCTUnwrap(ChatProjectFolder(deviceID: host, path: path))
    let api = trace.server { req in
      try req.require("POST", "/api/projects")
      return try .init(json: [
        "id": key, "name": "Notes", "createdAt": fixtureDate, "updatedAt": fixtureDate,
        "deviceId": connection, "path": path
      ])
    }
    let created = try await ChatProjects(client: api.client).create(
      name: "Notes", eventID: key, fromThreadID: fixtureThread, folder: folder)
    let fields = try trace.single().fields()
    XCTAssertEqual(fields["fromThreadId"]?.string, fixtureThread)
    XCTAssertEqual(fields["deviceId"]?.string, connection)
    XCTAssertEqual(fields["path"]?.string, path)
    XCTAssertEqual(created.deviceId, host)
    XCTAssertEqual(created.path, path)
  }

  func testMovingBackToTheInboxExplicitlyClearsMembership() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      try req.require("PUT", "/api/chat-threads/\(fixtureThread)/project")
      return .init(status: 204, body: "")
    }
    let id = ChatProjects.operationID()
    try await ChatProjects(client: api.client).move(
      threadID: fixtureThread, projectID: nil, eventID: id)
    let body = try trace.single().fields()
    XCTAssertEqual(body["projectId"], .null)
    XCTAssertEqual(body["eventId"]?.string, id)
  }
}
