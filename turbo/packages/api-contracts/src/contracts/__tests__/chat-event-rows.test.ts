import { describe, expect, it } from "vitest";
import {
  CHAT_EVENT_CONTEXT_TYPES,
  CHAT_EVENT_TYPES,
  type ChatEventType,
} from "../chat-events";
import {
  chatEventFromRow,
  projectRunFailureRow,
} from "../chat-event-row-projection";
import {
  CHAT_RUN_TRANSIENT_ERROR_MESSAGE,
  CHAT_RUN_USAGE_LIMIT_MESSAGE,
} from "../errors";
import { chatEventRowSchema, type ChatEventRow } from "../chat-event-rows";
import { CURRENT_CHAT_EVENT_SCHEMA_VERSION } from "../chat-event-schema-version";
import {
  chatEventResponse,
  chatEventSchema,
  chatThreadEventsContract,
} from "../chat-threads";

const CREATED_AT = "2026-08-08T10:00:00.000Z";

describe("structured Run failure presentation", () => {
  it.each([
    [undefined, CHAT_RUN_TRANSIENT_ERROR_MESSAGE],
    ["future_reason", CHAT_RUN_TRANSIENT_ERROR_MESSAGE],
    ["usage_limit", CHAT_RUN_USAGE_LIMIT_MESSAGE],
  ] as const)(
    "presents reason %s without mutating retained archive data",
    (failureReason, expected) => {
      const row = canonicalRow({
        eventType: "run.failed",
        runId: "run-1",
        runEventId: "event-1",
        runEventSequenceNumber: 9,
        failureReason,
        payload: {
          content: "retained diagnostic",
          error: "retained diagnostic",
        },
      });
      const original = JSON.stringify(row);
      const displayed = chatEventFromRow(row);
      expect(displayed).toMatchObject({
        id: row.id,
        seqId: row.seqId,
        runId: row.runId,
        runEventId: row.runEventId,
        sequenceNumber: 9,
        createdAt: CREATED_AT,
        content: expected,
        failureReason:
          failureReason === "usage_limit" ? "usage_limit" : "unknown",
      });
      expect(displayed).not.toHaveProperty("error");
      expect(JSON.stringify(row)).toBe(original);
    },
  );

  it("accepts Run failures without diagnostics and keeps ordinary output errors", () => {
    const failed = canonicalRow({
      eventType: "run.failed",
      runId: "run-1",
      failureReason: "usage_limit",
      payload: null,
    });
    expect(chatEventFromRow(failed)).toMatchObject({
      content: CHAT_RUN_USAGE_LIMIT_MESSAGE,
      failureReason: "usage_limit",
    });
    const cancelled = canonicalRow({
      eventType: "run.cancelled",
      runId: "run-1",
      payload: {
        content: "private cancellation detail",
        error: "Stopped by user",
      },
    });
    expect(chatEventFromRow(cancelled)).toMatchObject({
      content: "Run cancelled",
    });
    expect(chatEventFromRow(cancelled)).not.toHaveProperty("error");
    const output = projectableRow("output.error");
    expect(chatEventFromRow(output)).toHaveProperty("error", "output error");
  });
});

function canonicalRow(
  overrides: Readonly<Record<string, unknown>>,
): ChatEventRow {
  return chatEventRowSchema.parse({
    id: "00000000-0000-4000-8000-000000000003",
    chatThreadId: "00000000-0000-4000-8000-000000000002",
    runId: null,
    revokesEventId: null,
    eventType: "output.message",
    payload: null,
    contextType: null,
    contextId: null,
    runEventSequenceNumber: null,
    runEventId: null,
    seqId: 2,
    createdAt: CREATED_AT,
    ...overrides,
  });
}

function projectableRow(eventType: ChatEventType): ChatEventRow {
  const runId = "00000000-0000-4000-8000-000000000013";
  const revokesEventId = "00000000-0000-4000-8000-000000000014";
  const userMessage = {
    version: 1,
    parts: [{ type: "text", text: eventType }],
  };
  const variants: Record<ChatEventType, Readonly<Record<string, unknown>>> = {
    "input.prompt": { payload: { userMessage }, contextType: "web" },
    "input.automation": {
      payload: { userMessage },
      contextType: "automation",
      contextId: "00000000-0000-4000-8000-000000000015",
    },
    "input.budget": { payload: { userMessage }, contextType: "web" },
    "input.rejected": {
      payload: { userMessage, error: "rejected" },
      contextType: "web",
    },
    "output.message": {
      payload: {
        content:
          "  > Quoted text\n\n`value < limit` and **bold**\n<div>HTML</div>\n",
      },
    },
    "output.error": {
      payload: { content: "display error", error: "output error" },
    },
    "run.completed": { runId },
    "run.failed": {
      runId,
      payload: { content: "failed", error: "runner error" },
    },
    "run.cancelled": { runId, payload: { error: "cancelled" } },
    "control.interrupt": { runId },
    "control.revoke": { revokesEventId },
    "usage.recorded": {
      runId,
      payload: {
        usage: {
          version: 1,
          totalCredits: 1,
          settledAt: CREATED_AT,
          breakdown: [],
        },
      },
    },
  };
  return canonicalRow({ eventType, ...variants[eventType] });
}

function projectableRowWith(
  eventType: ChatEventType,
  overrides: Readonly<Record<string, unknown>>,
): unknown {
  return {
    ...(JSON.parse(JSON.stringify(projectableRow(eventType))) as object),
    ...overrides,
  };
}

describe("canonical chat event row schema", () => {
  it("accepts canonical rows", () => {
    const row = canonicalRow({ payload: { content: "canonical" } });
    expect(
      chatEventRowSchema.parse(JSON.parse(JSON.stringify(row))),
    ).toStrictEqual(row);
  });

  it("preserves canonical multi-leaf payloads and nested JSON nulls", () => {
    const row = canonicalRow({
      payload: {
        content: "historical content",
        userMessage: {
          version: 1,
          parts: [{ type: "text", text: "historical input" }],
          nestedProbe: { value: null },
        },
        error: "historical error",
        usage: {
          version: 1,
          totalCredits: 4,
          settledAt: CREATED_AT,
          breakdown: [],
        },
      },
    });
    const parsed = chatEventRowSchema.parse(JSON.parse(JSON.stringify(row)));
    expect(parsed).toStrictEqual(row);
    expect(parsed.payload).toHaveProperty(
      "userMessage.nestedProbe.value",
      null,
    );
  });
});

describe("chat event row context", () => {
  it("accepts only the catalog context types", () => {
    for (const contextType of CHAT_EVENT_CONTEXT_TYPES) {
      expect(
        chatEventRowSchema.safeParse(
          projectableRowWith("input.prompt", { contextType }),
        ).success,
      ).toBe(true);
    }
    expect(
      chatEventRowSchema.safeParse(
        projectableRowWith("output.message", { contextType: "calendar" }),
      ).success,
    ).toBe(false);
  });

  it("requires a context type on every input row", () => {
    for (const eventType of [
      "input.prompt",
      "input.automation",
      "input.budget",
      "input.rejected",
    ] as const) {
      expect(
        chatEventRowSchema.safeParse(
          projectableRowWith(eventType, { contextType: null }),
        ).success,
      ).toBe(false);
    }
    expect(
      chatEventRowSchema.safeParse(
        projectableRowWith("output.message", { contextType: null }),
      ).success,
    ).toBe(true);
  });
});

describe("Chat Event Raw Event cursor contract", () => {
  it("allows only a cold start or a paired positive cursor", () => {
    const querySchema = chatThreadEventsContract.rows.query;
    expect(querySchema.safeParse({ sinceSeqId: 0 }).success).toBeTruthy();
    expect(
      querySchema.safeParse({
        sinceSeqId: 9,
        sinceEventId: "00000000-0000-4000-8000-000000000009",
      }).success,
    ).toBeTruthy();
    expect(querySchema.safeParse({ sinceSeqId: 9 }).success).toBeFalsy();
    expect(
      querySchema.safeParse({
        sinceSeqId: 0,
        sinceEventId: "00000000-0000-4000-8000-000000000009",
      }).success,
    ).toBeFalsy();
  });
});

describe("Chat Event versioned read contract", () => {
  it("requires the Snapshot terminal event ID", () => {
    expect(CURRENT_CHAT_EVENT_SCHEMA_VERSION).toBe(9);
    const snapshotResponse = {
      url: "https://example.com/snapshot.ndjson.gz",
      expiresInSeconds: 900,
      lastSeqId: 9,
    };
    expect(
      chatThreadEventsContract.snapshot.responses[200].safeParse(
        snapshotResponse,
      ).success,
    ).toBe(false);
    expect(
      chatThreadEventsContract.snapshot.responses[200].safeParse({
        ...snapshotResponse,
        lastEventId: "00000000-0000-4000-8000-000000000009",
      }).success,
    ).toBe(true);
  });
});

describe("canonical row projection preserves the public ChatEvent contract", () => {
  it("preserves a public personal-account balance reason without reintroducing diagnostics", () => {
    const row = canonicalRow({
      eventType: "run.failed",
      runId: "00000000-0000-4000-8000-000000000013",
      failureReason: "provider_insufficient_credits",
      payload: {
        content: "Private balance details",
        error: "Private balance details",
      },
    });
    expect(chatEventFromRow(row)).toMatchObject({
      failureReason: "provider_insufficient_credits",
      content: "Your connected subscription account has insufficient balance.",
    });
  });

  it("projects retained failure text without mutating archived rows or unrelated output", () => {
    const diagnostic =
      "Private provider response https://private.invalid/token";
    const row = canonicalRow({
      eventType: "run.failed",
      runId: "00000000-0000-4000-8000-000000000013",
      failureReason: "future_reason",
      payload: { content: diagnostic, error: diagnostic },
    });
    const original = JSON.stringify(row);
    const projected = projectRunFailureRow(row);
    expect(projected).toMatchObject({
      id: row.id,
      runId: row.runId,
      seqId: row.seqId,
      createdAt: row.createdAt,
      failureReason: "unknown",
      payload: {
        content: CHAT_RUN_TRANSIENT_ERROR_MESSAGE,
      },
    });
    expect(JSON.stringify(row)).toBe(original);
    const output = canonicalRow({
      eventType: "output.error",
      payload: { content: diagnostic, error: diagnostic },
    });
    expect(projectRunFailureRow(output)).toEqual(output);
  });

  it("serializes and projects every event type from canonical fields", () => {
    expect(
      CHAT_EVENT_TYPES.map((eventType) => {
        const wireRow = JSON.parse(
          JSON.stringify(projectableRow(eventType)),
        ) as unknown;
        const row = chatEventRowSchema.parse(wireRow);
        const projected = chatEventFromRow(row);
        expect(projected.content).toBe(
          eventType === "run.failed"
            ? CHAT_RUN_TRANSIENT_ERROR_MESSAGE
            : eventType === "run.cancelled"
              ? "Run cancelled"
              : (row.payload?.content ?? null),
        );
        return projected.eventType;
      }),
    ).toStrictEqual(CHAT_EVENT_TYPES);
  });

  it.each([
    "https://discord.com/channels/111111111111111111/222222222222222222/333333333333333333",
    undefined,
  ])(
    "preserves Discord source links through raw-row serialization without exposing private context (%s)",
    (href) => {
      const source = {
        type: "source",
        kind: "discord",
        ...(href === undefined ? {} : { href }),
      };
      const row = canonicalRow({
        eventType: "input.prompt",
        contextType: "discord",
        contextId: "00000000-0000-4000-8000-000000000015",
        payload: {
          userMessage: {
            version: 1,
            parts: [{ type: "text", text: "Review this message" }, source],
          },
        },
      });
      const projected = chatEventFromRow(
        chatEventRowSchema.parse(JSON.parse(JSON.stringify(row))),
      );
      expect(projected).toMatchObject({
        eventType: "input.prompt",
        userMessage: {
          version: 1,
          parts: [{ type: "text", text: "Review this message" }, source],
        },
      });
      expect(projected).not.toHaveProperty("contextId");
      expect(projected).not.toHaveProperty("contextType");
    },
  );

  it("rejects private Discord launch fields at the public ChatEvent contract", () => {
    const row = canonicalRow({
      eventType: "input.prompt",
      contextType: "discord",
      contextId: "00000000-0000-4000-8000-000000000015",
      payload: {
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "Review this message" },
            {
              type: "source",
              kind: "discord",
              connectionId: "00000000-0000-4000-8000-000000000016",
              conversationContext: "Private channel history",
            },
          ],
        },
      },
    });
    expect(() => {
      return chatEventResponse(chatEventFromRow(row));
    }).toThrow();
  });

  it("reads a historical redacted PNG as a single reusable file alongside the original", () => {
    const original = {
      type: "file",
      fileId: "source",
      filenameSnapshot: "plan.v2.jpg",
      contentType: "image/jpeg",
    };
    const row = canonicalRow({
      eventType: "input.prompt",
      contextType: "web",
      payload: {
        userMessage: {
          version: 1,
          parts: [
            {
              ...original,
              annotatedFileId: "rendered",
              annotations: {
                marks: [
                  {
                    id: "hide",
                    shape: "redact",
                    rect: { x: 0, y: 0, width: 1, height: 0.2 },
                  },
                ],
              },
            },
            original,
          ],
        },
      },
    });
    const event = chatEventFromRow(row);
    if (event.eventType !== "input.prompt")
      throw new Error("Expected user input");
    expect(event.userMessage.parts).toStrictEqual([
      {
        type: "file",
        fileId: "rendered",
        filenameSnapshot: "plan.v2.annotated.png",
        contentType: "image/png",
      },
      original,
    ]);
  });

  it("serializes a canonical interrupt with its target run", () => {
    const target = "00000000-0000-4000-8000-000000000010";
    const projected = chatEventFromRow(
      canonicalRow({ eventType: "control.interrupt", runId: target }),
    );
    expect(JSON.parse(JSON.stringify(projected))).toStrictEqual({
      id: "00000000-0000-4000-8000-000000000003",
      threadId: "00000000-0000-4000-8000-000000000002",
      content: null,
      seqId: 2,
      sequenceNumber: null,
      createdAt: CREATED_AT,
      eventType: "control.interrupt",
      interruptsRunId: target,
    });
  });

  it("reads canonical usage and error payloads", () => {
    const usage = {
      version: 1,
      totalCredits: 1,
      settledAt: CREATED_AT,
      breakdown: [],
    };
    const runId = "00000000-0000-4000-8000-000000000013";
    const projected = chatEventFromRow(
      canonicalRow({
        eventType: "usage.recorded",
        runId,
        payload: { usage },
      }),
    );
    expect(projected).toMatchObject({
      eventType: "usage.recorded",
      runId,
      usage,
    });

    const failed = chatEventFromRow(
      canonicalRow({
        eventType: "run.failed",
        runId,
        payload: { content: "run failed", error: "runner error" },
      }),
    );
    expect(failed).toMatchObject({
      eventType: "run.failed",
      runId,
      content: CHAT_RUN_TRANSIENT_ERROR_MESSAGE,
      failureReason: "unknown",
      runLifecycleEvent: "failed",
    });
  });

  it("normalizes optional historical failure reasons while preserving event identity", () => {
    const runId = "00000000-0000-4000-8000-000000000013";
    const withoutReason = chatEventFromRow(
      canonicalRow({
        eventType: "run.failed",
        runId,
        payload: { error: "runner error" },
      }),
    );
    expect(JSON.parse(JSON.stringify(withoutReason))).toStrictEqual({
      id: "00000000-0000-4000-8000-000000000003",
      threadId: "00000000-0000-4000-8000-000000000002",
      content: CHAT_RUN_TRANSIENT_ERROR_MESSAGE,
      runId,
      seqId: 2,
      sequenceNumber: null,
      createdAt: CREATED_AT,
      eventType: "run.failed",
      failureReason: "unknown",
      runLifecycleEvent: "failed",
    });

    const withReason = chatEventFromRow(
      canonicalRow({
        eventType: "run.failed",
        runId,
        payload: { error: "provider unavailable" },
        failureReason: "future_reason",
      }),
    );
    expect(chatEventSchema.parse(withReason)).toMatchObject({
      eventType: "run.failed",
      runId,
      failureReason: "unknown",
    });

    expect(
      chatEventRowSchema.safeParse({
        ...canonicalRow({}),
        failureReason: "future_reason",
      }).success,
    ).toBe(false);
  });
});
