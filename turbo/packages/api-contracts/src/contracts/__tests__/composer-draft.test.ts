import { describe, expect, it } from "vitest";

import {
  readStoredDraftMessage,
  restoreDraftMessage,
  userMessageDocumentSchema,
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
      draftUserMessage: readStoredDraftMessage(stored),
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

  it("round trips exact local Agent references in a draft and its feedback", () => {
    const target = {
      deviceId: crypto.randomUUID(),
      name: "home-2",
    };
    const agent = { type: "local_agent", ...target };
    const message = {
      version: 1,
      parts: [agent, { type: "feedback", quote: "Review", note: [agent] }],
    };
    const draft = composerDraftResponseSchema.parse({
      draftUserMessage: readStoredDraftMessage(message),
      draftAttachments: null,
    }).draftUserMessage;
    const span = { type: "text", text: "@Agent", agentSession: target };
    expect(draft?.parts).toStrictEqual([
      span,
      { type: "feedback", quote: "Review", note: [span] },
    ]);
    expect(restoreDraftMessage(draft)).toStrictEqual(message);
  });

  it("preserves unnamed legacy references as inert text", () => {
    const old = {
      type: "local_agent",
      connectionId: crypto.randomUUID(),
      instanceId: crypto.randomUUID(),
    };
    const span = { type: "text", text: "@Agent" };
    const previous = {
      connectionId: old.connectionId,
      instanceId: old.instanceId,
    };
    const draft = composerDraftResponseSchema.parse({
      draftUserMessage: {
        version: 1,
        parts: [{ ...span, localAgent: previous }],
      },
      draftAttachments: null,
    });
    expect(restoreDraftMessage(draft.draftUserMessage)?.parts).toStrictEqual([
      span,
    ]);
    expect(
      userMessageDocumentSchema.parse({ version: 1, parts: [old] }).parts,
    ).toStrictEqual([span]);
    expect(
      userMessageDocumentSchema.safeParse({
        version: 1,
        parts: [{ ...old, deviceId: old.connectionId, name: "home-2" }],
      }).success,
    ).toBe(false);
    expect(
      readStoredDraftMessage({
        version: 1,
        parts: [old, { type: "feedback", quote: "Build", note: [old] }],
      })?.parts,
    ).toStrictEqual([span, { type: "feedback", quote: "Build", note: [span] }]);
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
