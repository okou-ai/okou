import { describe, expect, it } from "vitest";

import {
  PREVIOUS_CHAT_EVENT_SNAPSHOT_SCHEMA_VERSION,
  upgradeChatEventSnapshotBody,
} from "../chat-event-snapshot-upgrade";

const THREAD_ID = "00000000-0000-4000-8000-000000000001";
const RUN_ID = "00000000-0000-4000-8000-000000000002";
const PROMPT_ID = "00000000-0000-4000-8000-000000000010";
const FOLLOWUP_ID = "00000000-0000-4000-8000-000000000011";
const RESULT_ID = "00000000-0000-4000-8000-000000000012";
const TRAILING_FOLLOWUP_ID = "00000000-0000-4000-8000-000000000013";
const CREATED_AT = "2026-12-08T00:00:00.000Z";

function ndjson(rows: readonly Record<string, unknown>[]): Buffer {
  return Buffer.from(
    rows
      .map((row) => {
        return `${JSON.stringify(row)}\n`;
      })
      .join(""),
  );
}

function baseRow(
  overrides: Record<string, unknown> & {
    readonly id: string;
    readonly seqId: number;
    readonly eventType: string;
  },
): Record<string, unknown> {
  return {
    chatThreadId: THREAD_ID,
    runId: RUN_ID,
    revokesEventId: null,
    payload: null,
    contextType: null,
    contextId: null,
    runEventSequenceNumber: null,
    runEventId: null,
    createdAt: CREATED_AT,
    ...overrides,
  };
}

describe("upgradeChatEventSnapshotBody (V8 -> V9)", () => {
  it("drops output.followups rows while preserving surviving V9 rows and sourceTerminal", () => {
    const promptRow = baseRow({
      id: PROMPT_ID,
      seqId: 1,
      eventType: "input.prompt",
      contextType: "web",
      payload: { content: "Summarize Q4 metrics" },
    });
    const midFollowupRow = baseRow({
      id: FOLLOWUP_ID,
      seqId: 2,
      eventType: "output.followups",
      payload: {
        content: JSON.stringify({
          version: 1,
          source: "presentation_delivery",
          title: "Next steps",
          actions: [],
        }),
      },
    });
    const resultRow = baseRow({
      id: RESULT_ID,
      seqId: 3,
      eventType: "run.completed",
      payload: { content: "Done" },
    });
    const trailingFollowupRow = baseRow({
      id: TRAILING_FOLLOWUP_ID,
      seqId: 4,
      eventType: "output.followups",
      payload: {
        content: JSON.stringify({
          version: 1,
          source: "presentation_delivery",
          title: "Export",
          actions: [],
        }),
      },
    });

    const upgraded = upgradeChatEventSnapshotBody(
      ndjson([promptRow, midFollowupRow, resultRow, trailingFollowupRow]),
      PREVIOUS_CHAT_EVENT_SNAPSHOT_SCHEMA_VERSION,
    );

    expect(
      upgraded.rows.map((row) => {
        return { id: row.id, seqId: row.seqId, eventType: row.eventType };
      }),
    ).toStrictEqual([
      { id: PROMPT_ID, seqId: 1, eventType: "input.prompt" },
      { id: RESULT_ID, seqId: 3, eventType: "run.completed" },
    ]);
    // sourceTerminal must track the last pre-upgrade V8 row (seqId 4) so
    // exact-pointer CAS matches the stored V8 pointer metadata.
    expect(upgraded.sourceTerminal).toStrictEqual({
      id: TRAILING_FOLLOWUP_ID,
      seqId: 4,
    });
    const bodyText = upgraded.body.toString("utf8");
    expect(bodyText.endsWith("\n")).toBeTruthy();
    const decodedLines = bodyText
      .slice(0, -1)
      .split("\n")
      .map((line) => {
        return JSON.parse(line) as unknown;
      });
    expect(decodedLines).toStrictEqual([promptRow, resultRow]);
  });

  it("produces an empty V9 body when a V8 snapshot only contains output.followups", () => {
    const onlyFollowup = baseRow({
      id: FOLLOWUP_ID,
      seqId: 5,
      eventType: "output.followups",
      payload: {
        content: JSON.stringify({ version: 1, actions: [] }),
      },
    });

    const upgraded = upgradeChatEventSnapshotBody(
      ndjson([onlyFollowup]),
      PREVIOUS_CHAT_EVENT_SNAPSHOT_SCHEMA_VERSION,
    );

    expect(upgraded.rows).toStrictEqual([]);
    expect(upgraded.body.byteLength).toBe(0);
    expect(upgraded.sourceTerminal).toStrictEqual({
      id: FOLLOWUP_ID,
      seqId: 5,
    });
  });

  it("returns an already-V9 snapshot body unchanged", () => {
    const v9Body = ndjson([
      baseRow({
        id: PROMPT_ID,
        seqId: 1,
        eventType: "input.prompt",
        contextType: "web",
        payload: { content: "hello" },
      }),
    ]);

    const result = upgradeChatEventSnapshotBody(v9Body, 9);

    expect(result.body).toBe(v9Body);
    expect(result.rows).toHaveLength(1);
    expect(result.sourceTerminal).toStrictEqual({ id: PROMPT_ID, seqId: 1 });
  });
});
