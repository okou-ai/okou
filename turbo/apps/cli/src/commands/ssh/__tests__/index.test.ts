import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { testContext } from "../../../test/cli-context";
import { capturedRunToken } from "../../../test/fixtures/captured-run-token";
import { lines, runner } from "./runner";

vi.mock("node:child_process", async (load) => {
  const actual = await load<typeof import("node:child_process")>();
  return { ...actual, spawn: vi.fn() };
});
const cli = testContext();
const host = randomUUID();
const session = randomUUID();
const sample = "printf '%s' '$HOME; literal'\n";
const exec = ["exec", host, "--command", sample];
const ssh = (...args: string[]) => {
  return cli.runCli(["ssh", ...args]);
};
const result = (data: unknown) => {
  return { type: "result", data };
};
const started = { type: "started", session_id: session };
const submitted = {
  type: "submitted",
  session_id: session,
  effects: "unknown",
};
const unavailable = {
  type: "error",
  code: "unknown_method",
  delivery: "not_dispatched",
};
const accepted = { type: "event", data: { type: "accepted" } };
const counts = {
  stdout_bytes: 0,
  stderr_bytes: 0,
  stdout_truncated: false,
  stderr_truncated: false,
};
const success = {
  type: "finished",
  effects: "completed",
  exit: { type: "status", code: 0 },
  ...counts,
};
function chunk(stream: string, bytes: Buffer) {
  return {
    type: "event",
    data: { type: "output", stream, data: bytes.toString("base64") },
  };
}
function capabilities(...grants: string[]) {
  vi.stubEnv("OKOU_TOKEN", capturedRunToken(grants));
}
beforeEach(() => {
  return capabilities("ssh:write", "ssh:read");
});

async function exchange(
  args: string[],
  reply: Buffer,
  expectedCode: number,
  helperCode = 0,
) {
  const rpc = await runner(cli, reply, helperCode);
  const res = await ssh(...args, "--json");
  expect(res.code, res.stderr).toBe(expectedCode);
  expect(res.stderr).toBe("");
  expect(res.stdout).not.toContain("private-helper-detail");
  const request = await rpc.request();
  if (args[0] === "exec")
    expect(request).toEqual({
      version: 1,
      method: "ssh.exec",
      params: { sshConnectionId: host, command: args[3] },
    });
  return { request, body: JSON.parse(res.stdout) as unknown };
}

describe("retained SSH sessions", () => {
  it.each([
    {
      name: "a PTY command",
      args: ["--command", sample, "--pty"],
      program: { type: "exec", command: sample },
      pty: true,
    },
    {
      name: "an interactive shell",
      args: ["--shell"],
      program: { type: "shell" },
      pty: false,
    },
  ])(
    "admits $name once without claiming completion",
    async ({ args, program, pty }) => {
      const reply = await exchange(
        ["session", "start", host, ...args],
        lines(result(started)),
        0,
      );
      expect(reply.request).toEqual({
        version: 1,
        method: "ssh.session.start",
        params: { sshConnectionId: host, program, pty },
      });
      expect(reply.body).toEqual(started);
    },
  );
  const info = {
    session_id: session,
    ssh_connection_id: host,
    generation: 2,
    state: { type: "failed", failure_reason: "authentication_failed" },
    effects: "not_started",
    stdin_closed: true,
    oldest_cursor: 0,
    end_cursor: 0,
  };
  it("reports setup failure separately from a remote exit", async () => {
    const status = { type: "status", session: info };
    const reply = await exchange(
      ["session", "status", session],
      lines(result(status)),
      0,
    );
    expect(reply.body).toEqual(status);
    expect(reply.request).toMatchObject({
      method: "ssh.session.status",
      params: { sessionId: session },
    });
  });
  it("recovers the admitted session and connection IDs through list", async () => {
    const inventory = {
      type: "sessions",
      sessions: [
        {
          ...info,
          state: { type: "running" },
          effects: "unknown",
          stdin_closed: false,
        },
      ],
    };
    const reply = await exchange(
      ["session", "list"],
      lines(result(inventory)),
      0,
    );
    expect(reply.body).toEqual(inventory);
    expect(reply.request).toMatchObject({
      method: "ssh.session.list",
      params: {},
    });
  });
  it.each([
    {
      op: "write",
      args: ["--base64", "AP8=", "--eof"],
      params: { dataBase64: "AP8=", eof: true },
    },
    { op: "signal", args: ["--signal", "USR2"], params: { signal: "USR2" } },
  ])(
    "reports submission of $op without asserting remote effects",
    async ({ op, args, params }) => {
      const reply = await exchange(
        ["session", op, session, ...args],
        lines(result(submitted)),
        0,
      );
      expect(reply.request).toEqual({
        version: 1,
        method: "ssh.session." + op,
        params: { sessionId: session, ...params },
      });
      expect(reply.body).toEqual(submitted);
    },
  );
  it("matches a mixed-case close request to its canonical ID", async () => {
    const closed = { type: "closed", session_id: session, effects: "unknown" };
    const reply = await exchange(
      ["session", "close", session.toUpperCase()],
      lines(result(closed)),
      0,
    );
    expect(reply.body).toEqual(closed);
    expect(reply.request).toMatchObject({
      method: "ssh.session.close",
      params: { sessionId: session },
    });
  });
  it.each([
    {
      issue: "another session",
      args: ["status", session],
      response: lines(
        result({
          type: "status",
          session: { ...info, session_id: randomUUID() },
        }),
      ),
    },
    {
      issue: "another method",
      args: ["status", session],
      response: lines(result(started)),
    },
    {
      issue: "two admissions",
      args: ["start", host, "--shell"],
      response: lines(result(started), result(started)),
    },
  ])("refuses $issue without replay", async ({ args, response }) => {
    const reply = await exchange(["session", ...args], response, 1);
    expect(reply.body).toEqual({
      type: "failed",
      failure_reason: "protocol",
      effects: "unknown",
    });
  });
  it("keeps an unsupported start distinct from one-shot execution", async () => {
    const reply = await exchange(
      ["session", "start", host, "--shell"],
      lines(unavailable),
      1,
      1,
    );
    expect(reply.request).toMatchObject({ method: "ssh.session.start" });
    expect(reply.body).toEqual({ ...unavailable, type: "rpc_error" });
  });
});

describe("dispatch safeguards", () => {
  it.each([
    ["unspecified mode", "session", "start", host],
    [
      "conflicting modes",
      "session",
      "start",
      host,
      "--command",
      sample,
      "--shell",
    ],
    ["empty command", "session", "start", host, "--command", ""],
    [
      "oversized session command",
      "session",
      "start",
      host,
      "--command",
      "界".repeat(21846),
    ],
    ["negative offset", "session", "read", session, "--cursor", "-1"],
    [
      "unsafe offset",
      "session",
      "read",
      session,
      "--cursor",
      "9007199254740992",
    ],
    ["missing input", "session", "write", session],
    ["noncanonical input", "session", "write", session, "--base64", "AP8"],
    [
      "two encodings",
      "session",
      "write",
      session,
      "--text",
      "a",
      "--base64",
      "YQ==",
    ],
    [
      "oversized write",
      "session",
      "write",
      session,
      "--text",
      "x".repeat(16385),
    ],
    ["unknown signal", "session", "signal", session, "--signal", "RESET"],
    ["malformed session", "session", "status", "missing"],
    ["hostname", "exec", "test.invalid", "--command", sample],
    ["empty exec", "exec", host, "--command", ""],
    ["oversized ASCII", "exec", host, "--command", "x".repeat(65537)],
    ["oversized UTF-8", "exec", host, "--command", "界".repeat(21846)],
  ])("rejects %s before starting a helper", async (_name, ...args) => {
    const launch = vi.mocked(spawn);
    const res = await ssh(...args, "--json");
    expect(launch).not.toHaveBeenCalled();
    expect(res.code).toBe(1);
    expect(res.stderr).toMatch(/command|cursor|input|signal|ID|base64/i);
    expect(res.stdout).toBe("");
  });
  it.each([
    {
      name: "missing token",
      token: undefined,
      args: exec,
      required: "ssh:write",
    },
    {
      name: "personal token",
      token: "personal",
      args: exec,
      required: "ssh:write",
    },
    {
      name: "session access",
      token: capturedRunToken(["ssh:read"]),
      args: ["session", "list"],
      required: "ssh:write",
    },
    {
      name: "execution",
      token: capturedRunToken(["ssh:read"]),
      args: exec,
      required: "ssh:write",
    },
    {
      name: "inventory",
      token: capturedRunToken(["ssh:write"]),
      args: ["host", "list"],
      required: "ssh:read",
    },
  ])(
    "requires the correct Run grant for $name",
    async ({ token, args, required }) => {
      vi.stubEnv("OKOU_TOKEN", token);
      const launch = vi.mocked(spawn);
      const res = await ssh(...args, "--json");
      expect(launch).not.toHaveBeenCalled();
      expect(res.code).toBe(1);
      expect(res.stderr).toContain("Run token with " + required);
    },
  );
});

describe("single remote execution", () => {
  it.each([
    { name: "shell punctuation", value: sample },
    { name: "65536 UTF-8 bytes", value: "界".repeat(21845) + "!" },
  ])("delivers $name unchanged on stdin and closes it", async ({ value }) => {
    const reply = await exchange(
      ["exec", host, "--command", value],
      lines(accepted, result(success)),
      0,
    );
    expect(reply.body).toMatchObject(success);
  });
  it.each([1, 255, 256, 4294967295])(
    "distinguishes remote status %i from the helper exit",
    async (code) => {
      const exit = { type: "status", code };
      const reply = await exchange(
        exec,
        lines(accepted, result({ ...success, exit })),
        code <= 255 ? code : 1,
      );
      expect(reply.body).toMatchObject({ exit, effects: "completed" });
    },
  );
  it.each([
    "unavailable",
    "authority_failure",
    "invalid_credential",
    "unsupported_credential",
    "credential_resource_limit",
    "unsafe_destination",
    "network_failure",
    "host_key_mismatch",
    "unsupported_host_key",
    "configuration_changed",
    "authentication_failed",
    "protocol",
    "exec_rejected",
    "disconnected",
    "timed_out",
    "cancelled",
    "resource_exhausted",
    "transport",
  ])("preserves a pre-execution %s with no retry", async (reason) => {
    const failed = {
      type: "failed",
      failure_reason: reason,
      effects: "not_started",
      ...counts,
    };
    const reply = await exchange(exec, lines(result(failed)), 1);
    expect(reply.body).toMatchObject(failed);
  });
  it.each([
    unavailable,
    { type: "error", code: "transport", delivery: "unknown" },
  ])("keeps $code delivery evidence without fallback", async (error) => {
    const reply = await exchange(exec, lines(error), 1, 1);
    expect(reply.body).toMatchObject({ ...error, type: "rpc_error" });
  });
  it("returns separate binary streams and the remote termination signal", async () => {
    const exit = { type: "signal", signal: "TERM", core_dumped: false };
    const reply = await exchange(
      exec,
      lines(
        accepted,
        chunk("stdout", Buffer.from([255, 0])),
        chunk("stderr", Buffer.from([128])),
        result({ ...success, stdout_bytes: 2, stderr_bytes: 1, exit }),
      ),
      1,
    );
    expect(reply.body).toMatchObject({
      exit,
      stdout_base64: "/wA=",
      stderr_base64: "gA==",
    });
  });
});

describe("SSH inventory", () => {
  const ready = {
    id: host,
    host: "gate.example.test",
    port: 443,
    displayName: "Reports",
    learnedHostKey: { algorithm: "ssh-ed25519", fingerprint: "fingerprint" },
    availability: { status: "ready" },
  };
  const blocked = {
    ...ready,
    id: randomUUID(),
    displayName: "Archive",
    learnedHostKey: null,
    availability: { status: "blocked", reason: "needs_rebind" },
  };
  function hosts(...items: unknown[]) {
    cli.use(
      http.get("https://api.okou.ai/api/ssh/hosts", () => {
        return HttpResponse.json({ hosts: items, identities: [] });
      }),
    );
  }
  it("explains saved Access routing, host diagnostics and key ownership", async () => {
    const text: string[] = [];
    using _out = vi
      .spyOn(process.stdout, "write")
      .mockImplementation((value) => {
        text.push(String(value));
        return true;
      });
    const res = await ssh("--help");
    expect(res.code).toBe(0);
    const guide = res.stdout + text.join("");
    expect(guide).toContain("Cloudflare Access");
    expect(guide).toContain("Tailscale SSH");
    expect(guide).toContain("availability.status=ready");
    expect(guide).toContain("no proxy or token options");
    expect(guide).toContain("port 443");
    expect(guide).toContain("gateway");
    expect(guide).toContain("Remote access");
    expect(guide).not.toMatch(/--(?:proxy|token|access-token)/);
  });
  it("publishes live inventory without SSH usernames or a connectivity claim", async () => {
    hosts({ ...ready, username: "guest" }, { ...blocked, username: "guest" });
    const res = await ssh("host", "list", "--json");
    expect(res.code, res.stderr).toBe(0);
    expect(JSON.parse(res.stdout)).toEqual({ hosts: [ready, blocked] });
  });
  it("distinguishes available configuration from a network that needs rebind", async () => {
    hosts({ ...ready, username: "guest" }, { ...blocked, username: "guest" });
    const res = await ssh("host", "list");
    expect(res.code).toBe(0);
    expect(res.stdout).toMatch(
      /Reports.*host key learned.*connectivity not checked/,
    );
    expect(res.stdout).toMatch(
      /Archive.*host key not learned.*needs_rebind.*owner/,
    );
    expect(spawn).not.toHaveBeenCalled();
  });
  it("scopes an empty list to the Run and points to access requests", async () => {
    hosts();
    const res = await ssh("host", "list");
    expect(res.stdout).toContain("available to this Run");
    expect(res.stdout).toContain("remote request-access");
    expect(res.stdout).toContain("--scope configured");
  });
  it("withholds the entire inventory if availability cannot be trusted", async () => {
    hosts(
      { ...ready, username: "guest" },
      { ...blocked, username: "guest", availability: { status: "maybe" } },
    );
    const res = await ssh("host", "list", "--json");
    expect(res.code).toBe(1);
    expect(res.stderr).toContain("Invalid SSH host inventory");
    expect(res.stdout).toBe("");
  });
});

describe("untrusted helper responses", () => {
  const end = result(success);
  // The rest is a valid reply, so a lenient decoder would accept this record.
  const corruptText = lines(
    result({
      ...counts,
      type: "failed",
      failure_reason: "unavailable",
      effects: "not_started",
      diagnostic_text: "broken",
    }),
  );
  corruptText[corruptText.indexOf("broken")] = 255;
  const out = chunk("stdout", Buffer.from("x"));
  const block = Buffer.alloc(16384, 65);
  const bulk = Array.from({ length: 64 }, () => {
    return chunk("stdout", block);
  });
  const full = { ...success, stdout_bytes: 1048576, stdout_truncated: true };
  it.each([
    { fault: "completion before acceptance", wire: lines(end) },
    { fault: "missing completion", wire: lines(accepted) },
    { fault: "duplicate acceptance", wire: lines(accepted, accepted, end) },
    { fault: "duplicate completion", wire: lines(accepted, end, end) },
    {
      fault: "data before acceptance",
      wire: lines(out, accepted, result({ ...success, stdout_bytes: 1 })),
    },
    {
      fault: "invalid output encoding",
      wire: lines(
        accepted,
        {
          type: "event",
          data: { type: "output", stream: "stdout", data: "eA" },
        },
        result({ ...success, stdout_bytes: 1 }),
      ),
    },
    { fault: "incorrect byte count", wire: lines(accepted, out, end) },
    {
      fault: "unrecognized refusal",
      wire: lines(
        result({
          ...counts,
          type: "failed",
          failure_reason: "private-helper-detail",
          effects: "not_started",
        }),
      ),
    },
    {
      fault: "unexpected terminal field",
      wire: lines(
        accepted,
        result({ ...success, secret: "private-helper-detail" }),
      ),
    },
    {
      fault: "denied after acceptance",
      wire: lines(
        accepted,
        result({
          ...counts,
          type: "failed",
          failure_reason: "unavailable",
          effects: "not_started",
        }),
      ),
    },
    { fault: "broken JSON", wire: Buffer.from("{private-helper-detail\n") },
    {
      fault: "oversized record",
      wire: Buffer.alloc(25 * 1024, 32),
    },
    {
      fault: "missing final newline",
      wire: lines(accepted, end).subarray(0, -1),
    },
    {
      fault: "more than one MiB on one stream",
      wire: lines(accepted, ...bulk, out, result(full)),
    },
    {
      fault: "aggregate response beyond four MiB",
      wire: Buffer.concat([
        lines(accepted),
        ...Array.from({ length: 256 }, () => {
          return Buffer.concat([Buffer.alloc(16400, 32), lines(out)]);
        }),
        lines(result({ ...success, stdout_bytes: 256 })),
      ]),
    },
    {
      fault: "invalid UTF-8",
      wire: corruptText,
    },
    {
      fault: "nonzero helper exit after completion",
      wire: lines(accepted, end),
      status: 3,
    },
  ])(
    "treats $fault as uncertain without disclosing helper data or retrying",
    async ({ wire, status }) => {
      const reply = await exchange(exec, wire, 1, status);
      expect(reply.body).toMatchObject({
        type: "failed",
        failure_reason: "protocol",
        effects: "unknown",
      });
    },
  );
  it("retains a full MiB independently per stream and reports both truncations", async () => {
    const errorBlock = Buffer.alloc(16384, 66);
    const totals = { ...full, stderr_bytes: 1048576, stderr_truncated: true };
    const reply = await exchange(
      exec,
      lines(
        accepted,
        ...bulk,
        ...bulk.map(() => {
          return chunk("stderr", errorBlock);
        }),
        result(totals),
      ),
      0,
    );
    expect(reply.body).toEqual({
      ...totals,
      stdout_base64: Buffer.alloc(1048576, 65).toString("base64"),
      stderr_base64: Buffer.alloc(1048576, 66).toString("base64"),
    });
  });
  it("distinguishes a missing executable from uncertain execution", async () => {
    const rpc = await runner(cli, Buffer.alloc(0), "missing");
    const res = await ssh(...exec, "--json");
    expect(res.code).toBe(1);
    expect(JSON.parse(res.stdout)).toMatchObject({
      failure_reason: "transport",
      effects: "not_started",
    });
    expect(rpc.boundary).toHaveBeenCalledOnce();
  });
  it.each(["interrupt", "deadline"])(
    "reaps the admitted helper on %s without replay",
    async (kind) => {
      const rpc = await runner(cli, Buffer.alloc(0), "hang");
      const listeners = process.listeners("SIGINT");
      if (kind === "deadline")
        vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
      try {
        const command = ssh(...exec, "--json");
        const first = await Promise.race([rpc.ready, command]);
        expect(first).toBeUndefined();
        if (kind === "deadline") await vi.advanceTimersByTimeAsync(65000);
        else process.emit("SIGINT");
        const res = await command;
        expect(res.code).toBe(1);
        expect(JSON.parse(res.stdout)).toMatchObject({
          failure_reason: kind === "deadline" ? "timed_out" : "cancelled",
          effects: "unknown",
        });
        expect(await rpc.request()).toMatchObject({ method: "ssh.exec" });
        expect(rpc.children[0]?.signalCode).toBe("SIGKILL");
        expect(process.listeners("SIGINT")).toEqual(listeners);
      } finally {
        if (kind === "deadline") vi.useRealTimers();
      }
    },
  );
  it("honors terminal backpressure before advancing to binary stderr", async () => {
    const data = Buffer.from([0, 255]);
    const rpc = await runner(
      cli,
      lines(
        accepted,
        chunk("stdout", data),
        chunk("stderr", Buffer.from([129])),
        result({ ...success, stdout_bytes: 2, stderr_bytes: 1 }),
      ),
    );
    let blocked: (callback: () => void) => void;
    const waiting = new Promise<() => void>((resolve) => {
      blocked = resolve;
    });
    const writes: Buffer[] = [];
    using _out = vi
      .spyOn(process.stdout, "write")
      .mockImplementation((bytes, encoding, done) => {
        writes.push(Buffer.from(bytes));
        const callback = typeof encoding === "function" ? encoding : done;
        if (!callback) throw new Error("No write completion");
        blocked(callback);
        return false;
      });
    using _err = vi
      .spyOn(process.stderr, "write")
      .mockImplementation((bytes, encoding, done) => {
        writes.push(Buffer.from(bytes));
        const callback = typeof encoding === "function" ? encoding : done;
        callback?.();
        return true;
      });
    const command = ssh(...exec);
    const release = await Promise.race([waiting, command]);
    if (typeof release !== "function") throw new Error("No stream output");
    const pending = writes.slice();
    release();
    const res = await command;
    expect(pending).toEqual([data]);
    expect(writes).toEqual([data, Buffer.from([129])]);
    expect(res.code).toBe(0);
    expect(await rpc.request()).toMatchObject({ method: "ssh.exec" });
  });
});
