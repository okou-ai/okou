import { fileURLToPath } from "node:url";
import { assert, beforeAll, describe, expect, it } from "vitest";
import { fromJSONSchema, type core } from "zod";

import type { ComposerDraft } from "../../contracts/chat-threads";
import { feedContract, type SuggestionCard } from "../../contracts/feed";
import {
  readRuntimeApiSchemaDocument,
  type RuntimeApiSchemaDocument,
} from "../../runtime-api-schema/schema";
import {
  chatThreadDraftArtifactTransforms,
  threadComposerDraftArtifactTransforms,
  composerDraftArtifactTransforms,
} from "../artifact-mention-drafts";
import {
  feedListArtifactTransforms,
  feedSummaryArtifactTransforms,
  feedConsumeArtifactTransforms,
} from "../artifact-mentions";
import { selectClientResponseTransforms } from "../select";
import { iosResponseTransforms } from "../ios";
import { readIosSubmission } from "../../runtime-api-schema/ios-submission";
import type { ClientResponseTransform } from "../types";

const artifactId = "11111111-1111-4111-8111-111111111111";
const threadId = "22222222-2222-4222-8222-222222222222";
const projectId = "33333333-3333-4333-8333-333333333333";
const attachmentId = "44444444-4444-4444-8444-444444444444";
const draftUserMessage = {
  version: 1,
  parts: [
    { type: "text", text: "Compare " },
    { type: "artifact", artifactId, titleSnapshot: "Launch brief" },
    { type: "text", text: " with the earlier draft." },
    { type: "chat_thread", threadId, titleSnapshot: "Prior review" },
    { type: "project", projectId, nameSnapshot: "Launch" },
    {
      type: "file",
      fileId: attachmentId,
      filenameSnapshot: "notes.txt",
      contentType: "text/plain",
    },
    { type: "voice", clips: [{ fileId: attachmentId }] },
    { type: "source", kind: "slack", href: "https://slack.com/example" },
    { type: "additional_info", text: "Preserve this context." },
    {
      type: "feedback",
      quote: "A quoted passage",
      eventId: "event-1",
      range: { start: 2, end: 10 },
      source: {
        type: "artifact",
        fileId: attachmentId,
        filenameSnapshot: "notes.txt",
        artifactId,
      },
      note: [
        { type: "text", text: "Use " },
        { type: "artifact", artifactId, titleSnapshot: "Reference 📊" },
        { type: "chat_thread", threadId, titleSnapshot: "Discussion" },
        { type: "project", projectId, nameSnapshot: "Launch" },
        { type: "text", text: " instead." },
      ],
    },
  ],
} satisfies NonNullable<ComposerDraft["draftUserMessage"]>;
const draft: ComposerDraft = {
  draftUserMessage,
  draftAttachments: [
    {
      id: attachmentId,
      url: "https://cdn.example.com/notes.txt",
      filename: "notes.txt",
      contentType: "text/plain",
      size: 12,
    },
  ],
};
const projectedDraft: ComposerDraft = {
  ...draft,
  draftUserMessage: {
    version: 1,
    parts: [
      { type: "text", text: "Compare " },
      { type: "text", text: "[Artifact: Launch brief]" },
      ...draftUserMessage.parts.slice(2, -1),
      {
        type: "feedback",
        quote: "A quoted passage",
        eventId: "event-1",
        range: { start: 2, end: 10 },
        source: {
          type: "artifact",
          fileId: attachmentId,
          filenameSnapshot: "notes.txt",
          artifactId,
        },
        note: [
          { type: "text", text: "Use " },
          { type: "text", text: "[Artifact: Reference 📊]" },
          { type: "chat_thread", threadId, titleSnapshot: "Discussion" },
          { type: "project", projectId, nameSnapshot: "Launch" },
          { type: "text", text: " instead." },
        ],
      },
    ],
  },
};
const artifactOnlyDraft: ComposerDraft = {
  draftUserMessage: {
    version: 1,
    parts: [{ type: "artifact", artifactId, titleSnapshot: "Only reference" }],
  },
  draftAttachments: null,
};
const projectedArtifactOnlyDraft: ComposerDraft = {
  draftUserMessage: {
    version: 1,
    parts: [{ type: "text", text: "[Artifact: Only reference]" }],
  },
  draftAttachments: null,
};
const preset = {
  suggestion_id: artifactId,
  impression_id: projectId,
  option_id: "review",
  option_position: 1,
};
const suggestion: SuggestionCard = {
  id: artifactId,
  type: "suggestion",
  priority: 7,
  createdAt: "2026-12-01T00:00:00.000Z",
  updatedAt: "2026-12-02T00:00:00.000Z",
  expiresAt: "2026-12-10T00:00:00.000Z",
  customContextVersion: "a".repeat(64),
  consumeToken: "b".repeat(64),
  state: { status: "active", selectedOptionId: null, feedbacks: [] },
  content: {
    title: "Review the launch",
    rationale: "The brief changed",
    options: [
      {
        id: "review",
        label: "Review",
        description: "Compare the two drafts",
        threadId,
        draft,
      },
      {
        id: "reference",
        label: "Reference",
        description: "Use the reference",
        threadId: null,
        draft: artifactOnlyDraft,
      },
    ],
    customOption: {
      id: "custom",
      threadId,
      draft: {
        draftUserMessage: {
          version: 1,
          parts: [
            { type: "feedback", quote: "The launch brief changed", note: [] },
          ],
        },
        draftAttachments: null,
      },
    },
  },
};
const projectedSuggestion: SuggestionCard = {
  ...suggestion,
  content: {
    ...suggestion.content,
    options: suggestion.content.options.map((option) => {
      return {
        ...option,
        draft:
          option.id === "reference"
            ? projectedArtifactOnlyDraft
            : projectedDraft,
      };
    }),
  },
};
const event = {
  id: projectId,
  type: "event",
  sourceType: "platform-event",
  priority: 1,
  createdAt: "2026-12-01T00:00:00.000Z",
  updatedAt: "2026-12-01T00:00:00.000Z",
  expiresAt: null,
  state: { status: "active" },
  content: {
    eventType: "automation-disabled",
    automationId: artifactId,
    workflowId: projectId,
    workspaceId: "org_1",
    automationName: "Morning brief",
    disabledAt: "2026-12-01T00:00:00.000Z",
    consecutiveFailures: 5,
    recoveryScheduled: true,
  },
} as const;
const receipt = {
  id: suggestion.id,
  type: suggestion.type,
  priority: suggestion.priority,
  createdAt: suggestion.createdAt,
  updatedAt: suggestion.updatedAt,
  expiresAt: suggestion.expiresAt,
  content: null,
  state: {
    ...suggestion.state,
    status: "consumed",
    selectedOptionId: "review",
  },
};
const cases = [
  {
    name: "thread draft",
    transforms: chatThreadDraftArtifactTransforms,
    current: { ...draft, suggestionPreset: preset },
    expected: { ...projectedDraft, suggestionPreset: preset },
  },
  {
    name: "thread composer draft",
    transforms: threadComposerDraftArtifactTransforms,
    current: { ...draft, suggestionPreset: preset },
    expected: { ...projectedDraft, suggestionPreset: preset },
  },
  {
    name: "new-chat composer draft",
    transforms: composerDraftArtifactTransforms,
    current: draft,
    expected: projectedDraft,
  },
  {
    name: "feed list",
    transforms: feedListArtifactTransforms,
    current: {
      items: [suggestion, event],
      receipts: [receipt],
    },
    expected: {
      items: [projectedSuggestion, event],
      receipts: [receipt],
    },
  },
  {
    name: "feed summary",
    transforms: feedSummaryArtifactTransforms,
    current: { unreadCount: 2, hasUnread: true, firstItem: suggestion },
    expected: {
      unreadCount: 2,
      hasUnread: true,
      firstItem: projectedSuggestion,
    },
  },
  {
    name: "suggestion consume",
    transforms: feedConsumeArtifactTransforms,
    current: suggestion,
    expected: projectedSuggestion,
  },
];

let production: RuntimeApiSchemaDocument;
let submitted: RuntimeApiSchemaDocument;
beforeAll(async () => {
  [production, submitted] = await Promise.all([
    readRuntimeApiSchemaDocument(
      fileURLToPath(
        new URL(
          "./fixtures/artifact-mentions-production.json.gz",
          import.meta.url,
        ),
      ),
    ),
    readRuntimeApiSchemaDocument(
      fileURLToPath(
        new URL(
          "./fixtures/artifact-mentions-submitted-ios-0.73.0-252.json.gz",
          import.meta.url,
        ),
      ),
    ),
  ]);
});

function previousResponse(
  snapshot: RuntimeApiSchemaDocument,
  transform: ClientResponseTransform,
): core.JSONSchema.JSONSchema {
  const response = snapshot.routes.find((route) => {
    return (
      route.owner === transform.client &&
      route.method === transform.method &&
      route.path === transform.path
    );
  })?.responses[String(transform.status)];
  if (response?.kind !== "json-schema") {
    throw new Error(
      `Missing frozen ${transform.client} schema for ${transform.path}`,
    );
  }
  return response.schema;
}

it("keeps signed suggestions, receipts and reminder positions through both iOS feed transforms", async () => {
  // Exact iOS list and summary 200 schemas from runtime-api-schema-prod,
  // asset 944714405 (3.111.2, 2026-12-26). Retire with #60107.
  const previous = await readRuntimeApiSchemaDocument(
    fileURLToPath(
      new URL(
        "./fixtures/feed-credit-expiry-production.json.gz",
        import.meta.url,
      ),
    ),
  );
  const { snapshot, build } = await readIosSubmission(
    fileURLToPath(
      new URL("../../../ios-submission/build.json", import.meta.url),
    ),
  );
  function reminder(id: string, daysBeforeExpiry: 1 | 7) {
    return {
      ...event,
      id,
      content: {
        eventType: "purchased-credit-expiry",
        daysBeforeExpiry,
        creditExpiresAt: "2026-12-08T00:00:00.000Z",
        remainingCredits: 1000,
      },
    };
  }
  const lastDay = reminder(attachmentId, 1);
  const week = reminder(threadId, 7);
  const other = { ...event, id: "55555555-5555-4555-8555-555555555555" };
  const unread = { unreadCount: 3, hasUnread: true };

  for (const [route, current, expected] of [
    [
      feedContract.list,
      { items: [lastDay, suggestion, event, week, other], receipts: [receipt] },
      {
        items: [projectedSuggestion, event, other],
        receipts: [receipt],
        creditExpiryReminders: [
          { position: 0, item: lastDay },
          { position: 3, item: week },
        ],
      },
    ],
    [
      feedContract.summary,
      { ...unread, firstItem: lastDay },
      { ...unread, firstItem: null, firstCreditExpiryReminder: lastDay },
    ],
  ] as const) {
    const transforms = selectClientResponseTransforms({
      transforms: iosResponseTransforms,
      client: "iOS",
      version: build.version,
      method: route.method,
      path: route.path,
      status: 200,
    });
    const [first] = transforms;
    assert.isDefined(first);
    const original = fromJSONSchema(previousResponse(previous, first));
    expect(original.safeParse(current).success).toBe(false);
    const result = transforms.reduce<unknown>((body, entry) => {
      return entry.transform(body);
    }, current);
    expect(result).toStrictEqual(expected);
    expect(original.parse(result)).toStrictEqual(expected);
    expect(
      fromJSONSchema(previousResponse(snapshot, first)).parse(result),
    ).toStrictEqual(expected);
  }
});

it("limits the structured artifact opt-in to the two iOS composer reads", () => {
  for (const { transforms, current, expected } of cases) {
    const route = transforms[0];
    assert.isDefined(route);
    const composer =
      route.path === "/api/chat-drafts/composer" ||
      route.path === "/api/chat-threads/:id/composer-draft";
    for (const value of ["0", "1"]) {
      const selected = selectClientResponseTransforms({
        transforms,
        client: "iOS",
        version: "0.124.0",
        headers: new Headers({ "X-Okou-Draft-Artifacts": value }),
        method: route.method,
        path: route.path,
        status: route.status,
      });
      const result = selected.reduce<unknown>((body, entry) => {
        return entry.transform(body);
      }, current);
      expect(result).toStrictEqual(
        composer && value === "1" ? current : expected,
      );
    }
  }
});

describe.each(cases)(
  "artifact compatibility: $name",
  ({ transforms, current, expected }) => {
    it("preserves the message and unrelated fields in the frozen installed-reader shapes", () => {
      const original = structuredClone(current);
      for (const transform of transforms) {
        const snapshots = [production, submitted];
        const transformed = transform.transform(current);
        expect(transformed).toStrictEqual(expected);
        for (const snapshot of snapshots) {
          const schema = previousResponse(snapshot, transform);
          if (
            snapshot === submitted &&
            transform.path === feedContract.summary.path
          ) {
            // The current producer and production schema already require
            // unreadCount, which the submitted schema predates. Validate this
            // change's firstItem against its exact frozen schema; the complete
            // output equality above still protects unreadCount and every field.
            const firstItemSchema = schema.properties?.firstItem;
            if (firstItemSchema === undefined) {
              throw new Error("Missing submitted summary firstItem schema");
            }
            const previous = fromJSONSchema(firstItemSchema);
            const summary = feedContract.summary.responses[200];
            expect(
              previous.safeParse(summary.parse(current).firstItem).success,
            ).toBe(false);
            expect(
              previous.parse(summary.parse(transformed).firstItem),
            ).toStrictEqual(summary.parse(expected).firstItem);
          } else {
            const previous = fromJSONSchema(schema);
            expect(previous.safeParse(current).success).toBe(false);
            expect(previous.parse(transformed)).toStrictEqual(expected);
          }
        }
        expect(transform.transform(expected)).toStrictEqual(expected);
      }
      expect(current).toStrictEqual(original);
    });
  },
);

describe("artifact response validation", () => {
  it("rejects an invalid current artifact instead of masking it as compatible text", () => {
    for (const transform of composerDraftArtifactTransforms) {
      expect(() => {
        transform.transform({
          draftAttachments: null,
          draftUserMessage: {
            version: 1,
            parts: [
              {
                type: "artifact",
                artifactId: "invalid",
                titleSnapshot: "Brief",
              },
            ],
          },
        });
      }).toThrow();
    }
  });

  it("preserves empty drafts, empty feeds and platform events", () => {
    const emptyDraft = { draftUserMessage: null, draftAttachments: null };
    for (const transform of [
      ...chatThreadDraftArtifactTransforms,
      ...threadComposerDraftArtifactTransforms,
      ...composerDraftArtifactTransforms,
    ]) {
      expect(transform.transform(emptyDraft)).toStrictEqual(emptyDraft);
    }
    for (const body of [
      { unreadCount: 0, hasUnread: false },
      { unreadCount: 0, hasUnread: false, firstItem: null },
      { unreadCount: 1, hasUnread: true, firstItem: event },
    ]) {
      for (const transform of feedSummaryArtifactTransforms) {
        expect(transform.transform(body)).toStrictEqual(body);
      }
    }
    for (const body of [{ items: [] }, { items: [event] }]) {
      for (const transform of feedListArtifactTransforms) {
        expect(transform.transform(body)).toStrictEqual(body);
      }
    }
  });
});
