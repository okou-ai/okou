import { randomUUID } from "node:crypto";
import type { SuggestionCreate } from "@okouai/api-contracts/contracts/feed";

export function suggestionDraft(text: string) {
  return {
    draftUserMessage: {
      version: 1 as const,
      parts: [{ type: "text" as const, text }],
    },
    draftAttachments: null,
  };
}

export function buildSuggestion(
  overrides: {
    readonly id?: string;
    readonly priority?: number;
    readonly title?: string;
    readonly rationale?: string;
    readonly expiresAt?: string;
    readonly threadId?: string | null;
    readonly quote?: string;
    readonly options?: SuggestionCreate["content"]["options"];
  } = {},
): SuggestionCreate {
  const threadId = overrides.threadId ?? null;
  return {
    id: overrides.id ?? randomUUID(),
    type: "suggestion",
    priority: overrides.priority ?? 0,
    ...(overrides.expiresAt === undefined
      ? {}
      : { expiresAt: overrides.expiresAt }),
    content: {
      title: overrides.title ?? "Review launch readiness",
      rationale: overrides.rationale ?? "Release tasks need review",
      options: overrides.options ?? [
        {
          id: "review",
          label: "Review checklist",
          description: "Inspect the current launch checklist",
          threadId,
          draft: suggestionDraft("Review the current launch checklist"),
        },
      ],
      customOption: {
        id: "custom",
        threadId: null,
        draft: {
          draftUserMessage: {
            version: 1,
            parts: [
              {
                type: "feedback",
                quote:
                  overrides.quote ??
                  "Background facts for the launch readiness check.",
                note: [],
              },
            ],
          },
          draftAttachments: null,
        },
      },
    },
  };
}
