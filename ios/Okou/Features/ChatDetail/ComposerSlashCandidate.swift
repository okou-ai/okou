import ChatData
import ChatDomain

/// A workflow inserts plain text. Only a selected skill carries project identity.
enum ComposerSlashCandidate: Equatable, Identifiable, Sendable {
  case workflow(ComposerWorkflow)
  case skill(ComposerSkill, projectID: String)

  var id: String {
    switch self {
    case .workflow(let workflow): workflow.id
    case .skill(let skill, let projectID):
      "workspace-skill:\(projectID):\(skill.scope.rawValue):\(skill.name):\(skill.path)"
    }
  }

  var name: String {
    switch self {
    case .workflow(let workflow): workflow.name
    case .skill(let skill, _): skill.name
    }
  }

  var description: String? {
    switch self {
    case .workflow(let workflow): workflow.description
    case .skill(let skill, _): skill.description ?? skill.argumentHint
    }
  }

  var reference: MessageJSON? {
    guard case .skill(let skill, let projectID) = self else { return nil }
    return .object([
      "type": .string("workspace_skill"), "workspaceId": .string(projectID),
      "name": .string(skill.name), "path": .string(skill.path),
      "scope": .string(skill.scope.rawValue)
    ])
  }
}
