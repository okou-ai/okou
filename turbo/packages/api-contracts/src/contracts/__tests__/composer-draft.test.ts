import { describe, expect, it } from "vitest";

import {
  readStoredDraftMessage,
  restoreDraftMessage,
} from "../../validators/chat-threads";
import {
  composerDraftRequestSchema,
  composerDraftResponseSchema,
} from "../composer-draft";

describe("composer draft contract", () => {
  it("accepts canonical composer draft responses", () => {
    const response = {
      draftUserMessage: {
        version: 1 as const,
        parts: [{ type: "text" as const, text: "Resume work" }],
      },
      draftAttachments: null,
    };

    expect(composerDraftResponseSchema.parse(response)).toStrictEqual(response);
  });

  it("reads computer names at the code point limit in the message and quote notes", () => {
    const deviceId = "11111111-1111-4111-8111-111111111111";
    const nameSnapshot = "a".repeat(119) + "🚀";
    const device = { type: "remote_device", deviceId, nameSnapshot };
    const stored = {
      version: 1,
      parts: [device, { type: "feedback", quote: "Review", note: [device] }],
    };
    const response = composerDraftResponseSchema.parse({
      ...readStoredDraftMessage(stored),
      draftAttachments: null,
    });
    const span = {
      type: "text",
      text: `@${nameSnapshot}`,
      remoteDeviceId: deviceId,
    };
    expect(response.draftUserMessage?.parts).toStrictEqual([
      span,
      { type: "feedback", quote: "Review", note: [span] },
    ]);
    expect(
      composerDraftResponseSchema.safeParse({
        draftUserMessage: {
          version: 1,
          parts: [{ ...span, text: `${span.text}x` }],
        },
        draftAttachments: null,
      }).success,
    ).toBe(false);
  });

  it("round trips named local Agent references in a draft and its feedback", () => {
    const target = {
      deviceId: crypto.randomUUID(),
      sessionName: "home-2",
    };
    const other = { ...target, deviceId: crypto.randomUUID() };
    const span = { type: "text", text: "@home-2" };
    const message = {
      version: 1,
      parts: [
        span,
        { type: "agent_session", ...target },
        {
          type: "feedback",
          quote: "Review",
          note: [{ type: "agent_session", ...other }],
        },
      ],
    };
    const draft = composerDraftResponseSchema.parse({
      ...readStoredDraftMessage(message),
      draftAttachments: null,
    });
    expect(draft.draftAgentSessions).toStrictEqual({
      "1": target,
      "2.0": other,
    });
    expect(draft.draftUserMessage?.parts).toStrictEqual([
      span,
      span,
      { type: "feedback", quote: "Review", note: [span] },
    ]);
    expect(restoreDraftMessage(draft)).toStrictEqual(message);
    expect(
      composerDraftResponseSchema.safeParse({
        ...draft,
        draftAgentSessions: { "2.0": { ...other, sessionName: "other" } },
      }).success,
    ).toBe(false);
  });

  it("preserves surrounding draft text without resolving an incomplete Agent target", () => {
    const text = { type: "text", text: "Check this" };
    const incomplete = {
      type: "local_agent",
      connectionId: crypto.randomUUID(),
      instanceId: crypto.randomUUID(),
    };
    const input = {
      version: 1,
      parts: [
        incomplete,
        text,
        { type: "feedback", quote: "Review", note: [text, incomplete] },
      ],
    };
    const expected = {
      version: 1,
      parts: [text, { type: "feedback", quote: "Review", note: [text] }],
    };
    expect(
      composerDraftRequestSchema.parse({ draftUserMessage: input })
        .draftUserMessage,
    ).toEqual(expected);
    expect(readStoredDraftMessage(input)).toEqual({
      draftUserMessage: expected,
    });
  });

  it("requires userMessage for non-empty composer drafts", () => {
    expect(
      composerDraftRequestSchema.safeParse({
        draftUserMessage: null,
        draftAttachments: null,
      }),
    ).toMatchObject({ success: true });
    expect(
      composerDraftRequestSchema.safeParse({
        draftUserMessage: null,
        draftAttachments: [
          {
            id: "draft-file",
            filename: "brief.md",
            contentType: "text/markdown",
            size: 42,
            url: "https://example.com/brief.md",
          },
        ],
      }),
    ).toMatchObject({
      success: false,
      error: {
        issues: [
          expect.objectContaining({
            path: ["draftUserMessage"],
          }),
        ],
      },
    });
  });
});
