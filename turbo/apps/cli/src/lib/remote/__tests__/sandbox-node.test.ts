import { publishSandbox } from "../sandbox-node";
import { EventEmitter, once } from "node:events";
import { randomUUID } from "node:crypto";
import { appendFile, mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { it, expect, vi } from "vitest";
import { http, HttpResponse } from "msw";
import { agentContextFixture } from "../../../test/fixtures/agent-context";
import { PassThrough } from "node:stream";
import { CANONICAL_WORKING_DIR } from "@okouai/api-contracts/contracts/runners";
import {
  liveRunDiagnosticsSchema,
  runDiagnosticsSchema,
} from "@okouai/api-contracts/validators/run-diagnostics";
import {
  type ContextSource,
  contextService,
  piContextService,
  acpContextService,
} from "../agent-context";
import { testContext } from "../../../test/cli-context";
const fixture = testContext();

// Isolate the Guest publisher from any real Runner hosting the test process.
vi.mock("node:child_process", async (importOriginal) => {
  const original = await importOriginal<typeof import("node:child_process")>();
  return {
    ...original,
    spawn(file: string) {
      expect(file).toBe("/usr/local/bin/runner-rpc-client");
      return original.spawn(process.execPath, [
        "-e",
        'process.stdin.resume(); process.stdin.on("end", () => process.stdout.end(JSON.stringify({ type: "result", data: {} })));',
      ]);
    },
  };
});

async function withContextStream(
  context: ContextSource,
  check: (read: () => Promise<unknown>) => Promise<void>,
) {
  const controller = new AbortController();
  const queue = new PassThrough({ objectMode: true });
  context.start(controller.signal);
  const writing = context.stream(controller.signal, (chunk) => {
    queue.write(chunk);
    return Promise.resolve();
  });
  const frames = queue[Symbol.asyncIterator]();
  try {
    let previous = "";
    await check(async () => {
      // Rate and usage updates are independent of changes to context.
      for (;;) {
        const frame: Buffer = (await frames.next()).value;
        const snapshot = runDiagnosticsSchema.parse(
          JSON.parse(frame.toString()),
        ).context;
        const key = JSON.stringify(snapshot);
        if (key !== previous) {
          previous = key;
          return snapshot;
        }
      }
    });
  } finally {
    controller.abort();
    queue.destroy();
    await writing.catch((error: unknown) => {
      if (!(error instanceof Error && error.name === "AbortError")) throw error;
    });
  }
}
it("streams only the selected Codex thread's last input and resets text shares after compaction", async ({
  onTestFinished,
}) => {
  const home = await mkdtemp(join(tmpdir(), "agent-context-"));
  const folder = join(home, "sessions", "2026", "12", "11");
  await mkdir(folder, { recursive: true });
  const thread = randomUUID();
  const path = join(folder, `rollout-2026-12-11T01-02-03-${thread}.jsonl`);
  const row = (type: string, payload: unknown) => {
    return JSON.stringify({ type, payload }) + "\n";
  };
  const usage = (input: number) => {
    return row("event_msg", {
      type: "token_count",
      info: {
        last_token_usage: { input_tokens: input },
        total_token_usage: { input_tokens: 999999 },
        model_context_window: 258400,
      },
    });
  };
  await writeFile(
    path,
    row("response_item", {
      type: "custom_tool_call_output",
      output: "private",
    }) + usage(100),
  );
  await writeFile(
    join(folder, `rollout-other-${randomUUID()}.jsonl`),
    usage(123),
  );
  onTestFinished(() => {
    return rm(home, { recursive: true, force: true });
  });
  await withContextStream(contextService(home, thread), async (read) => {
    expect(await read()).toEqual({
      runtime: "codex",
      input: 100,
      window: 258400,
      bytes: { instructions: 0, assistant: 0, user: 0, calls: 0, results: 7 },
    });
    await appendFile(
      path,
      row("compacted", {
        replacement_history: [
          { type: "message", role: "user", content: [{ text: "新" }] },
        ],
      }) + usage(30),
    );
    expect(await read()).toEqual({
      runtime: "codex",
      input: 30,
      window: 258400,
      bytes: { instructions: 0, assistant: 0, user: 3, calls: 0, results: 0 },
    });
  });
});

it("streams the Claude parent session, counts cache reads and writes once, and discards pre-compaction messages", async ({
  onTestFinished,
}) => {
  const home = await mkdtemp(join(tmpdir(), "claude-context-"));
  onTestFinished(() => {
    return rm(home, { recursive: true, force: true });
  });
  const folder = join(
    home,
    "projects",
    CANONICAL_WORKING_DIR.replaceAll("/", "-"),
  );
  await mkdir(folder, { recursive: true });
  const thread = randomUUID();
  const path = join(folder, thread + ".jsonl");
  const line = (value: unknown) => {
    return JSON.stringify(value) + "\n";
  };
  const message = { role: "user", content: "hello" };
  const answer = {
    role: "assistant",
    content: [{ type: "text", text: "新" }],
    usage: {
      input_tokens: 47,
      cache_creation_input_tokens: 31,
      cache_read_input_tokens: 220,
    },
  };
  await writeFile(
    path,
    line({
      type: "api-request-shape",
      shape: { system: [{ type: "text", text: "sys" }] },
    }) +
      line({ type: "api-request-blob", message }) +
      line({ type: "user", message }) +
      line({ type: "assistant", message: answer }) +
      line({
        type: "assistant",
        isSidechain: true,
        message: { ...answer, usage: { input_tokens: 999 } },
      }),
  );
  await withContextStream(contextService(home, thread, true), async (read) => {
    expect(await read()).toEqual({
      runtime: "claude-code",
      input: 298,
      window: null,
      bytes: { instructions: 3, user: 5, assistant: 3, calls: 0, results: 0 },
    });
    await appendFile(
      path,
      line({ type: "system", subtype: "compact_boundary" }) +
        line({ type: "user", message: { role: "user", content: "sum" } }),
    );
    expect(await read()).toEqual({
      runtime: "claude-code",
      input: null,
      window: null,
      bytes: { instructions: 3, user: 3, assistant: 0, calls: 0, results: 0 },
    });
  });
});

it("uses the Pi SDK projection and clears stale usage while compaction settles", async () => {
  let compact = false;
  const service = piContextService(() => {
    return {
      tokens: compact ? null : 511,
      contextWindow: 1000,
      systemPrompt: "sys",
      messages: compact
        ? [{ role: "compactionSummary", summary: "short" }]
        : [
            { role: "user", content: "u" },
            {
              role: "assistant",
              content: [
                { type: "thinking", thinking: "hidden" },
                { type: "toolCall", arguments: { x: 1 } },
              ],
            },
            {
              role: "toolResult",
              content: [
                { type: "text", text: "ok" },
                { type: "image", data: "ignored" },
              ],
            },
          ],
    };
  });
  await withContextStream(service, async (read) => {
    expect(await read()).toEqual({
      runtime: "pi",
      input: 511,
      window: 1000,
      bytes: { instructions: 3, user: 1, assistant: 0, calls: 7, results: 2 },
    });
    compact = true;
    expect(await read()).toEqual({
      runtime: "pi",
      input: null,
      window: 1000,
      bytes: { instructions: 8, user: 0, assistant: 0, calls: 0, results: 0 },
    });
  });
});

it("passes the most recent ACP window to the local node and stops on malformed frames", async () => {
  const input = new PassThrough();
  const controller = new AbortController();
  const service = acpContextService(
    input,
    () => {
      return controller.abort();
    },
    controller.signal,
  );
  const frame = {
    runtime: "antigravity",
    input: 31,
    window: 4096,
    bytes: { instructions: 0, user: 3, assistant: 2, calls: 4, results: 5 },
  };
  input.write(JSON.stringify(frame) + "\n");
  await withContextStream(service, async (read) => {
    expect(await read()).toEqual(frame);
    input.write(JSON.stringify({ ...frame, input: 20 }) + "\n");
    expect(await read()).toEqual({ ...frame, input: 20 });
  });
  input.write(JSON.stringify({ ...frame, content: "private" }) + "\n");
  expect(controller.signal.aborted).toBe(true);
  input.destroy();
});

it.for([
  {
    runtime: "Codex",
    claude: false,
    session: (home: string, thread: string) => {
      return join(
        home,
        "sessions",
        "2026",
        "12",
        "11",
        `rollout-2026-12-11T01-02-03-${thread}.jsonl`,
      );
    },
    line: { type: "compacted", payload: {} },
  },
  {
    runtime: "Claude Code",
    claude: true,
    session: (home: string, thread: string) => {
      return join(
        home,
        "projects",
        CANONICAL_WORKING_DIR.replaceAll("/", "-"),
        thread + ".jsonl",
      );
    },
    line: { type: "system", subtype: "compact_boundary" },
  },
])(
  "sends only the latest $runtime subagents to opted-in viewers and keeps them out of completion diagnostics",
  async ({ claude, session, line }, { onTestFinished }) => {
    const home = await mkdtemp(join(tmpdir(), "live-agents-"));
    const input = new PassThrough();
    const controller = new AbortController();
    const thread = randomUUID();
    const path = session(home, thread);
    await mkdir(dirname(path), { recursive: true });
    await writeFile(path, JSON.stringify(line) + "\n");
    const context = contextService(home, thread, claude, input);
    onTestFinished(async () => {
      controller.abort();
      input.destroy();
      await rm(home, { recursive: true, force: true });
    });
    context.start(controller.signal);
    const agent = {
      id: 0,
      name: "Ada",
      task: "review",
      status: "completed",
      elapsed: 42,
      activity: null,
    };
    input.write(
      JSON.stringify({ subagents: [{ ...agent, status: "running" }] }) + "\n",
    );
    input.write(JSON.stringify({ subagents: [agent] }) + "\n");
    let enabled = false;
    const frames = new PassThrough({ objectMode: true });
    const writing = context.stream(
      controller.signal,
      (chunk) => {
        frames.write(chunk);
        return Promise.resolve();
      },
      () => {
        return enabled;
      },
    );
    try {
      const iterator = frames[Symbol.asyncIterator]();
      const read = async () => {
        const frame: Buffer = (await iterator.next()).value;
        return liveRunDiagnosticsSchema.parse(JSON.parse(frame.toString()));
      };
      const legacy = await read();
      expect(legacy.subagents).toBeUndefined();
      enabled = true;
      const current = await read();
      expect(current.subagents).toEqual([agent]);
      expect(
        runDiagnosticsSchema.safeParse({ subagents: current.subagents })
          .success,
      ).toBe(false);
    } finally {
      controller.abort();
      frames.destroy();
      await expect(writing).rejects.toMatchObject({ name: "AbortError" });
    }
  },
);

it("streams Pi live subagents only to opted-in viewers and keeps them out of completion diagnostics", async ({
  onTestFinished,
}) => {
  const runDir = await mkdtemp(join(tmpdir(), "pi-agents-context-"));
  const controller = new AbortController();
  onTestFinished(async () => {
    controller.abort();
    await rm(runDir, { recursive: true, force: true });
  });

  const agentDir = join(runDir, "1");
  const stdoutPath = join(agentDir, "stdout");
  await mkdir(agentDir, { recursive: true });
  await writeFile(
    join(agentDir, "task"),
    JSON.stringify({
      handle: "00000000-0000-4000-8000-000000000001",
      pid: 4242,
      name: "Reviewer",
      task: "Check test coverage",
    }),
  );
  await writeFile(
    stdoutPath,
    JSON.stringify({ type: "agent_start" }) +
      "\n" +
      JSON.stringify({
        type: "tool_execution_start",
        toolCallId: "t1",
        toolName: "bash",
        args: { command: "SECRET_COMMAND" },
      }) +
      "\n",
  );

  const context = piContextService(() => {
    return {
      tokens: 120,
      contextWindow: 1000,
      systemPrompt: "sys",
      messages: [{ role: "user", content: "hi" }],
    };
  }, runDir);
  context.start(controller.signal);

  let enabled = false;
  const frames = new PassThrough({ objectMode: true });
  const writing = context.stream(
    controller.signal,
    (chunk) => {
      frames.write(chunk);
      return Promise.resolve();
    },
    () => {
      return enabled;
    },
  );

  try {
    const iterator = frames[Symbol.asyncIterator]();
    const read = async () => {
      const frame: Buffer = (await iterator.next()).value;
      return liveRunDiagnosticsSchema.parse(JSON.parse(frame.toString()));
    };

    const legacy = await read();
    expect(legacy.context?.runtime).toBe("pi");
    expect(legacy.subagents).toBeUndefined();

    enabled = true;
    let live = await read();
    while (!live.subagents) {
      live = await read();
    }
    expect(live.subagents).toEqual([
      {
        id: 0,
        name: "Reviewer",
        task: "Check test coverage",
        status: "running",
        activity: "command",
        elapsed: expect.any(Number),
      },
    ]);
    expect(JSON.stringify(live)).not.toContain("SECRET_COMMAND");
    expect(
      runDiagnosticsSchema.safeParse({ subagents: live.subagents }).success,
    ).toBe(false);

    await appendFile(
      stdoutPath,
      JSON.stringify({
        type: "tool_execution_end",
        toolCallId: "t1",
        toolName: "bash",
        isError: false,
      }) +
        "\n" +
        JSON.stringify({
          type: "message_end",
          message: { role: "assistant", stopReason: "stop" },
        }) +
        "\n" +
        JSON.stringify({ type: "agent_end" }) +
        "\n",
    );
    await rm(agentDir, { recursive: true, force: true });

    let finished = await read();
    while (finished.subagents?.[0]?.status !== "completed") {
      finished = await read();
    }
    expect(finished.subagents).toEqual([
      {
        id: 0,
        name: "Reviewer",
        task: "Check test coverage",
        status: "completed",
        activity: null,
        elapsed: expect.any(Number),
      },
    ]);
  } finally {
    controller.abort();
    frames.destroy();
    await expect(writing).rejects.toMatchObject({ name: "AbortError" });
  }
});

it("streams Antigravity live subagents only to opted-in viewers and rejects malformed context frames", async ({
  onTestFinished,
}) => {
  const dataDir = await mkdtemp(join(tmpdir(), "agy-agents-context-"));
  const input = new PassThrough();
  const controller = new AbortController();
  const sessionId = randomUUID();
  const subagentId = randomUUID();
  onTestFinished(async () => {
    controller.abort();
    input.destroy();
    await rm(dataDir, { recursive: true, force: true });
  });

  const subagentsDir = join(
    dataDir,
    "brain",
    sessionId,
    ".system_generated",
    "subagents",
  );
  const logsDir = join(
    dataDir,
    "brain",
    subagentId,
    ".system_generated",
    "logs",
  );
  await mkdir(subagentsDir, { recursive: true });
  await mkdir(logsDir, { recursive: true });
  await writeFile(
    join(subagentsDir, `${subagentId}.json`),
    JSON.stringify({
      conversationId: subagentId,
      subagentDescriptor: { role: "Codebase Researcher", typeName: "explorer" },
      state: "SUBAGENT_STATE_ALIVE",
      spawnStepIndex: 2,
    }),
  );
  await writeFile(
    join(logsDir, "transcript.jsonl"),
    JSON.stringify({
      step_index: 1,
      type: "PLANNER_RESPONSE",
      status: "DONE",
      tool_calls: [
        { name: "run_command", args: { CommandLine: "SECRET_COMMAND" } },
      ],
    }) + "\n",
  );

  vi.stubEnv("OKOU_HARNESS_VERSION", "invalid");
  const context = acpContextService(
    input,
    () => {
      return controller.abort();
    },
    controller.signal,
    { dataDir, sessionId, pollIntervalMs: 5 },
  );
  const frame = {
    runtime: "antigravity",
    input: 64,
    window: 4096,
    bytes: { instructions: 0, user: 3, assistant: 2, calls: 4, results: 5 },
  };
  input.write(JSON.stringify(frame) + "\n");
  context.start(controller.signal);

  let enabled = false;
  const frames = new PassThrough({ objectMode: true });
  const writing = context.stream(
    controller.signal,
    (chunk) => {
      frames.write(chunk);
      return Promise.resolve();
    },
    () => {
      return enabled;
    },
    () => {
      return true;
    },
  );

  try {
    const iterator = frames[Symbol.asyncIterator]();
    const read = async () => {
      const chunk: Buffer = (await iterator.next()).value;
      return liveRunDiagnosticsSchema.parse(JSON.parse(chunk.toString()));
    };

    const legacy = await read();
    expect(legacy.context).toEqual(frame);
    expect(legacy.harness).toBeUndefined();
    expect(legacy.subagents).toBeUndefined();

    enabled = true;
    let live = await read();
    while (!live.subagents?.length) {
      live = await read();
    }
    expect(live.subagents).toEqual([
      {
        id: 0,
        name: "Codebase Researcher",
        task: "explorer",
        status: "running",
        activity: "command",
        elapsed: expect.any(Number),
      },
    ]);
    expect(JSON.stringify(live)).not.toContain("SECRET_COMMAND");
    expect(
      runDiagnosticsSchema.safeParse({ subagents: live.subagents }).success,
    ).toBe(false);

    input.write(JSON.stringify({ ...frame, runtime: "invalid" }) + "\n");
    await expect(writing).rejects.toMatchObject({ name: "AbortError" });
    expect(controller.signal.aborted).toBe(true);
  } finally {
    controller.abort();
    frames.destroy();
    await writing.catch(() => {});
  }
});

it.each([
  ["claude-code", "2.1.357"],
  ["codex", "0.180.0"],
  ["antigravity", "1.6.2"],
  ["pi", "1.2.3+okou.0123456789ab"],
] as const)(
  "reports the active %s build before the first context sample",
  async (framework, version) => {
    const node = await agentContextFixture();
    vi.stubEnv("OKOU_TOKEN", node.env.OKOU_TOKEN);
    vi.stubEnv("OKOU_HARNESS_VERSION", framework === "pi" ? "9.9.9" : version);
    const lifetime = new AbortController();
    function source() {
      switch (framework) {
        case "pi":
          return piContextService(() => {
            return undefined;
          });
        case "antigravity":
          return acpContextService(
            new PassThrough(),
            () => {},
            lifetime.signal,
          );
        default:
          return contextService(
            tmpdir(),
            randomUUID(),
            framework === "claude-code",
          );
      }
    }
    const context = source();
    const publishing = publishSandbox(
      { ports: [], context, log: console.error, ready: () => {} },
      lifetime.signal,
    );
    try {
      await node.register();
      const stats = node.connect("V");
      const activity = node.connect("TV");
      for (const viewer of [stats, activity]) {
        const frame = await viewer.next();
        expect(liveRunDiagnosticsSchema.parse(frame).harness).toEqual({
          framework,
          version,
        });
        expect(frame).not.toHaveProperty("cliVersion");
        expect(runDiagnosticsSchema.safeParse(frame).success).toBe(false);
      }
    } finally {
      lifetime.abort();
      await publishing;
    }
  },
);

it("keeps Grok context and opt-in progress on the current ACP publication", async () => {
  const node = await agentContextFixture();
  vi.stubEnv("OKOU_TOKEN", node.env.OKOU_TOKEN);
  vi.stubEnv("OKOU_HARNESS_VERSION", "1.0.122");
  const controller = new AbortController();
  const input = new PassThrough();
  const context = acpContextService(
    input,
    () => {
      return controller.abort();
    },
    controller.signal,
    "grok",
  );
  const publishing = publishSandbox(
    { ports: [], context, log: console.error, ready: () => {} },
    controller.signal,
  );
  const sample = {
    runtime: "grok",
    input: null,
    window: 256_000,
    bytes: { instructions: 0, user: 8, assistant: 0, calls: 0, results: 0 },
  };
  const agent = {
    id: 0,
    name: "Review",
    task: "general-purpose",
    status: "running",
    activity: "search",
    elapsed: 1,
  };
  try {
    await node.register();
    const stats = node.connect("V");
    const harness = { framework: "grok", version: "1.0.122" };
    expect(await stats.next()).toEqual({ harness });
    input.write(JSON.stringify({ context: sample, subagents: [agent] }) + "\n");
    expect(await stats.next()).toEqual({ harness, context: sample });
    const activity = node.connect("TV");
    const progress = async (status: string) => {
      for (;;) {
        const frame = liveRunDiagnosticsSchema.parse(await activity.next());
        if (frame.harness && frame.subagents?.[0]?.status === status)
          return frame;
      }
    };
    const active = await progress("running");
    expect(active).toEqual({
      harness,
      context: sample,
      subagents: [{ ...agent, elapsed: expect.any(Number) }],
    });
    const done = { ...agent, status: "completed", activity: null, elapsed: 5 };
    const measured = { ...sample, input: 1774 };
    input.write(
      JSON.stringify({ context: measured, subagents: [done] }) + "\n",
    );
    expect(await progress("completed")).toEqual({
      context: measured,
      harness,
      subagents: [done],
    });
    expect(await stats.next()).toEqual({ harness, context: measured });
    expect(runDiagnosticsSchema.safeParse(active).success).toBe(false);
    input.end();
    await publishing;
    expect(controller.signal.aborted).toBe(true);
  } finally {
    controller.abort();
    input.destroy();
    await publishing;
  }
});

it("submits only the latest raw evidence on subscribe and reconnect", async () => {
  const node = await agentContextFixture();
  vi.stubEnv("OKOU_TOKEN", node.env.OKOU_TOKEN);
  vi.stubEnv("OKOU_RUN_ACTIVITY", "1");
  vi.stubEnv("OKOU_HARNESS_VERSION", "1.6.2");
  const input = new PassThrough();
  const lifetime = new AbortController();
  const context = acpContextService(
    input,
    () => {
      lifetime.abort();
    },
    lifetime.signal,
  );
  vi.stubEnv("OKOU_ACTIVITY_SNAPSHOT", node.activity);
  const updates = new EventEmitter();
  const requests: unknown[] = [];
  const panel = {
    tasks: [{ id: "check", label: "Review release", status: "inProgress" }],
    connectors: [],
    connections: [],
  };
  fixture.use(
    http.post(
      "https://api.okou.ai/api/webhooks/run/activity",
      async ({ request }) => {
        requests.push(await request.json());
        updates.emit("post");
        return HttpResponse.json({ activity: { panel } });
      },
    ),
  );
  const publishing = publishSandbox(
    { ports: [], context, log: console.error, ready: () => {} },
    lifetime.signal,
  );
  try {
    await node.register();
    const popover = node.connect("S");
    const update = (tokens: number) => {
      const frame = {
        runtime: "antigravity",
        input: tokens,
        window: 4096,
        bytes: { instructions: 0, user: 3, assistant: 2, calls: 4, results: 5 },
      };
      input.write(JSON.stringify(frame) + "\n");
      return frame;
    };
    const first = await node.record("Inspect");
    const frame = update(1);
    const initial = await popover.next();
    expect(initial.context).toStrictEqual(frame);
    expect(initial.harness).toBeUndefined();
    expect(requests).toEqual([]);
    const posted = once(updates, "post");
    const viewer = node.connect("T");
    await posted;
    expect(requests).toMatchObject([
      { runId: node.env.OKOU_RUN_ID, entries: first },
    ]);
    expect((await viewer.next()).context).toEqual(frame);
    const inBetween = update(2);
    expect((await popover.next()).context).toEqual(inBetween);
    // The next activity frame still contains only diagnostics after the POST.
    const nextFrame = await viewer.next();
    expect(nextFrame.context).toEqual(inBetween);
    expect(nextFrame.panel).toBeUndefined();
    expect(nextFrame.harness).toBeUndefined();
    // Node can forward the version selector in a separate socket write.
    viewer.socket.write("V");
    expect(await viewer.next()).toMatchObject({
      context: inBetween,
      harness: { framework: "antigravity", version: "1.6.2" },
    });
    expect(requests).toHaveLength(1);
    const closed = once(viewer.socket, "close");
    viewer.socket.end();
    await closed;

    await node.record("Patch");
    const last = await node.record("Verify");
    const latest = update(3);
    expect((await popover.next()).context).toEqual(latest);
    expect(requests).toHaveLength(1);
    const resumed = once(updates, "post");
    const next = node.connect("T");
    await resumed;
    expect(requests).toMatchObject([{ entries: first }, { entries: last }]);
    next.socket.destroy();
  } finally {
    lifetime.abort();
    await publishing;
  }
});

it(
  "shares one five-second poll and reuses the previous tasks on the next update",
  { timeout: 12000 },
  async () => {
    const node = await agentContextFixture();
    vi.stubEnv("OKOU_TOKEN", node.env.OKOU_TOKEN);
    vi.stubEnv("OKOU_RUN_ACTIVITY", "1");
    const updates = new EventEmitter();
    const requests: unknown[] = [];
    vi.stubEnv("OKOU_ACTIVITY_SNAPSHOT", node.activity);
    const initial = await node.record("Collect");
    const panel = {
      tasks: [{ id: "collect", label: "Collect data", status: "inProgress" }],
      connectors: [],
      connections: [],
    };
    fixture.use(
      http.post(
        "https://api.okou.ai/api/webhooks/run/activity",
        async ({ request }) => {
          requests.push(await request.json());
          updates.emit("post");
          return HttpResponse.json({ activity: { panel } });
        },
      ),
    );
    const lifetime = new AbortController();
    const publishing = publishSandbox(
      {
        ports: [],
        context: piContextService(() => {
          return {
            systemPrompt: "",
            messages: [],
            tokens: 1,
            contextWindow: 128,
          };
        }),
        log: console.error,
        ready: () => {
          return undefined;
        },
      },
      lifetime.signal,
    );
    try {
      await node.register();
      const popover = node.connect("S");
      expect((await popover.next()).panel).toBeUndefined();
      expect(requests).toHaveLength(0);
      const started = once(updates, "post");
      const first = node.connect("T");
      await started;
      const second = node.connect("T");
      expect((await second.next()).context).toBeDefined();
      expect(requests).toHaveLength(1);
      first.socket.destroy();
      const changed = once(updates, "post");
      const updated = await node.record("Check");
      await changed;
      expect(requests).toMatchObject([
        { entries: initial },
        { entries: updated, provisionalActivity: { panel } },
      ]);
      second.socket.destroy();
    } finally {
      lifetime.abort();
      await publishing.catch((error: unknown) => {
        if (!(error instanceof Error && error.name === "AbortError"))
          throw error;
      });
    }
  },
);
