import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { searchCommand } from "../index";

describe("okou search --source agent-session", () => {
  const mockConsoleLog = vi.spyOn(console, "log").mockImplementation(() => {});

  beforeEach(() => {
    searchCommand.setOptionValue("source", []);
  });

  afterEach(() => {
    mockConsoleLog.mockClear();
  });

  it("prints local agent session locations and the analysis query", async () => {
    await searchCommand.parseAsync([
      "node",
      "okou",
      "find the failed tool call",
      "--source",
      "agent-session",
    ]);

    const output = mockConsoleLog.mock.calls.flat().join("\n");
    expect(output).toContain(
      "/home/user/.claude/projects/-home-user-workspace/",
    );
    expect(output).toContain("/home/user/.codex/sessions/");
    expect(output).toContain("/home/user/.grok/okou-session.jsonl");
    expect(output).toContain(
      "/home/user/.gemini/antigravity-cli/conversations/<session-id>.db",
    );
    expect(output).toContain(
      "/home/user/.gemini/antigravity-cli/brain/<session-id>/.system_generated/logs/transcript.jsonl",
    );
    expect(output).toContain("Persisted SQLite conversation DB");
    expect(output).toContain("Same-sandbox readable JSONL transcript");
    expect(output).toContain(
      "A single thread may use Claude Code, Codex, Antigravity, and Grok across turns.",
    );
    expect(output).toContain("not searched automatically");
    expect(output).toContain("remote history is not fetched here");
    expect(output).toContain("find the failed tool call");
  });
});
