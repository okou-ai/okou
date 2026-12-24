import Foundation

public struct ComposerWorkflow: Decodable, Equatable, Identifiable, Sendable {
  public let id: String
  public let name: String
  public let displayName: String?
  public let description: String?
}

public struct ComposerSkill: Decodable, Equatable, Sendable {
  public enum Scope: String, Decodable, Sendable {
    case workspace, personal
  }

  public let name: String
  public let description: String?
  public let argumentHint: String?
  public let path: String
  public let scope: Scope
}

private struct ProjectSkills: Decodable {
  let projectId: String
  let skills: [ComposerSkill]
}

extension APIClient {
  public func composerWorkflows() async throws -> [ComposerWorkflow] {
    try await request("/api/workflows/for-composer")
  }

  public func composerSkills(projectID: String) async throws -> [ComposerSkill] {
    guard UUID(uuidString: projectID) != nil else { throw APIClientError.invalidURL }
    let result: ProjectSkills = try await request("/api/projects/\(projectID)/skills")
    guard result.projectId == projectID else { throw APIClientError.incompatibleData }
    return result.skills
  }
}
