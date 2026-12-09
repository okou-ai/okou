import { describe, expect, it } from "vitest";
import { buildComposerSlashWorkflows } from "../workflow-composer-domain.ts";
import {
  draftToEditorDoc,
  messageDocumentToDisplayText,
} from "../user-message-document-codec.ts";

describe("workspace skills and mention document codec", () => {
  it("merges workspace skills into slash suggestions with argument hints", () => {
    const rows = buildComposerSlashWorkflows(
      [
        {
          id: "wf-1",
          name: "pr-auto",
          displayName: "PR Auto",
          description: "Automate PR merge",
        },
      ],
      {
        workspaceId: "11111111-1111-4111-8111-111111111111",
        skills: [
          {
            name: "add-card-type",
            description: "Add card type from PRD",
            argumentHint: "[Feishu PRD URL]",
            path: ".claude/skills/add-card-type/SKILL.md",
            scope: "workspace",
          },
        ],
      },
    );

    expect(rows).toHaveLength(2);
    expect(rows[0]?.name).toBe("add-card-type");
    expect(rows[0]?.workspaceSkill?.argumentHint).toBe("[Feishu PRD URL]");
    expect(rows[1]?.name).toBe("pr-auto");
    expect(rows[1]?.workspaceSkill).toBeUndefined();
  });

  it("restores and displays workspace_skill and workspace_file parts", () => {
    const workspaceId = "11111111-1111-4111-8111-111111111111";
    const document = {
      version: 1 as const,
      parts: [
        {
          type: "workspace_skill" as const,
          workspaceId,
          name: "add-card-type",
          path: ".claude/skills/add-card-type/SKILL.md",
          scope: "workspace" as const,
        },
        { type: "text" as const, text: " check " },
        {
          type: "workspace_file" as const,
          workspaceId,
          path: "src/cards",
          entryKind: "directory" as const,
        },
      ],
    };

    expect(messageDocumentToDisplayText(document)).toBe(
      "/add-card-type check @src/cards",
    );

    const restored = draftToEditorDoc(document);
    expect(restored).not.toBeNull();
    const inlineNodes = restored?.content?.[0]?.content ?? [];
    expect(
      inlineNodes.map((node) => {
        return node.type;
      }),
    ).toStrictEqual(["workspaceSkillMention", "text", "workspaceFileMention"]);
  });
});
