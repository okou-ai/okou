import { randomUUID } from "node:crypto";
import { readFile, readdir, unlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import {
  CANONICAL_ANTIGRAVITY_MEMORY_MOUNT_PATH,
  CANONICAL_CLAUDE_MEMORY_MOUNT_PATH,
  CANONICAL_CODEX_MEMORY_MOUNT_PATH,
  CANONICAL_PI_MEMORY_MOUNT_PATH,
} from "@okouai/api-contracts/contracts/runners";
import { http, HttpResponse } from "msw";
import { describe, expect, it, vi } from "vitest";
import { testContext } from "../../../test/cli-context";

const cli = testContext();

async function thread() {
  const id = randomUUID();
  const root = await cli.directory();
  const folder = join(root, id);
  const origin = "https://api.okou.ai/api/chat-threads/" + id;
  const download = "https://history.example.test/" + id;
  const queries: unknown[] = [];
  const authorizations: (string | null)[] = [];
  vi.stubEnv("OKOU_CHAT_THREAD_ID", id);

  function event(seqId: number) {
    return {
      id: randomUUID(),
      seqId,
      chatThreadId: id,
      eventType: "output.message",
      payload: { content: "Entry " + seqId },
      createdAt: "2026-06-11T02:00:00Z",
      runId: null,
      contextId: null,
      contextType: null,
      runEventId: null,
      runEventSequenceNumber: null,
      revokesEventId: null,
    } satisfies ChatEventRow;
  }
  function snapshot(...rows: ChatEventRow[]) {
    const last = rows.at(-1);
    const text = rows
      .map((row) => {
        return JSON.stringify(row) + "\n";
      })
      .join("");
    cli.use(
      http.get(origin + "/event-snapshot", ({ request }) => {
        authorizations.push(request.headers.get("authorization"));
        return HttpResponse.json({
          url: download,
          expiresInSeconds: 120,
          lastEventId: last?.id ?? null,
          lastSeqId: last?.seqId ?? 0,
        });
      }),
      http.get(download, () => {
        return new HttpResponse(text);
      }),
    );
    return text;
  }
  function page(first: ChatEventRow, ...rest: ChatEventRow[]) {
    const rows = [first, ...rest];
    const last = rest.at(-1) ?? first;
    cli.use(
      http.get(origin + "/event-rows", ({ request }) => {
        queries.push(Object.fromEntries(new URL(request.url).searchParams));
        return HttpResponse.json({
          rows,
          hasMore: false,
          cursor: { lastEventId: last.id, lastSeqId: last.seqId },
        });
      }),
    );
  }
  function sync(...args: string[]) {
    return cli.runCli(["chat", "messages", "--output-dir", root, ...args]);
  }
  return {
    id,
    folder,
    event,
    snapshot,
    page,
    sync,
    queries,
    authorizations,
    origin,
  };
}

describe("raw chat history", () => {
  it("keeps source messages and unfamiliar failure reasons across the snapshot boundary", async () => {
    const t = await thread();
    const prompt: ChatEventRow = {
      ...t.event(1),
      eventType: "input.prompt",
      contextType: "discord",
      contextId: randomUUID(),
      payload: {
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "Summarize this thread" },
            {
              type: "source",
              kind: "discord",
              href: "https://discord.com/channels/1/2/3",
            },
          ],
        },
      },
    };
    const failure: ChatEventRow = {
      ...t.event(2),
      eventType: "run.failed",
      failureReason: "future_reason",
      runId: randomUUID(),
      payload: { error: "Outage" },
    };
    const body = t.snapshot(prompt, failure);
    const newer = { ...failure, id: randomUUID(), seqId: 3 };
    t.page(newer);
    const result = await t.sync();
    expect(result.code, result.stderr).toBe(0);
    expect(t.authorizations).toEqual(["Bearer cli-fixture"]);
    expect(t.queries).toEqual([
      { sinceSeqId: "2", sinceEventId: failure.id, limit: "50" },
    ]);
    const snapshot = join(t.folder, "snapshot-to-2.ndjson");
    const hot = join(t.folder, "event-SEQ_ID_3.json");
    expect(result.stdout).toContain(snapshot);
    expect(result.stdout).toContain(hot);
    expect(await readFile(snapshot, "utf8")).toBe(body);
    expect(JSON.parse(await readFile(hot, "utf8"))).toEqual(newer);
  });

  it("syncs the first visible row after an empty snapshot", async () => {
    const t = await thread();
    t.snapshot();
    const first = t.event(4);
    t.page(first);
    expect((await t.sync()).code).toBe(0);
    expect(t.queries).toEqual([{ sinceSeqId: "0", limit: "50" }]);
    expect(await readFile(join(t.folder, "snapshot-to-0.ndjson"), "utf8")).toBe(
      "",
    );
    expect(
      JSON.parse(await readFile(join(t.folder, "event-SEQ_ID_4.json"), "utf8")),
    ).toEqual(first);
  });
});

// Populate the cache through the command, including its on-disk version marker.
async function synced(seq: number) {
  const t = await thread();
  const snapshotEnd = t.event(2);
  const latest = t.event(seq);
  t.snapshot(t.event(1), snapshotEnd);
  t.page(latest);
  const initial = await t.sync();
  expect(initial.code, initial.stderr).toBe(0);
  return { ...t, latest };
}

describe("resuming a history download", () => {
  it.each([
    { last: 3, more: [4] },
    { last: 4, more: [7, 10] },
  ])(
    "continues from event $last without refetching the snapshot",
    async ({ last, more }) => {
      const t = await synced(last);
      const note = join(t.folder, "notes.txt");
      await writeFile(note, "keep");
      const [first, ...rest] = more;
      if (first === undefined) throw new Error("Missing next page");
      t.page(t.event(first), ...rest.map(t.event));
      const result = await t.sync("--json");
      expect(result.code, result.stderr).toBe(0);
      expect(t.queries.slice(1)).toEqual([
        { sinceSeqId: String(last), sinceEventId: t.latest.id, limit: "50" },
      ]);
      expect(t.authorizations).toHaveLength(1);
      const names = [
        "snapshot-to-2.ndjson",
        ...[last, ...more].map((seq) => {
          return "event-SEQ_ID_" + seq + ".json";
        }),
      ];
      expect(JSON.parse(result.stdout)).toEqual({
        threadId: t.id,
        directory: t.folder,
        files: names.map((name) => {
          return join(t.folder, name);
        }),
      });
      expect(await readFile(note, "utf8")).toBe("keep");
      expect((await readdir(t.folder)).sort()).toEqual(
        [...names, ".okou-chat-event-schema-version", "notes.txt"].sort(),
      );
    },
  );

  it("commits none of an out-of-order page", async () => {
    const t = await synced(4);
    // Only hot events remain on disk. Their cursor must still be honored.
    await unlink(join(t.folder, "snapshot-to-2.ndjson"));
    const before = await readdir(t.folder);
    t.page(t.event(8), t.event(7));
    const result = await t.sync();
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("strictly increasing sequence IDs");
    expect(t.authorizations).toHaveLength(1);
    expect(t.queries.at(-1)).toEqual({
      sinceSeqId: "4",
      sinceEventId: t.latest.id,
      limit: "50",
    });
    expect((await readdir(t.folder)).sort()).toEqual(before.sort());
  });

  it("replaces an expired generation while retaining the user's files", async () => {
    const t = await synced(3);
    const note = join(t.folder, "todo.txt");
    await writeFile(note, "review");
    const boundary = t.event(10);
    const body = t.snapshot(boundary);
    t.page(t.event(11));
    const expired: unknown[] = [];
    cli.use(
      http.get(
        t.origin + "/event-rows",
        ({ request }) => {
          expired.push(Object.fromEntries(new URL(request.url).searchParams));
          return HttpResponse.json(
            {
              error: { code: "CHAT_EVENTS_EXPIRED", message: "Expired cursor" },
            },
            { status: 410 },
          );
        },
        { once: true },
      ),
    );
    const result = await t.sync();
    expect(result.code, result.stderr).toBe(0);
    expect(expired).toEqual([
      { sinceSeqId: "3", sinceEventId: t.latest.id, limit: "50" },
    ]);
    expect(t.queries.slice(1)).toEqual([
      { sinceSeqId: "10", sinceEventId: boundary.id, limit: "50" },
    ]);
    expect((await readdir(t.folder)).sort()).toEqual([
      ".okou-chat-event-schema-version",
      "event-SEQ_ID_11.json",
      "snapshot-to-10.ndjson",
      "todo.txt",
    ]);
    expect(
      await readFile(join(t.folder, "snapshot-to-10.ndjson"), "utf8"),
    ).toBe(body);
    expect(await readFile(note, "utf8")).toBe("review");
  });
});

describe("history destination safeguards", () => {
  it.each([
    CANONICAL_CLAUDE_MEMORY_MOUNT_PATH,
    CANONICAL_CODEX_MEMORY_MOUNT_PATH,
    CANONICAL_PI_MEMORY_MOUNT_PATH,
    CANONICAL_ANTIGRAVITY_MEMORY_MOUNT_PATH,
  ])("rejects a relative output under %s", async (root) => {
    using _cwd = vi.spyOn(process, "cwd").mockReturnValue(root);
    const result = await cli.runCli([
      "chat",
      "messages",
      "--thread-id",
      randomUUID(),
      "--output-dir",
      "./logs/../threads",
    ]);
    expect(result.code).toBe(1);
    expect(result.stderr).toContain(
      "inside the personal Memory directory " + root,
    );
    expect(result.stderr).toContain(
      "okou chat messages --output-dir /tmp/okou-chat-history",
    );
  });

  it("protects the memory root itself", async () => {
    const result = await cli.runCli([
      "chat",
      "messages",
      "--output-dir",
      CANONICAL_CODEX_MEMORY_MOUNT_PATH,
      "--thread-id",
      randomUUID(),
    ]);
    expect(result.code).toBe(1);
    expect(result.stderr).toContain(
      "inside the personal Memory directory " +
        CANONICAL_CODEX_MEMORY_MOUNT_PATH,
    );
  });

  it("requires an explicit thread outside web chat", async () => {
    const result = await cli.runCli([
      "chat",
      "messages",
      "--output-dir",
      await cli.directory(),
    ]);
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("OKOU_CHAT_THREAD_ID is not set");
    expect(result.stderr).toContain("--thread-id");
  });
});
