import {
  appendFile,
  mkdir,
  mkdtemp,
  rename,
  rm,
  writeFile,
} from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { PassThrough } from "node:stream";
import { describe, expect, it } from "vitest";
import {
  liveCodexProgressSchema,
  liveRunDiagnosticsSchema,
} from "@okouai/api-contracts/validators/run-diagnostics";
import { streamPiSubagents, type LiveSubagents } from "../pi-live-subagents";

function jsonl(...events: unknown[]): string {
  return (
    events
      .map((event) => {
        return JSON.stringify(event);
      })
      .join("\n") + "\n"
  );
}

async function withSubagentWatcher(
  runDirectory: string,
  check: (
    next: () => Promise<LiveSubagents>,
    waitFor: (
      predicate: (snapshot: LiveSubagents) => boolean,
    ) => Promise<LiveSubagents>,
  ) => Promise<void>,
): Promise<void> {
  const controller = new AbortController();
  const queue = new PassThrough({ objectMode: true });

  const running = streamPiSubagents(
    runDirectory,
    controller.signal,
    ({ subagents }) => {
      const parsed = liveCodexProgressSchema.parse({ subagents }).subagents;
      queue.write(parsed);
    },
    5,
  );

  const iterator = queue[Symbol.asyncIterator]();
  const next = async (): Promise<LiveSubagents> => {
    const item = await iterator.next();
    if (item.done) {
      throw new Error("Pi live subagents stream ended unexpectedly");
    }
    return item.value as LiveSubagents;
  };

  const waitFor = async (
    predicate: (snapshot: LiveSubagents) => boolean,
  ): Promise<LiveSubagents> => {
    for (;;) {
      const snapshot = await next();
      if (predicate(snapshot)) return snapshot;
    }
  };

  try {
    await check(next, waitFor);
  } finally {
    controller.abort();
    queue.destroy();
    await running.catch((error: unknown) => {
      if (!(error instanceof Error && error.name === "AbortError")) throw error;
    });
  }
}

describe("streamPiSubagents", () => {
  it("projects Pi child JSONL activity transitions, parallel tools, and normal completion without leaking content", async ({
    onTestFinished,
  }) => {
    const runDir = await mkdtemp(join(tmpdir(), "pi-live-subagents-"));
    onTestFinished(() => {
      return rm(runDir, { recursive: true, force: true });
    });

    await withSubagentWatcher(runDir, async (_next, waitFor) => {
      // Non-numeric reservation directories and files must be ignored.
      await mkdir(join(runDir, ".ids", "1"), { recursive: true });
      await writeFile(join(runDir, "notes.txt"), "ignored");

      const agentDir = join(runDir, "1");
      const stdoutPath = join(agentDir, "stdout");
      await mkdir(agentDir, { recursive: true });
      await writeFile(stdoutPath, "");

      const initial = await waitFor((list) => {
        return list.length === 1;
      });
      expect(initial).toEqual([
        {
          id: 0,
          name: null,
          task: null,
          status: "running",
          activity: null,
          elapsed: expect.any(Number),
        },
      ]);

      // Thinking -> writing -> toolcall -> parallel tool executions -> completion
      await appendFile(
        stdoutPath,
        jsonl(
          { type: "agent_start" },
          { type: "turn_start" },
          {
            type: "message_update",
            assistantMessageEvent: {
              type: "thinking_delta",
              delta: "SECRET_REASONING_TOKEN",
            },
          },
        ),
      );
      const thinking = await waitFor((list) => {
        return list[0]?.activity === "thinking";
      });
      expect(JSON.stringify(thinking)).not.toContain("SECRET_REASONING_TOKEN");

      await appendFile(
        stdoutPath,
        jsonl(
          {
            type: "message_update",
            assistantMessageEvent: { type: "thinking_end" },
          },
          {
            type: "message_update",
            assistantMessageEvent: {
              type: "text_delta",
              delta: "SECRET_ASSISTANT_TEXT",
            },
          },
        ),
      );
      const writing = await waitFor((list) => {
        return list[0]?.activity === "writing";
      });
      expect(JSON.stringify(writing)).not.toContain("SECRET_ASSISTANT_TEXT");

      await appendFile(
        stdoutPath,
        jsonl({
          type: "message_update",
          assistantMessageEvent: { type: "toolcall_start" },
        }),
      );
      await waitFor((list) => {
        return list[0]?.activity === "tool";
      });

      // Parallel tool calls: first `read` (search), then `bash` (command).
      await appendFile(
        stdoutPath,
        jsonl({
          type: "tool_execution_start",
          toolCallId: "call-1",
          toolName: "read",
          args: { path: "/secret/file" },
        }),
      );
      const searching = await waitFor((list) => {
        return list[0]?.activity === "search";
      });
      expect(JSON.stringify(searching)).not.toContain("/secret/file");

      await appendFile(
        stdoutPath,
        jsonl({
          type: "tool_execution_start",
          toolCallId: "call-2",
          toolName: "bash",
          args: { command: "echo SECRET_CMD" },
        }),
      );
      const runningCmd = await waitFor((list) => {
        return list[0]?.activity === "command";
      });
      expect(JSON.stringify(runningCmd)).not.toContain("SECRET_CMD");

      // Completing the newer tool restores the still-active earlier tool activity.
      await appendFile(
        stdoutPath,
        jsonl({
          type: "tool_execution_end",
          toolCallId: "call-2",
          toolName: "bash",
          isError: false,
        }),
      );
      await waitFor((list) => {
        return list[0]?.activity === "search";
      });

      // Switch to `edit` (editing), then finish tool and complete turn right before unlink.
      await appendFile(
        stdoutPath,
        jsonl(
          {
            type: "tool_execution_end",
            toolCallId: "call-1",
            toolName: "read",
            isError: false,
          },
          {
            type: "tool_execution_start",
            toolCallId: "call-3",
            toolName: "edit",
          },
        ),
      );
      await waitFor((list) => {
        return list[0]?.activity === "editing";
      });

      // Write terminal events and immediately delete the directory (same as runPiSubagentLoop finally).
      await appendFile(
        stdoutPath,
        jsonl(
          {
            type: "tool_execution_end",
            toolCallId: "call-3",
            toolName: "edit",
            isError: false,
          },
          {
            type: "message_end",
            message: { role: "assistant", stopReason: "stop" },
          },
          { type: "agent_end" },
        ),
      );
      await rm(agentDir, { recursive: true, force: true });

      const completed = await waitFor((list) => {
        return list[0]?.status === "completed";
      });
      expect(completed).toEqual([
        {
          id: 0,
          name: null,
          task: null,
          status: "completed",
          activity: null,
          elapsed: expect.any(Number),
        },
      ]);
      expect(
        liveRunDiagnosticsSchema.safeParse({ subagents: completed }).success,
      ).toBe(true);
    });
  });

  it("handles retries, error termination, graceful abort, and abrupt directory removal", async ({
    onTestFinished,
  }) => {
    const runDir = await mkdtemp(join(tmpdir(), "pi-live-subagents-states-"));
    onTestFinished(() => {
      return rm(runDir, { recursive: true, force: true });
    });

    await withSubagentWatcher(runDir, async (_next, waitFor) => {
      // Agent 1: retryable error -> willRetry -> then killed mid-retry -> interrupted.
      const dir1 = join(runDir, "1");
      await mkdir(dir1, { recursive: true });
      await writeFile(join(dir1, "stdout"), "");

      // Agent 2: terminal assistant error -> failed.
      const dir2 = join(runDir, "2");
      await mkdir(dir2, { recursive: true });
      await writeFile(join(dir2, "stdout"), "");

      // Agent 3: exits/removed before agent_start (startup crash) -> failed.
      const dir3 = join(runDir, "3");
      await mkdir(dir3, { recursive: true });
      await writeFile(join(dir3, "stdout"), "");

      // Agent 4: agent_end followed by agent_settled(aborted: true) -> interrupted.
      const dir4 = join(runDir, "4");
      await mkdir(dir4, { recursive: true });
      await writeFile(join(dir4, "stdout"), "");

      await waitFor((list) => {
        return list.length === 4;
      });

      // Agent 1 hits a retryable error, starts turn 2, then gets killed abruptly.
      await appendFile(
        join(dir1, "stdout"),
        jsonl(
          { type: "agent_start" },
          { type: "turn_start" },
          {
            type: "message_end",
            message: { role: "assistant", stopReason: "error" },
          },
          { type: "agent_end", willRetry: true },
          { type: "turn_start" },
          {
            type: "tool_execution_start",
            toolCallId: "retry-call",
            toolName: "grep",
          },
        ),
      );
      await waitFor((list) => {
        return list[0]?.status === "running" && list[0]?.activity === "search";
      });
      await rm(dir1, { recursive: true, force: true });

      // Agent 2 terminates with assistant stopReason "error".
      await appendFile(
        join(dir2, "stdout"),
        "not-valid-json\n" +
          jsonl(
            { type: "agent_start" },
            {
              type: "message_end",
              message: { role: "assistant", stopReason: "error" },
            },
            { type: "agent_end" },
          ),
      );
      await rm(dir2, { recursive: true, force: true });

      // Agent 3 disappears before emitting any agent_start.
      await rm(dir3, { recursive: true, force: true });

      // Agent 4 emits agent_end then agent_settled(aborted: true).
      await appendFile(
        join(dir4, "stdout"),
        jsonl(
          { type: "agent_start" },
          { type: "agent_end" },
          { type: "agent_settled", aborted: true },
        ),
      );
      await rm(dir4, { recursive: true, force: true });

      const final = await waitFor((list) => {
        return list.every((agent) => {
          return agent.status !== "running";
        });
      });
      expect(
        final.map((agent) => {
          return {
            id: agent.id,
            status: agent.status,
            activity: agent.activity,
          };
        }),
      ).toEqual([
        { id: 0, status: "interrupted", activity: null },
        { id: 1, status: "failed", activity: null },
        { id: 2, status: "failed", activity: null },
        { id: 3, status: "interrupted", activity: null },
      ]);
    });
  });

  it("sorts directories numerically and caps tracked subagents at 32", async ({
    onTestFinished,
  }) => {
    const runDir = await mkdtemp(join(tmpdir(), "pi-live-subagents-cap-"));
    onTestFinished(() => {
      return rm(runDir, { recursive: true, force: true });
    });

    for (let index = 1; index <= 35; index += 1) {
      const dir = join(runDir, String(index));
      await mkdir(dir, { recursive: true });
      await writeFile(join(dir, "stdout"), jsonl({ type: "agent_start" }));
    }

    await withSubagentWatcher(runDir, async (_next, waitFor) => {
      const snapshot = await waitFor((list) => {
        return list.length === 32;
      });
      expect(
        snapshot.map((agent) => {
          return agent.id;
        }),
      ).toEqual(
        Array.from({ length: 32 }, (_unused, idx) => {
          return idx;
        }),
      );
    });
  });

  it("reads optional name and task metadata when the task record appears and normalizes them", async ({
    onTestFinished,
  }) => {
    const runDir = await mkdtemp(join(tmpdir(), "pi-live-subagents-meta-"));
    onTestFinished(() => {
      return rm(runDir, { recursive: true, force: true });
    });

    await withSubagentWatcher(runDir, async (_next, waitFor) => {
      const agentDir = join(runDir, "1");
      await mkdir(agentDir, { recursive: true });
      await writeFile(join(agentDir, "stdout"), "");

      const beforeTask = await waitFor((list) => {
        return list.length === 1;
      });
      expect(beforeTask[0]).toMatchObject({
        id: 0,
        name: null,
        task: null,
        status: "running",
      });

      await writeFile(
        join(agentDir, "task.pending"),
        JSON.stringify({
          handle: "00000000-0000-4000-8000-000000000001",
          pid: 12345,
          name: "  Researcher\n\t#1 ",
          task: `${"x".repeat(120)}\u0007`,
        }),
      );

      await rename(join(agentDir, "task.pending"), join(agentDir, "task"));
      const withMeta = await waitFor((list) => {
        return list[0]?.name === "Researcher #1";
      });
      expect(withMeta[0]).toMatchObject({
        id: 0,
        name: "Researcher #1",
        task: "x".repeat(96),
        status: "running",
      });
    });
  });
});
