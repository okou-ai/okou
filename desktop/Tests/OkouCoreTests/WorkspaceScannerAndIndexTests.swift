import Foundation
import OkouCore
import Testing

@Suite("Workspace Skill Scanner & File Index")
struct WorkspaceScannerAndIndexTests {
  @Test("Scans workspace skills across Claude Code, Codex, and Antigravity conventions")
  func scansWorkspaceSkills() throws {
    let tempDir = FileManager.default.temporaryDirectory
      .appendingPathComponent("okou-skill-scan-\(UUID().uuidString)")
    defer { try? FileManager.default.removeItem(at: tempDir) }

    let fm = FileManager.default
    try fm.createDirectory(at: tempDir.appendingPathComponent(".git"), withIntermediateDirectories: true)

    // Claude Code skill with argument-hint
    let claudeSkillDir = tempDir.appendingPathComponent(".claude/skills/add-card-type")
    try fm.createDirectory(at: claudeSkillDir, withIntermediateDirectories: true)
    try """
    ---
    name: add-card-type
    description: Add a new card type from PRD
    argument-hint: "[Feishu PRD URL]"
    ---
    # Instructions
    """.write(to: claudeSkillDir.appendingPathComponent("SKILL.md"), atomically: true, encoding: .utf8)

    // Claude Code legacy command
    let commandsDir = tempDir.appendingPathComponent(".claude/commands")
    try fm.createDirectory(at: commandsDir, withIntermediateDirectories: true)
    try """
    ---
    description: Deploy release
    ---
    Deploy steps
    """.write(to: commandsDir.appendingPathComponent("deploy.md"), atomically: true, encoding: .utf8)

    // Shared .agents/skills (Codex + Antigravity)
    let agentsSkillDir = tempDir.appendingPathComponent(".agents/skills/db-check")
    try fm.createDirectory(at: agentsSkillDir, withIntermediateDirectories: true)
    try """
    ---
    name: db-check
    description: Inspect schema
    ---
    """.write(to: agentsSkillDir.appendingPathComponent("SKILL.md"), atomically: true, encoding: .utf8)

    // Hidden user-invocable: false skill must be excluded
    let hiddenSkillDir = tempDir.appendingPathComponent(".claude/skills/internal-only")
    try fm.createDirectory(at: hiddenSkillDir, withIntermediateDirectories: true)
    try """
    ---
    name: internal-only
    user-invocable: false
    ---
    """.write(to: hiddenSkillDir.appendingPathComponent("SKILL.md"), atomically: true, encoding: .utf8)

    let scanner = WorkspaceSkillScanner(home: tempDir)
    let result = scanner.scanWorkspaceSkills(workspacePath: tempDir.path)

    #expect(result.skills.map(\.name) == ["add-card-type", "db-check", "deploy"])
    let cardSkill = result.skills.first { $0.name == "add-card-type" }
    #expect(cardSkill?.argumentHint == "[Feishu PRD URL]")
    #expect(cardSkill?.path == ".claude/skills/add-card-type/SKILL.md")
    #expect(!result.hash.isEmpty)
  }

  @Test("File index returns both files and derived parent directories")
  func indexesFilesAndDirectories() async throws {
    let tempDir = FileManager.default.temporaryDirectory
      .appendingPathComponent("okou-file-index-\(UUID().uuidString)")
    defer { try? FileManager.default.removeItem(at: tempDir) }

    let fm = FileManager.default
    let nested = tempDir.appendingPathComponent("src/components")
    try fm.createDirectory(at: nested, withIntermediateDirectories: true)
    try "export const a = 1;\n".write(
      to: nested.appendingPathComponent("CardEditor.tsx"),
      atomically: true,
      encoding: .utf8
    )

    let index = WorkspaceFileIndex(maxFiles: 100, maxCachedWorkspaces: 2)
    let result = await index.search(workspacePath: tempDir.path, query: "components", limit: 10)
    #expect(result.truncated == false)
    #expect(result.items.contains(where: { $0.path == "src/components" && $0.kind == "directory" }))
    #expect(result.items.contains(where: { $0.path == "src/components/CardEditor.tsx" && $0.kind == "file" }))
    await index.stopAll()
  }
}
