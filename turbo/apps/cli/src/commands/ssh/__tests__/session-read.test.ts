import childProcess, { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";
import { beforeEach, describe, expect, it, onTestFinished, vi } from "vitest";
import { testContext } from "../../../test/cli-context";
import { capturedRunToken } from "../../../test/fixtures/captured-run-token";

vi.mock("node:child_process", async (load) => {
  const actual = await load<typeof import("node:child_process")>();
  return { ...actual, spawn: vi.fn() };
});

const cli = testContext();
beforeEach(() => {
  vi.stubEnv("OKOU_TOKEN", capturedRunToken(["ssh:read", "ssh:write"]));
});

const id = "b0000000-0000-4000-8000-000000000001";
const host = "a0000000-0000-4000-8000-000000000001";
const session = {
  session_id: id,
  ssh_connection_id: host,
  generation: 7,
  state: { type: "running" },
  effects: "unknown",
  stdin_closed: false,
  oldest_cursor: 0,
  end_cursor: 0,
};
function page(cursor: number, bytes: Buffer, end: number, chunkSize = 4096) {
  const chunks = [];
  for (let offset = 0; offset < bytes.length; offset += chunkSize)
    chunks.push({
      cursor: cursor + offset,
      stream: "stdout",
      data: bytes.subarray(offset, offset + chunkSize).toString("base64"),
    });
  return {
    type: "read",
    session: { ...session, end_cursor: end },
    chunks,
    wait_expired: false,
    next_cursor: cursor + bytes.length,
  };
}
type Reply =
  { data: unknown; mode?: "extra"; exit?: number } | { hang: () => void };

// One invocation owns its helper processes, their IPC receipts and both streams.
function reader(...replies: Reply[]) {
  const requests: unknown[] = [];
  const expected = replies.length;
  const children = new Set<childProcess.ChildProcess>();
  const boundary = vi
    .mocked(spawn)
    .mockImplementation((file, args, options) => {
      expect(file).toBe("/usr/local/bin/runner-rpc-client");
      expect(args).toEqual([]);
      expect(options).toEqual({ stdio: ["pipe", "pipe", "pipe"] });
      const reply = replies.shift();
      if (!reply) throw new Error("Unexpected SSH page request");
      const child = childProcess.spawn(
        "python3",
        [
          "-S",
          fileURLToPath(
            new URL(
              "../../../test/fixtures/ssh-read-helper.py",
              import.meta.url,
            ),
          ),
        ],
        {
          stdio: ["pipe", "pipe", "pipe", "ipc"],
          env: {
            SSH_READ_RESPONSE: JSON.stringify({
              type: "result",
              data: "hang" in reply ? null : reply.data,
            }),
            SSH_READ_MODE: "hang" in reply ? "hang" : (reply.mode ?? "normal"),
            SSH_READ_EXIT: String("hang" in reply ? 0 : (reply.exit ?? 0)),
          },
        },
      );
      children.add(child);
      child.once("close", () => {
        children.delete(child);
      });
      // The helper sends this only after reading the entire request through EOF.
      child.on("message", (message: unknown) => {
        requests.push(message);
        if ("hang" in reply) reply.hang();
      });
      return child;
    });
  onTestFinished(async () => {
    boundary.mockReset();
    for (const child of children) {
      await new Promise<void>((resolve) => {
        child.once("close", () => {
          resolve();
        });
        child.kill("SIGKILL");
      });
    }
  });

  const stdout: Buffer[] = [];
  const stderr: Buffer[] = [];
  function capture(stream: NodeJS.WriteStream, output: Buffer[]) {
    const spy = vi
      .spyOn(stream, "write")
      .mockImplementation((bytes, encoding, done) => {
        output.push(Buffer.from(bytes));
        const callback = typeof encoding === "function" ? encoding : done;
        callback?.();
        return true;
      });
    onTestFinished(() => {
      spy.mockRestore();
    });
    return spy;
  }
  const out = capture(process.stdout, stdout);
  capture(process.stderr, stderr);
  async function plain(...args: string[]) {
    const interrupts = process.listeners("SIGINT");
    const command = await cli.runCli(["ssh", "session", "read", id, ...args]);
    expect(process.listeners("SIGINT")).toEqual(interrupts);
    expect(children.size).toBe(0);
    expect(requests).toHaveLength(expected);
    expect(boundary).toHaveBeenCalledTimes(expected);
    for (const request of requests)
      expect(request).toMatchObject({
        method: "ssh.session.read",
        params: { sessionId: id },
      });
    return command;
  }
  function read(...args: string[]) {
    return plain("--json", ...args);
  }
  function result(): unknown {
    return JSON.parse(Buffer.concat(stdout).toString());
  }
  return { read, plain, result, requests, stdout, stderr, out };
}

// Only substitute the two platform deadlines. Deliver a real abort after
// request EOF or a blocked write, then verify the budgets the CLI requested.
function deadlines() {
  const collection = new AbortController();
  const report = new AbortController();
  const timeout = vi
    .spyOn(AbortSignal, "timeout")
    .mockReturnValueOnce(collection.signal)
    .mockReturnValueOnce(report.signal);
  onTestFinished(() => {
    timeout.mockRestore();
  });
  function expire(controller: AbortController) {
    controller.abort(new DOMException("Read deadline elapsed", "TimeoutError"));
  }
  return {
    expireCollection() {
      expire(collection);
    },
    expireReport() {
      expire(report);
    },
    check(reportMs: number) {
      expect(timeout.mock.calls).toEqual([[35_000], [reportMs]]);
    },
  };
}

function blockOutput(out: ReturnType<typeof reader>["out"]) {
  return new Promise<{ bytes: Buffer; release: () => void }>((resolve) => {
    out.mockImplementationOnce((bytes, encoding, done) => {
      const callback = typeof encoding === "function" ? encoding : done;
      if (!callback) throw new Error("Missing write completion");
      let pending = true;
      function release() {
        if (pending) {
          pending = false;
          callback?.();
        }
      }
      onTestFinished(release);
      resolve({ bytes: Buffer.from(bytes), release });
      return false;
    });
  });
}

describe("okou ssh session read", () => {
  it.each(["json", "human"])(
    "passes retained Runner text through %s output",
    async (format) => {
      const message =
        "Runner retained this session's authentication failure. 认证失败 🧭";
      const { read, plain, result, requests, stderr } = reader({
        data: {
          ...page(0, Buffer.alloc(0), 0),
          session: {
            ...session,
            state: { type: "failed", failure_reason: "authentication_failed" },
            effects: "not_started",
          },
          diagnostic_text: message,
        },
      });
      if (format === "json") {
        expect((await read("--wait", "0")).code).toBe(0);
        expect(result()).toMatchObject({
          diagnostic_text: message,
          stop_reason: "terminal",
          failure: null,
        });
      } else {
        expect((await plain("--wait", "0")).code).toBe(0);
        expect(Buffer.concat(stderr).toString()).toContain(message);
      }
      expect(requests).toHaveLength(1);
      expect(requests[0]).toMatchObject({
        method: "ssh.session.read",
        params: { sessionId: id },
      });
    },
  );

  it("waits once by default and treats quiet wait expiry as successful observation", async () => {
    const { read, result, requests } = reader({
      data: { ...page(0, Buffer.alloc(0), 0), wait_expired: true },
    });
    expect((await read()).code).toBe(0);
    expect(result()).toMatchObject({
      stop_reason: "wait_elapsed",
      failure: null,
      session: { state: { type: "running" } },
      next_cursor: 0,
      more_available: false,
      limits: { wait_seconds: 10, max_bytes: 16384 },
      next_command: `okou ssh session read ${id} --cursor 0 --wait 10 --max-bytes 16384 --json`,
    });
    expect(requests).toEqual([
      {
        version: 1,
        method: "ssh.session.read",
        params: {
          sessionId: id,
          cursor: 0,
          waitMs: 10000,
          maxBytes: 8192,
          maxChunks: 32,
        },
      },
    ]);
  });

  it("reads immediately with --wait 0 and preserves an explicit starting cursor", async () => {
    const { read, result, requests } = reader({
      data: page(17, Buffer.alloc(0), 17),
    });
    expect((await read("--cursor", "17", "--wait", "0")).code).toBe(0);
    expect(result()).toMatchObject({
      stop_reason: "caught_up",
      next_cursor: 17,
      chunks: [],
      failure: null,
    });
    expect(requests).toMatchObject([{ params: { cursor: 17, waitMs: 0 } }]);
  });

  it("auto-pages without another wait and preserves binary bytes and lost ranges", async () => {
    const first = page(10, Buffer.alloc(8192, 255), 8210);
    const second = page(8202, Buffer.from([0, 1, 255, 2, 3, 4, 5, 6]), 8210);
    const { read, result, requests } = reader(
      {
        data: {
          ...first,
          session: { ...first.session, oldest_cursor: 10 },
          lost: { from: 0, to: 10 },
        },
      },
      { data: second },
    );
    expect((await read("--wait", "0.025")).code).toBe(0);
    expect(result()).toMatchObject({
      stop_reason: "caught_up",
      next_cursor: 8210,
      more_available: false,
      chunks: [...first.chunks, ...second.chunks],
      lost: [{ from: 0, to: 10 }],
      failure: null,
    });
    expect(requests).toMatchObject([
      { params: { cursor: 0, waitMs: 25, maxBytes: 8192 } },
      { params: { cursor: 8202, waitMs: 0, maxBytes: 8192 } },
    ]);
  });

  it("honors the byte budget exactly and still offers continuation for terminal backlog", async () => {
    const terminal = {
      ...session,
      state: { type: "finished", exit: { type: "status", code: 7 } },
      effects: "completed",
      end_cursor: 9000,
    };
    const { read, result, requests } = reader(
      { data: { ...page(0, Buffer.alloc(8192, 97), 9000), session: terminal } },
      { data: { ...page(8192, Buffer.from("tail"), 9000), session: terminal } },
    );
    expect((await read("--max-bytes", "8196")).code).toBe(0);
    expect(result()).toMatchObject({
      stop_reason: "byte_limit",
      next_cursor: 8196,
      more_available: true,
      session: { state: { type: "finished", exit: { code: 7 } } },
      next_command: expect.stringContaining("--cursor 8196"),
    });
    expect(requests).toMatchObject([
      { params: { maxBytes: 8192 } },
      { params: { maxBytes: 4, waitMs: 0 } },
    ]);
  });

  it.each(["finished", "failed"])(
    "drains terminal %s output without equating reader success with remote success",
    async (state) => {
      const remote =
        state === "finished"
          ? { type: "finished", exit: { type: "status", code: 23 } }
          : { type: "failed", failure_reason: "disconnected" };
      const { read, result } = reader({
        data: {
          ...page(0, Buffer.from("done\n"), 5),
          session: {
            ...session,
            end_cursor: 5,
            state: remote,
            effects: state === "finished" ? "completed" : "unknown",
          },
        },
      });
      expect((await read()).code).toBe(0);
      expect(result()).toMatchObject({
        stop_reason: "terminal",
        next_command: null,
        next_cursor: 5,
        more_available: false,
        session: { state: remote },
        failure: null,
      });
    },
  );

  it.each(["chunk", "request"])(
    "bounds tiny-page aggregation by the %s limit",
    async (limit) => {
      const count = limit === "chunk" ? 8 : 64;
      const size = limit === "chunk" ? 32 : 1;
      const pages = Array.from({ length: count }, (_, i) => {
        return {
          data: page(i * size, Buffer.alloc(size, 97), 1000, 1),
        };
      });
      const { read, result, requests } = reader(...pages);
      expect((await read()).code).toBe(0);
      expect(result()).toMatchObject({
        stop_reason: `${limit}_limit`,
        next_cursor: count * size,
        more_available: true,
      });
      expect(requests).toHaveLength(count);
    },
  );

  it.each([
    { chunks: [{ cursor: 1, stream: "stdout", data: "YQ==" }], next_cursor: 2 },
    { chunks: [{ cursor: 0, stream: "stdout", data: "YQ" }], next_cursor: 1 },
    { chunks: [], next_cursor: 1 },
    { chunks: [{ cursor: 0, stream: "stdout", data: "YQ==" }], next_cursor: 0 },
    { lost: { from: 0, to: 1 } },
    { wait_expired: true },
    { session: { ...session, session_id: host, end_cursor: 1 } },
  ])(
    "rejects inconsistent page evidence without advancing the cursor %#",
    async (change) => {
      const { read, result, requests } = reader({
        data: { ...page(0, Buffer.from("a"), 1), ...change },
      });
      expect((await read()).code).toBe(1);
      expect(result()).toMatchObject({
        stop_reason: "failed",
        session: null,
        chunks: [],
        next_cursor: 0,
        more_available: null,
        failure: { failure_reason: "protocol", effects: "unknown" },
      });
      expect(requests).toHaveLength(1);
    },
  );

  it("rejects a page exceeding the requested remaining byte budget", async () => {
    const { read, result } = reader({ data: page(0, Buffer.from("ab"), 2) });
    expect((await read("--max-bytes", "1")).code).toBe(1);
    expect(result()).toMatchObject({
      chunks: [],
      next_cursor: 0,
      failure: { failure_reason: "protocol" },
    });
  });

  it.each(["extra", "exit"])(
    "does not commit a subsequent page without verified EOF/exit: %s",
    async (problem) => {
      const first = page(0, Buffer.from("safe"), 8);
      const { read, result, requests } = reader(
        { data: first },
        {
          data: page(4, Buffer.from("tail"), 8),
          ...(problem === "extra" ? { mode: "extra" as const } : { exit: 1 }),
        },
      );
      expect((await read()).code).toBe(1);
      expect(result()).toMatchObject({
        chunks: first.chunks,
        next_cursor: 4,
        more_available: true,
        stop_reason: "failed",
        failure: { failure_reason: "protocol" },
        next_command: expect.stringContaining("--cursor 4"),
      });
      expect(requests).toHaveLength(2);
    },
  );

  it.each(["interrupt", "collection timeout"])(
    "keeps the verified cursor on %s during the next read",
    async (reason) => {
      const clock = deadlines();
      const first = page(0, Buffer.from("safe"), 8);
      const { read, requests, result } = reader(
        { data: first },
        {
          hang: () => {
            if (reason === "interrupt") process.emit("SIGINT");
            else clock.expireCollection();
          },
        },
      );
      expect((await read()).code).toBe(1);
      clock.check(1000);
      expect(result()).toMatchObject({
        chunks: first.chunks,
        next_cursor: 4,
        more_available: true,
        stop_reason: reason === "interrupt" ? "failed" : "time_limit",
        failure: {
          failure_reason: reason === "interrupt" ? "cancelled" : "timed_out",
        },
        next_command: expect.stringContaining("--cursor 4"),
      });
      expect(requests).toMatchObject([
        { params: { cursor: 0 } },
        { params: { cursor: 4, waitMs: 0 } },
      ]);
    },
  );

  it("stops at the 35-second collection deadline without advancing an unverified cursor", async () => {
    const clock = deadlines();
    const { read, requests, result } = reader({ hang: clock.expireCollection });
    expect((await read()).code).toBe(1);
    clock.check(1000);
    expect(result()).toMatchObject({
      stop_reason: "time_limit",
      session: null,
      chunks: [],
      next_cursor: 0,
      more_available: null,
      failure: { failure_reason: "timed_out", effects: "unknown" },
      next_command: expect.stringContaining("--cursor 0"),
    });
    expect(requests).toHaveLength(1);
  });

  it("directs unavailable sessions to list instead of an endless read retry", async () => {
    const { read, result } = reader({
      data: {
        type: "failed",
        failure_reason: "unavailable",
        effects: "not_started",
      },
    });
    expect((await read()).code).toBe(1);
    expect(result()).toMatchObject({
      next_command: "okou ssh session list",
      session: null,
      failure: { failure_reason: "unavailable" },
    });
  });

  it("prints split UTF-8 as readable text, keeps stderr separate, and labels binary bytes", async () => {
    const utf8 = Buffer.from("你好\n");
    const chunks = [
      {
        cursor: 0,
        stream: "stdout",
        data: utf8.subarray(0, 1).toString("base64"),
      },
      {
        cursor: 1,
        stream: "stdout",
        data: utf8.subarray(1).toString("base64"),
      },
      {
        cursor: 7,
        stream: "stderr",
        data: Buffer.from("warning\n").toString("base64"),
      },
      { cursor: 15, stream: "stdout", data: "AP8=" },
    ];
    const { plain, stdout, stderr } = reader({
      data: { ...page(0, Buffer.alloc(17), 17), chunks },
    });
    expect((await plain()).code).toBe(0);
    expect(Buffer.concat(stdout).toString()).toBe(
      "你好\n[stdout binary bytes 15–17: base64 AP8=]\n",
    );
    expect(Buffer.concat(stderr).toString()).toContain(
      "warning\n\nSSH read: caught_up",
    );
    expect(Buffer.concat(stderr).toString()).toContain("next_cursor=17");
  });

  it("does not invent a remote state when the first read fails", async () => {
    const { plain, stderr } = reader({
      data: { type: "failed", failure_reason: "transport", effects: "unknown" },
    });
    expect((await plain()).code).toBe(1);
    expect(Buffer.concat(stderr).toString()).toContain(
      "observed state=unknown",
    );
    expect(Buffer.concat(stderr).toString()).toContain(
      "more_available=unknown",
    );
    expect(Buffer.concat(stderr).toString()).toContain(
      '"failure_reason":"transport"',
    );
  });

  it.each(["\u001b[31m", "\u0000", "\u009b"])(
    "labels terminal control bytes rather than executing %j",
    async (control) => {
      const bytes = Buffer.from(control);
      const { plain, stdout } = reader({ data: page(0, bytes, bytes.length) });
      expect((await plain()).code).toBe(0);
      expect(Buffer.concat(stdout).toString()).toContain(
        `base64 ${bytes.toString("base64")}`,
      );
      expect(Buffer.concat(stdout).toString()).not.toContain(control);
    },
  );

  it("publishes the continuation only after the consumer acknowledges output", async () => {
    const { plain, stderr, out } = reader({
      data: page(0, Buffer.from("hello"), 5),
    });
    const blocked = blockOutput(out);
    const command = plain();
    const pending = await Promise.race([blocked, command]);
    if (!("release" in pending)) throw new Error("No output to acknowledge");
    const early = Buffer.concat(stderr);
    pending.release();
    expect((await command).code).toBe(0);
    expect(pending.bytes.toString()).toBe("hello");
    expect(early).toHaveLength(0);
    expect(Buffer.concat(stderr).toString()).toContain("next_cursor=5");
  });

  it("reports output failure without claiming a cursor was delivered", async () => {
    const { plain, stderr, out } = reader({
      data: page(0, Buffer.from("hello"), 5),
    });
    out.mockImplementation((_bytes, encoding, done) => {
      const callback = typeof encoding === "function" ? encoding : done;
      const error = new Error("broken output pipe");
      callback?.(error);
      process.stdout.emit("error", error);
      return false;
    });
    const command = await plain();
    expect(command.code).toBe(1);
    expect(command.stderr).toContain("broken output pipe");
    expect(stderr).toEqual([]);
  });

  it.each([
    { reason: "5-second reporting deadline", reportMs: 5000 },
    { reason: "interrupt", reportMs: 5000 },
    { reason: "1-second timeout reporting deadline", reportMs: 1000 },
  ])(
    "exits on $reason while JSON output is blocked without replay",
    async ({ reason, reportMs }) => {
      const collecting = reportMs === 1000;
      const clock = deadlines();
      const { read, requests, stderr, out } = reader(
        collecting
          ? { hang: clock.expireCollection }
          : { data: page(0, Buffer.from("hello"), 5) },
      );
      const errors = process.stdout.listeners("error");
      const blocked = blockOutput(out);
      const command = read();
      const pending = await Promise.race([blocked, command]);
      if (!("release" in pending))
        throw new Error("No JSON write to interrupt");
      if (reason === "interrupt") process.emit("SIGINT");
      else clock.expireReport();
      const res = await command;
      // A late write callback must not trigger a second write or another read.
      pending.release();
      clock.check(reportMs);
      expect(process.stdout.listeners("error")).toEqual(errors);
      expect(JSON.parse(pending.bytes.toString())).toMatchObject(
        collecting
          ? {
              stop_reason: "time_limit",
              failure: { failure_reason: "timed_out" },
              next_cursor: 0,
            }
          : { stop_reason: "caught_up", failure: null, next_cursor: 5 },
      );
      expect(res.code).toBe(1);
      expect(res.stderr).toContain(
        reason === "interrupt" ? "aborted" : "Read deadline elapsed",
      );
      expect(requests).toHaveLength(1);
      expect(out).toHaveBeenCalledOnce();
      expect(stderr).toEqual([]);
    },
  );

  it.each([
    ["--wait", "-1"],
    ["--wait", "31"],
    ["--wait", "0.0001"],
    ["--wait", "NaN"],
    ["--max-bytes", "0"],
    ["--max-bytes", "65537"],
    ["--cursor", "1.1"],
  ])("rejects invalid %s %s before helper dispatch", async (...args) => {
    const { read } = reader();
    expect((await read(...args)).code).toBe(1);
    expect(spawn).not.toHaveBeenCalled();
  });
});
