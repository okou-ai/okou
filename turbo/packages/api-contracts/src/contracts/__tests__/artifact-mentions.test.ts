import { describe, expect, it } from "vitest";
import {
  chatEventsContract,
  chatThreadByIdContract,
  userMessageDocumentSchema,
} from "../chat-threads";
import { readStoredDraftMessage } from "../../validators/chat-threads";

const artifact = {
  type: "artifact",
  artifactId: "f18f2830-dff3-47ae-9046-551d85533aba",
  titleSnapshot: "Quarterly review",
} as const;

const userMessage = {
  version: 1,
  parts: [
    { type: "text", text: "Compare " },
    artifact,
    {
      type: "feedback",
      quote: "Updated forecast",
      note: [{ type: "text", text: "Use " }, artifact],
    },
  ],
};

describe("catalog artifact mention protocol", () => {
  it("preserves main and feedback references through sends and draft writes", () => {
    expect(
      chatEventsContract.send.body.parse({
        prompt: "Compare Quarterly review",
        hasTextContent: true,
        userMessage,
      }).userMessage,
    ).toStrictEqual(userMessage);
    expect(
      chatThreadByIdContract.patch.body.parse({
        draftUserMessage: userMessage,
      }).draftUserMessage,
    ).toStrictEqual(userMessage);
  });

  it("keeps known artifact parts while tolerating future stored discriminants", () => {
    expect(
      readStoredDraftMessage({
        version: 1,
        parts: [
          artifact,
          { type: "future_part", value: "ignored" },
          {
            type: "feedback",
            quote: "Updated forecast",
            note: [artifact, { type: "future_note", value: "ignored" }],
          },
        ],
      }).draftUserMessage,
    ).toStrictEqual({
      version: 1,
      parts: [
        artifact,
        { type: "feedback", quote: "Updated forecast", note: [artifact] },
      ],
    });
  });

  it("requires catalog identity and title without accepting client authority", () => {
    for (const part of [
      { ...artifact, artifactId: "file-id" },
      { ...artifact, titleSnapshot: "" },
      { ...artifact, fileId: "backing-file" },
      { ...artifact, projectId: "client-project" },
      { ...artifact, url: "https://example.com/signed-download" },
      { ...artifact, grant: "client-grant" },
    ]) {
      for (const parts of [
        [part],
        [{ type: "feedback", quote: "Updated forecast", note: [part] }],
      ]) {
        expect(
          userMessageDocumentSchema.safeParse({ version: 1, parts }).success,
        ).toBe(false);
        expect(() => {
          return readStoredDraftMessage({ version: 1, parts });
        }).toThrow();
      }
    }
  });
});
