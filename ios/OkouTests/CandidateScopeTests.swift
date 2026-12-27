import ChatData
import ChatDataTestSupport
import ChatDomain
import SwiftUI
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class CandidateScopeTests: XCTestCase {
  func testArchivedChatsStayInSearchWhileHiddenChatsStayOut() async throws {
    let fixture = MentionNavigationFixture()
    let workspace = try await fixture.workspace()
    defer { workspace.close() }
    let matches = workspace.mentionTestSource.suggestions(for: "plan")
    XCTAssertEqual(matches.map(\.referenceID), [MentionNavigationFixture.thread(31)])
    XCTAssertEqual(matches.first?.part["titleSnapshot"]?.string, "Archived plan")
  }

  func testPrefixMatchAcrossTypesBeatsAMidTitleMatchAndKeepsItsType() async throws {
    let fixture = MentionNavigationFixture()
    let workspace = try await fixture.workspace()
    defer { workspace.close() }
    let resource = ComposerMentionSuggestion(
      referenceID: storeThreadID, title: "Plan.xlsx", kind: .artifact)
    let matches = workspace.mentionTestSource.suggestions(for: "plan", artifacts: [resource])
    XCTAssertEqual(matches.first?.referenceID, storeThreadID)
    XCTAssertEqual(matches.first?.part["type"]?.string, "artifact")
    XCTAssertEqual(matches.last?.kind, .chat)
  }

  func testFolderFilePrecedesMatchingChatAndKeepsItsType() async throws {
    let fixture = MentionNavigationFixture()
    let workspace = try await fixture.workspace()
    defer { workspace.close() }
    let resource = ComposerMentionSuggestion(
      referenceID: storeThreadID, title: "Plan.xlsx", kind: .file)
    let matches = workspace.mentionTestSource.suggestions(for: "plan", files: [resource])
    XCTAssertEqual(matches.first?.referenceID, storeThreadID)
    XCTAssertEqual(matches.first?.part["type"]?.string, "workspace_file")
    XCTAssertEqual(matches.last?.kind, .chat)
  }

  func testWrongProjectSkillsCannotLeakIntoAnOtherwiseAvailableWorkflowList() async throws {
    let fixture = AttachmentFlowFixture(
      workflows: { _ in .init(body: #"[{"id":"w1","name":"lunch"}]"#) },
      projectSkills: { req in
        guard req.url?.path == "/api/projects/\(storeThreadID)/skills" else {
          throw URLError(.unsupportedURL)
        }
        return .init(
          body: """
            {"projectId":"\(storeRunID)","skills":[{"name":"private","scope":"workspace","path":"./internal"}]}
            """)
      })
    var reported: [Error] = []
    let source = ComposerWorkflowSource(
      client: fixture.http.client, didFail: { reported.append($0) })
    defer { source.close() }
    let result = try await source.load(projectID: storeThreadID)
    XCTAssertEqual(result.values.map(\.name), ["lunch"])
    XCTAssertEqual(result.unavailable, .skills(storeThreadID))
    XCTAssertEqual(reported.count, 1)
  }

  func testAnUnboundDesktopFolderDoesNotHideAvailableCommands() async throws {
    let fixture = AttachmentFlowFixture(
      workflows: { _ in .init(body: #"[{"id":"w2","name":"index"}]"#) },
      projectSkills: { req in
        guard req.url?.path == "/api/projects/\(storeRunID)/skills" else {
          throw URLError(.unsupportedURL)
        }
        return .init(status: 404, errorCode: "NOT_FOUND", message: "Folder detached")
      })
    let source = ComposerWorkflowSource(
      client: fixture.http.client, didFail: { XCTFail($0.localizedDescription) })
    defer { source.close() }
    let catalog = try await source.load(projectID: storeRunID)
    XCTAssertEqual(catalog.values.map(\.name), ["index"])
    XCTAssertNil(catalog.unavailable)
  }
}
