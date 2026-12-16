import {
  appendFile,
  mkdir,
  mkdtemp,
  rm,
  symlink,
  utimes,
  writeFile,
} from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { PassThrough } from "node:stream";
import { describe, expect, it } from "vitest";
import {
  liveProgressSchema,
  liveRunDiagnosticsSchema,
} from "@okouai/api-contracts/validators/run-diagnostics";
import {
  streamAntigravitySubagents,
  type AntigravitySubagentOptions,
  type LiveSubagents,
} from "../antigravity-live-subagents";

function jsonl(...events: unknown[]): string {
  return (
    events
      .map((event) => {
        return JSON.stringify(event);
      })
      .join("\n") + "\n"
  );
}

async function withAntigravityWatcher(
  options: AntigravitySubagentOptions,
  check: (
    waitFor: (
      predicate: (snapshot: LiveSubagents) => boolean,
    ) => Promise<LiveSubagents>,
  ) => Promise<void>,
): Promise<void> {
  const controller = new AbortController();
  const queue = new PassThrough({ objectMode: true });

  const running = streamAntigravitySubagents(
    { ...options, pollIntervalMs: 5 },
    controller.signal,
    ({ subagents }) => {
      const parsed = liveProgressSchema.parse({ subagents }).subagents;
      queue.write(parsed);
    },
  );

  const iterator = queue[Symbol.asyncIterator]();
  const waitFor = async (
    predicate: (snapshot: LiveSubagents) => boolean,
  ): Promise<LiveSubagents> => {
    for (;;) {
      const item = await iterator.next();
      if (item.done) {
        throw new Error("Antigravity live subagents stream ended unexpectedly");
      }
      const snapshot = item.value as LiveSubagents;
      if (predicate(snapshot)) return snapshot;
    }
  };

  try {
    await check(waitFor);
  } finally {
    controller.abort();
    queue.destroy();
    await running.catch((error: unknown) => {
      if (!(error instanceof Error && error.name === "AbortError")) throw error;
    });
  }
}

describe("streamAntigravitySubagents", () => {
  it("projects Antigravity subagent activity, completion, wakeup, failure, and kill without leaking content", async ({
    onTestFinished,
  }) => {
    const dataDir = await mkdtemp(join(tmpdir(), "agy-live-subagents-"));
    onTestFinished(() => {
      return rm(dataDir, { recursive: true, force: true });
    });

    const sessionId = "1b4c643a-a361-4d7f-8942-a4ff000e8b94";
    const subA = "0853deb7-7502-4273-a60a-7d5740c21c2d";
    const subB = "97d26740-6aea-4ea2-a6d0-f53703e5cae4";
    const subC = "2ad52924-c9e9-4fae-991c-a9bc86f29635";

    const subagentsDir = join(
      dataDir,
      "brain",
      sessionId,
      ".system_generated",
      "subagents",
    );
    const messagesDir = join(
      dataDir,
      "brain",
      sessionId,
      ".system_generated",
      "messages",
    );
    await mkdir(subagentsDir, { recursive: true });
    await mkdir(messagesDir, { recursive: true });

    // Symlinks and mismatched filenames must be ignored.
    await writeFile(
      join(dataDir, "secret.json"),
      JSON.stringify({ conversationId: "evil" }),
    );
    await symlink(
      join(dataDir, "secret.json"),
      join(subagentsDir, "evil.json"),
    );
    await writeFile(
      join(subagentsDir, "mismatch.json"),
      JSON.stringify({
        conversationId: "different-id",
        subagentDescriptor: { role: "Ignored", typeName: "bad" },
        state: "SUBAGENT_STATE_ALIVE",
        spawnStepIndex: 1,
      }),
    );

    // Stage all 3 initial subagents out of order before watching so the first
    // scan assigns deterministic IDs by spawnStepIndex.
    await writeFile(
      join(subagentsDir, `${subB}.json`),
      JSON.stringify({
        conversationId: subB,
        subagentDescriptor: { role: "Fail Worker", typeName: "explorer" },
        state: "SUBAGENT_STATE_ALIVE",
        spawnStepIndex: 2,
        workspaceUris: ["file:///secret/workspace"],
      }),
    );
    await writeFile(
      join(subagentsDir, `${subA}.json`),
      JSON.stringify({
        conversationId: subA,
        subagentDescriptor: {
          role: "Code\nReviewer\u0007",
          typeName: "worker_probe",
        },
        state: "SUBAGENT_STATE_ALIVE",
        spawnStepIndex: 1,
      }),
    );
    await writeFile(
      join(subagentsDir, `${subC}.json`),
      JSON.stringify({
        conversationId: subC,
        subagentDescriptor: { role: "Kill Worker", typeName: "runner" },
        state: "SUBAGENT_STATE_ALIVE",
        spawnStepIndex: 3,
      }),
    );

    await withAntigravityWatcher({ dataDir, sessionId }, async (waitFor) => {
      const initial = await waitFor((list) => {
        return list.length === 3;
      });
      expect(initial).toEqual([
        {
          id: 0,
          name: "Code Reviewer",
          task: "worker_probe",
          status: "running",
          activity: null,
          elapsed: expect.any(Number),
        },
        {
          id: 1,
          name: "Fail Worker",
          task: "explorer",
          status: "running",
          activity: null,
          elapsed: expect.any(Number),
        },
        {
          id: 2,
          name: "Kill Worker",
          task: "runner",
          status: "running",
          activity: null,
          elapsed: expect.any(Number),
        },
      ]);
      expect(JSON.stringify(initial)).not.toContain("/secret/workspace");

      // Subagent A runs a command, edits a file, searches, then completes.
      const subALogs = join(
        dataDir,
        "brain",
        subA,
        ".system_generated",
        "logs",
      );
      await mkdir(subALogs, { recursive: true });
      const subATranscript = join(subALogs, "transcript.jsonl");
      await writeFile(
        subATranscript,
        jsonl(
          {
            step_index: 0,
            type: "SYSTEM_MESSAGE",
            status: "DONE",
            created_at: "2026-12-15T16:18:10Z",
            content: "SECRET_PROMPT_TEXT",
          },
          {
            step_index: 1,
            type: "PLANNER_RESPONSE",
            status: "DONE",
            created_at: "2026-12-15T16:18:11Z",
            tool_calls: [
              {
                name: "run_command",
                args: { CommandLine: "SECRET_SHELL_CMD" },
              },
            ],
          },
        ),
      );

      const runningCmd = await waitFor((list) => {
        return list[0]?.activity === "command";
      });
      expect(JSON.stringify(runningCmd)).not.toContain("SECRET_");

      await appendFile(
        subATranscript,
        jsonl(
          { step_index: 2, type: "GENERIC", status: "DONE" },
          {
            step_index: 3,
            type: "PLANNER_RESPONSE",
            status: "DONE",
            tool_calls: [{ name: "edit_file" }],
          },
        ),
      );
      await waitFor((list) => {
        return list[0]?.activity === "editing";
      });

      await appendFile(
        subATranscript,
        jsonl(
          { step_index: 4, type: "GENERIC", status: "DONE" },
          {
            step_index: 5,
            type: "PLANNER_RESPONSE",
            status: "DONE",
            content: "SECRET_FINAL_ANSWER",
          },
        ),
      );
      const completedA = await waitFor((list) => {
        return list[0]?.status === "completed";
      });
      expect(completedA[0]?.activity).toBeNull();
      expect(JSON.stringify(completedA)).not.toContain("SECRET_");

      // Subagent B fails via parent system error message without a PLANNER_RESPONSE.
      await writeFile(
        join(messagesDir, "msg-err.json"),
        JSON.stringify({
          id: "msg-err",
          sender: "system",
          timestamp: "2026-12-15T16:18:12Z",
          content: `The subagent Fail Worker (explorer) with id "${subB}" encountered an error and has either stopped or failed to start execution: SECRET_ERROR_DETAIL`,
        }),
      );
      const failedB = await waitFor((list) => {
        return list[1]?.status === "failed";
      });
      expect(failedB[1]?.activity).toBeNull();
      expect(JSON.stringify(failedB)).not.toContain("SECRET_ERROR_DETAIL");

      // Subagent C is killed via subagent metadata transition.
      await writeFile(
        join(subagentsDir, `${subC}.json`),
        JSON.stringify({
          conversationId: subC,
          subagentDescriptor: { role: "Kill Worker", typeName: "runner" },
          state: "SUBAGENT_STATE_KILLED",
          spawnStepIndex: 3,
        }),
      );
      const killedC = await waitFor((list) => {
        return list[2]?.status === "interrupted";
      });
      expect(killedC[2]?.activity).toBeNull();

      // Wake up Subagent A with a new SYSTEM_MESSAGE and a search tool call.
      // An older idle message from before the wakeup must not mark it completed.
      await appendFile(
        subATranscript,
        jsonl(
          {
            step_index: 6,
            type: "SYSTEM_MESSAGE",
            status: "DONE",
            created_at: "2026-12-15T16:18:20Z",
            content: "wake up",
          },
          {
            step_index: 7,
            type: "PLANNER_RESPONSE",
            status: "DONE",
            created_at: "2026-12-15T16:18:21Z",
            tool_calls: [{ name: "read_file" }],
          },
        ),
      );
      await writeFile(
        join(messagesDir, "msg-stale-idle.json"),
        JSON.stringify({
          id: "msg-stale-idle",
          sender: "system",
          timestamp: "2026-12-15T16:18:15Z",
          content: `Subagent ${subA} has gone idle. This was the subagent's most recent response: old`,
        }),
      );

      const wokenA = await waitFor((list) => {
        return list[0]?.status === "running" && list[0]?.activity === "search";
      });
      expect(
        liveRunDiagnosticsSchema.parse({ subagents: wokenA }).subagents,
      ).toEqual(wokenA);
    });
  });

  it("skips pre-existing dormant subagents on a resumed session until woken up", async ({
    onTestFinished,
  }) => {
    const dataDir = await mkdtemp(join(tmpdir(), "agy-live-resumed-"));
    onTestFinished(() => {
      return rm(dataDir, { recursive: true, force: true });
    });

    const sessionId = "2c5d754b-b472-4e80-9a53-b500111f9c05";
    const oldSub = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    const newSub = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";

    const subagentsDir = join(
      dataDir,
      "brain",
      sessionId,
      ".system_generated",
      "subagents",
    );
    const oldLogs = join(dataDir, "brain", oldSub, ".system_generated", "logs");
    await mkdir(subagentsDir, { recursive: true });
    await mkdir(oldLogs, { recursive: true });

    const oldRecordPath = join(subagentsDir, `${oldSub}.json`);
    const oldTranscriptPath = join(oldLogs, "transcript.jsonl");
    await writeFile(
      oldRecordPath,
      JSON.stringify({
        conversationId: oldSub,
        subagentDescriptor: { role: "Previous Run Worker", typeName: "old" },
        state: "SUBAGENT_STATE_ALIVE",
        spawnStepIndex: 1,
      }),
    );
    await writeFile(
      oldTranscriptPath,
      jsonl({
        step_index: 0,
        type: "PLANNER_RESPONSE",
        status: "DONE",
        content: "old done",
      }),
    );

    const past = new Date(Date.now() - 60_000);
    await utimes(oldRecordPath, past, past);
    await utimes(oldTranscriptPath, past, past);
    const sinceMs = Date.now() - 1_000;

    await withAntigravityWatcher(
      { dataDir, sessionId, sinceMs },
      async (waitFor) => {
        // Spawn a fresh subagent in this Run: only the fresh one should appear.
        await writeFile(
          join(subagentsDir, `${newSub}.json`),
          JSON.stringify({
            conversationId: newSub,
            subagentDescriptor: { role: "Current Run Worker", typeName: "new" },
            state: "SUBAGENT_STATE_ALIVE",
            spawnStepIndex: 10,
          }),
        );

        const onlyNew = await waitFor((list) => {
          return list.length === 1;
        });
        expect(onlyNew[0]?.name).toBe("Current Run Worker");

        // Now wake up the old subagent by appending to its transcript.
        await appendFile(
          oldTranscriptPath,
          jsonl(
            { step_index: 1, type: "SYSTEM_MESSAGE", status: "DONE" },
            {
              step_index: 2,
              type: "PLANNER_RESPONSE",
              status: "DONE",
              tool_calls: [{ name: "run_command" }],
            },
          ),
        );

        const withWoken = await waitFor((list) => {
          return list.length === 2;
        });
        expect(withWoken[1]).toMatchObject({
          id: 1,
          name: "Previous Run Worker",
          task: "old",
          status: "running",
          activity: "command",
        });
      },
    );
  });

  it("caps tracked subagents at 32", async ({ onTestFinished }) => {
    const dataDir = await mkdtemp(join(tmpdir(), "agy-live-cap-"));
    onTestFinished(() => {
      return rm(dataDir, { recursive: true, force: true });
    });

    const sessionId = "3d6e865c-c583-4f91-ab64-c611222a0d16";
    const subagentsDir = join(
      dataDir,
      "brain",
      sessionId,
      ".system_generated",
      "subagents",
    );
    await mkdir(subagentsDir, { recursive: true });

    for (let i = 0; i < 36; i++) {
      // Name files in reverse order of spawnStepIndex to prove selection sorts
      // by spawnStepIndex rather than lexicographic or readdir order.
      const id = `sub-${String(35 - i).padStart(2, "0")}`;
      await writeFile(
        join(subagentsDir, `${id}.json`),
        JSON.stringify({
          conversationId: id,
          subagentDescriptor: { role: `Worker ${i}`, typeName: "worker" },
          state: "SUBAGENT_STATE_ALIVE",
          spawnStepIndex: i,
        }),
      );
    }

    await withAntigravityWatcher({ dataDir, sessionId }, async (waitFor) => {
      const list = await waitFor((agents) => {
        return agents.length === 32;
      });
      expect(list).toHaveLength(32);
      expect(list[0]?.name).toBe("Worker 0");
      expect(list[31]?.name).toBe("Worker 31");
    });
  });

  it("keeps already emitted subagent IDs stable when a lower spawnStepIndex arrives in a later scan", async ({
    onTestFinished,
  }) => {
    const dataDir = await mkdtemp(join(tmpdir(), "agy-live-staggered-"));
    onTestFinished(() => {
      return rm(dataDir, { recursive: true, force: true });
    });

    const sessionId = "4e7f976d-d694-4a02-bc75-d722333b1e27";
    const subB = "97d26740-6aea-4ea2-a6d0-f53703e5cae4";
    const subA = "0853deb7-7502-4273-a60a-7d5740c21c2d";

    const subagentsDir = join(
      dataDir,
      "brain",
      sessionId,
      ".system_generated",
      "subagents",
    );
    await mkdir(subagentsDir, { recursive: true });
    await writeFile(
      join(subagentsDir, `${subB}.json`),
      JSON.stringify({
        conversationId: subB,
        subagentDescriptor: { role: "Later Spawn", typeName: "explorer" },
        state: "SUBAGENT_STATE_ALIVE",
        spawnStepIndex: 2,
      }),
    );

    await withAntigravityWatcher({ dataDir, sessionId }, async (waitFor) => {
      const first = await waitFor((list) => {
        return list.length === 1;
      });
      expect(first).toEqual([
        {
          id: 0,
          name: "Later Spawn",
          task: "explorer",
          status: "running",
          activity: null,
          elapsed: expect.any(Number),
        },
      ]);

      await writeFile(
        join(subagentsDir, `${subA}.json`),
        JSON.stringify({
          conversationId: subA,
          subagentDescriptor: { role: "Earlier Spawn", typeName: "worker" },
          state: "SUBAGENT_STATE_ALIVE",
          spawnStepIndex: 1,
        }),
      );

      const second = await waitFor((list) => {
        return list.length === 2;
      });
      expect(second).toEqual([
        {
          id: 0,
          name: "Later Spawn",
          task: "explorer",
          status: "running",
          activity: null,
          elapsed: expect.any(Number),
        },
        {
          id: 1,
          name: "Earlier Spawn",
          task: "worker",
          status: "running",
          activity: null,
          elapsed: expect.any(Number),
        },
      ]);
    });
  });
});
