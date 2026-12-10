import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { Command } from "commander";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { registerRequestedCommand } from "../../../okou";
import { createShellCommand } from "../shell";

const base = "http://localhost:3000/api/computer-use";
const desktopConnectionId = "00000000-0000-4000-8000-000000000123";
const session = {
  id: "00000000-0000-4000-8000-000000000001",
  state: "open",
  initialCwd: "/Users/test",
  cwd: "/Users/test/project",
  commandState: "running",
  exitCode: null,
  shellExitCode: null,
  shellExitSignal: null,
  closeReason: null,
  oldestCursor: 0,
  endCursor: 9,
  cols: 120,
  rows: 40,
};
const log = vi.spyOn(console, "log").mockImplementation(() => {});
const error = vi.spyOn(console, "error").mockImplementation(() => {});
vi.spyOn(process, "exit").mockImplementation(() => {
  throw new Error("process.exit called");
});

beforeEach(() => {
  vi.stubEnv("OKOU_TOKEN", "sandbox-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  log.mockClear();
  error.mockClear();
});
afterEach(() => {
  return vi.unstubAllEnvs();
});

describe("computer-use shell", () => {
  it("shows Remote Device access guidance and session limits in Shell help", async () => {
    const cli = new Command();
    const argv = ["node", "okou", "computer-use", "shell", "--help"];
    const output: string[] = [];
    await registerRequestedCommand(cli, argv);
    const shell = cli.commands
      .find((command) => {
        return command.name() === "computer-use";
      })
      ?.commands.find((command) => {
        return command.name() === "shell";
      });
    if (!shell) {
      throw new Error("Expected the Shell command to be registered");
    }
    shell
      .configureOutput({
        writeOut: (value) => {
          output.push(value);
        },
      })
      .exitOverride();
    await expect(cli.parseAsync(argv)).rejects.toMatchObject({
      code: "commander.helpDisplayed",
    });
    const help = output.join("");
    expect(help).toContain("64 live sessions");
    expect(help).toContain("least recently used idle session");
    expect(help).toContain("okou remote list --json");
    expect(help).toContain("okou remote request-access");
  });

  it.each([
    ["cmd", "pwd"],
    ["list"],
    ["status", session.id],
    ["close", session.id],
  ])(
    "guides a run without Shell capability to Remote Device access for %j",
    async (...args) => {
      const header = Buffer.from(JSON.stringify({ alg: "HS256" })).toString(
        "base64url",
      );
      const payload = Buffer.from(
        JSON.stringify({ scope: "okou", capabilities: [] }),
      ).toString("base64url");
      vi.stubEnv("OKOU_TOKEN", `vm0_sandbox_${header}.${payload}.signature`);

      await expect(
        createShellCommand().parseAsync(["node", "okou", ...args]),
      ).rejects.toThrow("process.exit called");

      const output = error.mock.calls.flat().join("\n");
      expect(output).toContain("okou remote list --json");
      expect(output).toContain("okou remote request-access");
      expect(output).toContain("Start a new run");
    },
  );

  it("guides missing Shell capability API responses to Remote Device access", async () => {
    server.use(
      http.post(`${base}/shell/commands`, () => {
        return HttpResponse.json(
          {
            error: {
              code: "FORBIDDEN",
              message: "Missing required capability: computer-use:shell:write",
            },
          },
          { status: 403 },
        );
      }),
    );

    await expect(
      createShellCommand().parseAsync(["node", "okou", "cmd", "pwd"]),
    ).rejects.toThrow("process.exit called");

    const output = error.mock.calls.flat().join("\n");
    expect(output).toContain("okou remote list --json");
    expect(output).toContain("okou remote request-access");
    expect(output).toContain("Start a new run");
  });

  it("supports positional status/close and closes all without a session ID", async () => {
    const requests: unknown[] = [];
    server.use(
      http.post(`${base}/shell/commands`, async ({ request }) => {
        requests.push(await request.json());
        return HttpResponse.json({ commandId: "operation", status: "queued" });
      }),
      http.get(`${base}/commands/operation`, () => {
        return HttpResponse.json({
          id: "operation",
          kind: "shell.close",
          status: "succeeded",
          hostId: "host",
          hostName: "Mac",
          payload: {},
          timeoutMs: 25000,
          createdAt: "now",
          claimedAt: null,
          completedAt: null,
          result: { closed: true },
        });
      }),
    );
    await createShellCommand().parseAsync([
      "node",
      "okou",
      "status",
      session.id,
    ]);
    await createShellCommand().parseAsync([
      "node",
      "okou",
      "close",
      session.id,
    ]);
    await createShellCommand().parseAsync(["node", "okou", "close", "--all"]);
    expect(requests).toStrictEqual([
      {
        kind: "shell.status",
        sessionId: session.id,
        waitMs: 10000,
        realtime: true,
      },
      {
        kind: "shell.close",
        sessionId: session.id,
        waitMs: 10000,
        realtime: true,
      },
      { kind: "shell.close", all: true, waitMs: 10000, realtime: true },
    ]);
  });
  it("does not retry uncertain input submission and provides recovery guidance", async () => {
    let submissions = 0;
    server.use(
      http.post(`${base}/shell/commands`, () => {
        submissions++;
        return new HttpResponse(null, { status: 500 });
      }),
    );
    await expect(
      createShellCommand().parseAsync(["node", "okou", "cmd", "echo once"]),
    ).rejects.toThrow("process.exit called");
    expect(submissions).toBe(1);
    expect(error.mock.calls.flat().join("\n")).toContain("Do not replay input");
  });
  it("submits one operation, retains running state and escapes terminal output in JSON", async () => {
    const requests: unknown[] = [];
    server.use(
      http.post(`${base}/shell/commands`, async ({ request }) => {
        requests.push(await request.json());
        return HttpResponse.json({ commandId: "operation", status: "queued" });
      }),
      http.get(`${base}/commands/operation`, () => {
        return HttpResponse.json({
          id: "operation",
          kind: "shell.cmd",
          status: "succeeded",
          hostId: "host",
          hostName: "Mac",
          payload: {},
          timeoutMs: 25000,
          createdAt: "2026-10-15T00:00:00Z",
          claimedAt: null,
          completedAt: null,
          result: {
            session,
            outputBase64: Buffer.from("hello\u001b[31m\u0007").toString(
              "base64",
            ),
            nextCursor: 9,
            lostBytes: 0,
            moreAvailable: false,
            reason: "wait_elapsed",
          },
        });
      }),
    );
    await createShellCommand().parseAsync([
      "node",
      "okou",
      "cmd",
      "sleep 60",
      "--connection-id",
      desktopConnectionId,
      "--json",
    ]);
    expect(requests).toStrictEqual([
      {
        kind: "shell.cmd",
        hostId: desktopConnectionId,
        command: "sleep 60",
        waitMs: 10000,
        realtime: true,
      },
    ]);
    const printed = String(log.mock.calls[0]?.[0]);
    expect(JSON.parse(printed)).toMatchObject({
      session: { commandState: "running" },
      reason: "wait_elapsed",
      nextCursor: 9,
    });
    expect(printed).not.toContain("\u001b");
    expect(printed).not.toContain("\u0007");
  });
  it("observes without resending a command and preserves exact interactive input", async () => {
    const requests: unknown[] = [];
    server.use(
      http.post(`${base}/shell/commands`, async ({ request }) => {
        requests.push(await request.json());
        return HttpResponse.json({ commandId: "operation", status: "queued" });
      }),
      http.get(`${base}/commands/operation`, () => {
        return HttpResponse.json({
          id: "operation",
          kind: "shell.cmd",
          status: "succeeded",
          hostId: "host",
          hostName: "Mac",
          payload: {},
          timeoutMs: 25000,
          createdAt: "now",
          claimedAt: null,
          completedAt: null,
          result: { session },
        });
      }),
    );
    await createShellCommand().parseAsync([
      "node",
      "okou",
      "cmd",
      "--session",
      session.id,
      "--cursor",
      "9",
    ]);
    await createShellCommand().parseAsync([
      "node",
      "okou",
      "cmd",
      "--session",
      session.id,
      "--input",
      "yes\n",
    ]);
    expect(requests).toStrictEqual([
      {
        kind: "shell.cmd",
        sessionId: session.id,
        cursor: 9,
        waitMs: 10000,
        realtime: true,
      },
      {
        kind: "shell.cmd",
        sessionId: session.id,
        input: "yes\n",
        waitMs: 10000,
        realtime: true,
      },
    ]);
  });
  it.each([
    ["cmd", "echo bad", "--input", "bad"],
    ["cmd", "--wait", "1x"],
    ["cmd", "echo bad", "--wait", "31"],
    ["cmd", "--new"],
    ["close"],
    ["close", session.id, "--all"],
  ])("rejects invalid options before submitting %j", async (...args) => {
    await expect(
      createShellCommand().parseAsync(["node", "okou", ...args]),
    ).rejects.toThrow("process.exit called");
    expect(error).toHaveBeenCalled();
  });
});
