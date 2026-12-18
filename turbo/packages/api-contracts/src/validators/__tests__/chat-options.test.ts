import { describe, expect, it } from "vitest";

import {
  CHAT_OPTIONS_MAX_URL_BYTES,
  CHAT_OPTIONS_PATH_PREFIX,
  ChatOptionsUrlTooLongError,
  buildChatOptionsActionUrl,
  chatOptionsSpecSchema,
  formatChatOptionsSelectionMessage,
  parseChatOptionsActionUrlParts,
  parseChatOptionsSelectionMessage,
  resolveChatOptionsPrefillText,
  type ChatOptionsPayload,
  type ChatOptionsSpec,
} from "../chat-options";

const ORIGIN = "https://app.okou.ai";
const REQUEST_ID = "75000000-0000-4000-8000-000000000001";
const THREAD_ID = "550e8400-e29b-41d4-a716-446655440001";

function validSpec(): ChatOptionsSpec {
  return {
    title: "Report structure",
    note: "Highlighted parts adapt to your source data.",
    options: [
      {
        id: "executive",
        label: "Executive brief",
        description: "Lead with conclusions and key metrics.",
        preview:
          "**{{Title}}**\n\n- Key takeaway: {{Main finding}}\n- Next step: {{Recommended action}}",
      },
      {
        id: "deep-dive",
        label: "Deep dive",
        preview: "1. Context\n2. {{Detailed analysis}}\n3. Recommendations",
      },
    ],
    actions: [
      {
        type: "prefill",
        label: "Adjust this plan",
        text: "For {{option}}, please adjust: ",
      },
      { type: "confirm", label: "Generate report" },
    ],
  };
}

function validPayload(): ChatOptionsPayload {
  return {
    v: 1,
    ...validSpec(),
  };
}

describe("chatOptionsSpecSchema", () => {
  it("accepts a valid 4-field spec and omits blank optional fields", () => {
    const parsed = chatOptionsSpecSchema.parse({
      title: "  Outreach plan  ",
      note: "   ",
      options: [
        {
          id: "direct",
          label: "Direct note",
          description: "  ",
          preview: "Hi {{First name}}, quick question.",
        },
      ],
      actions: [{ type: "confirm", label: "Use this draft" }],
    });

    expect(parsed).toEqual({
      title: "Outreach plan",
      note: undefined,
      options: [
        {
          id: "direct",
          label: "Direct note",
          description: undefined,
          preview: "Hi {{First name}}, quick question.",
        },
      ],
      actions: [{ type: "confirm", label: "Use this draft" }],
    });
  });

  it("rejects unknown top-level fields such as recommended", () => {
    const result = chatOptionsSpecSchema.safeParse({
      ...validSpec(),
      recommended: "value-first",
    });
    expect(result.success).toBe(false);
  });

  it("rejects blank title, empty or >6 options, duplicate option ids, and blank preview", () => {
    expect(
      chatOptionsSpecSchema.safeParse({ ...validSpec(), title: "   " }).success,
    ).toBe(false);

    expect(
      chatOptionsSpecSchema.safeParse({ ...validSpec(), options: [] }).success,
    ).toBe(false);

    const sevenOptions = Array.from({ length: 7 }, (_, index) => {
      return {
        id: `opt-${index + 1}`,
        label: `Option ${index + 1}`,
        preview: `Preview ${index + 1}`,
      };
    });
    expect(
      chatOptionsSpecSchema.safeParse({ ...validSpec(), options: sevenOptions })
        .success,
    ).toBe(false);

    expect(
      chatOptionsSpecSchema.safeParse({
        ...validSpec(),
        options: [
          { id: "dup", label: "A", preview: "Preview A" },
          { id: "dup", label: "B", preview: "Preview B" },
        ],
      }).success,
    ).toBe(false);

    expect(
      chatOptionsSpecSchema.safeParse({
        ...validSpec(),
        options: [{ id: "blank", label: "Blank", preview: "  \n\t " }],
      }).success,
    ).toBe(false);
  });

  it("enforces actions rules: 1-2 items, unique types, must include confirm, valid prefill text, non-empty labels", () => {
    expect(
      chatOptionsSpecSchema.safeParse({ ...validSpec(), actions: [] }).success,
    ).toBe(false);

    expect(
      chatOptionsSpecSchema.safeParse({
        ...validSpec(),
        actions: [
          { type: "prefill", label: "Only prefill", text: "Adjust {{option}}" },
        ],
      }).success,
    ).toBe(false);

    expect(
      chatOptionsSpecSchema.safeParse({
        ...validSpec(),
        actions: [
          { type: "confirm", label: "First" },
          { type: "confirm", label: "Second" },
        ],
      }).success,
    ).toBe(false);

    expect(
      chatOptionsSpecSchema.safeParse({
        ...validSpec(),
        actions: [
          { type: "prefill", label: "First", text: "Adjust A" },
          { type: "prefill", label: "Second", text: "Adjust B" },
        ],
      }).success,
    ).toBe(false);

    expect(
      chatOptionsSpecSchema.safeParse({
        ...validSpec(),
        actions: [
          { type: "prefill", label: "   ", text: "Adjust {{option}}" },
          { type: "confirm", label: "Generate report" },
        ],
      }).success,
    ).toBe(false);

    expect(
      chatOptionsSpecSchema.safeParse({
        ...validSpec(),
        actions: [
          { type: "prefill", label: "Adjust this plan", text: "   " },
          { type: "confirm", label: "Generate report" },
        ],
      }).success,
    ).toBe(false);

    expect(
      chatOptionsSpecSchema.safeParse({
        ...validSpec(),
        actions: [
          { type: "prefill", label: "Adjust this plan" },
          { type: "confirm", label: "Generate report" },
        ],
      }).success,
    ).toBe(false);

    expect(
      chatOptionsSpecSchema.safeParse({
        ...validSpec(),
        actions: [
          { type: "confirm", label: "Generate report", text: "unexpected" },
        ],
      }).success,
    ).toBe(false);
  });
});

describe("buildChatOptionsActionUrl & parseChatOptionsActionUrlParts", () => {
  it("round-trips a valid URL and terminates query parameters with lowercase threadId", () => {
    const serialized = buildChatOptionsActionUrl({
      origin: ORIGIN,
      requestId: REQUEST_ID.toUpperCase(),
      threadId: THREAD_ID.toUpperCase(),
      payload: validPayload(),
    });

    const url = new URL(serialized);
    expect(url.pathname).toBe(`${CHAT_OPTIONS_PATH_PREFIX}/${REQUEST_ID}`);
    expect([...url.searchParams.keys()]).toEqual(["payload", "threadId"]);
    expect(serialized.endsWith(`threadId=${THREAD_ID}`)).toBe(true);

    const parsed = parseChatOptionsActionUrlParts(url, serialized);
    expect(parsed).toMatchObject({
      requestId: REQUEST_ID,
      threadId: THREAD_ID,
      payload: validPayload(),
    });
  });

  it("throws ChatOptionsUrlTooLongError when serialized URL exceeds max byte limit", () => {
    const hugePreview = "x".repeat(3500);
    const payload: ChatOptionsPayload = {
      v: 1,
      title: "Too large",
      options: [
        { id: "a", label: "A", preview: hugePreview },
        { id: "b", label: "B", preview: hugePreview },
        { id: "c", label: "C", preview: hugePreview },
      ],
      actions: [{ type: "confirm", label: "Confirm" }],
    };

    expect(() => {
      buildChatOptionsActionUrl({
        origin: ORIGIN,
        requestId: REQUEST_ID,
        threadId: THREAD_ID,
        payload,
      });
    }).toThrow(ChatOptionsUrlTooLongError);
  });

  it("rejects tampered, oversized, or structurally invalid URLs", () => {
    const valid = buildChatOptionsActionUrl({
      origin: ORIGIN,
      requestId: REQUEST_ID,
      threadId: THREAD_ID,
      payload: validPayload(),
    });

    const withHash = `${valid}#frag`;
    expect(
      parseChatOptionsActionUrlParts(new URL(withHash), withHash),
    ).toBeNull();

    const withExtraParam = `${valid}&extra=1`;
    expect(
      parseChatOptionsActionUrlParts(new URL(withExtraParam), withExtraParam),
    ).toBeNull();

    const withSpace = ` ${valid}`;
    expect(
      parseChatOptionsActionUrlParts(new URL(valid), withSpace),
    ).toBeNull();

    const withCreds = valid.replace("https://", "https://user:pass@");
    expect(
      parseChatOptionsActionUrlParts(new URL(withCreds), withCreds),
    ).toBeNull();

    const withControl = `${valid}\u0007`;
    expect(
      parseChatOptionsActionUrlParts(new URL(valid), withControl),
    ).toBeNull();

    const oversized = `${ORIGIN}${CHAT_OPTIONS_PATH_PREFIX}/${REQUEST_ID}?payload=${"a".repeat(CHAT_OPTIONS_MAX_URL_BYTES)}&threadId=${THREAD_ID}`;
    expect(
      parseChatOptionsActionUrlParts(new URL(oversized), oversized),
    ).toBeNull();
  });
});

describe("chat options selection & prefill formatting", () => {
  it("round-trips selection messages and rejects mismatched requestIds", () => {
    const message = formatChatOptionsSelectionMessage({
      requestId: REQUEST_ID,
      title: "Report structure",
      optionId: "executive",
      optionLabel: "Executive brief",
    });

    expect(message).toContain(
      'Selected "Executive brief" for "Report structure".',
    );
    expect(parseChatOptionsSelectionMessage(message, REQUEST_ID)).toEqual({
      requestId: REQUEST_ID,
      optionId: "executive",
      optionLabel: "Executive brief",
    });
    expect(
      parseChatOptionsSelectionMessage(
        message,
        "75000000-0000-4000-8000-000000000099",
      ),
    ).toBeNull();
  });

  it("replaces {{option}} placeholders when resolving prefill text", () => {
    expect(
      resolveChatOptionsPrefillText(
        "For {{option}}, adjust {{option}}: ",
        "Executive brief",
      ),
    ).toBe("For Executive brief, adjust Executive brief: ");
    expect(
      resolveChatOptionsPrefillText("Ask a follow-up question", "Deep dive"),
    ).toBe("Ask a follow-up question");
  });
});
