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
  idleRemainingSeconds: 900,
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

function mockRemoteDeviceSwitch(enabled: boolean) {
  server.use(
    http.get("http://localhost:3000/api/feature-switches", () => {
      return HttpResponse.json({
        switches: {},
        effectiveSwitches: { remoteDevices: enabled },
      });
    }),
  );
}

describe("computer-use shell", () => {
  it.each([true, false])(
    "shows the applicable Shell help with device access set to %s",
    async (enabled) => {
      mockRemoteDeviceSwitch(enabled);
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
      expect(help.includes("Ask for one-hour Shell access")).toBe(!enabled);
      expect(help.includes("okou remote request-access")).toBe(enabled);
    },
  );

  it.each([
    ["cmd", "pwd"],
    ["list"],
    ["status", session.id],
    ["close", session.id],
  ])(
    "guides a run without Shell capability to computer authorization for %j",
    async (...args) => {
      mockRemoteDeviceSwitch(false);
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
      expect(output).toContain(
        "okou connector permission-request computer-use --permission computer-use:write",
      );
      expect(output).toContain("share the authorization link");
      expect(output).toContain("select an Okou Desktop host");
      expect(output).toContain("Use a Web Chat");
      expect(output).not.toContain("okou remote");
      expect(output).not.toContain("Slack");
      expect(output).toContain("Shell Access in Desktop Developer Tools");
      expect(output).toContain("Start a new run");
    },
  );

  it.each([
    { args: ["cmd", "pwd"], endpoint: "commands", enabled: true },
    {
      args: ["request-access", "--reason", "Read the project", "--json"],
      endpoint: "authorizations",
      enabled: false,
    },
  ])(
    "guides missing Shell capability responses to computer authorization for $endpoint",
    async ({ args, endpoint, enabled }) => {
      mockRemoteDeviceSwitch(enabled);
      server.use(
        http.post(`${base}/shell/${endpoint}`, () => {
          return HttpResponse.json(
            {
              error: {
                code: "FORBIDDEN",
                message:
                  "Missing required capability: computer-use:shell:write",
              },
            },
            { status: 403 },
          );
        }),
      );

      await expect(
        createShellCommand().parseAsync(["node", "okou", ...args]),
      ).rejects.toThrow("process.exit called");

      const output = error.mock.calls.flat().join("\n");
      expect(
        output.includes("okou connector permission-request computer-use"),
      ).toBe(!enabled);
      expect(output.includes("okou computer-use shell request-access")).toBe(
        !enabled,
      );
      expect(output.includes("okou remote request-access")).toBe(enabled);
      expect(output).toContain("Enable Desktop Shell for the workspace");
      expect(output).toContain("Start a new run");
    },
  );

  it("preserves a disabled Shell response when requesting access", async () => {
    server.use(
      http.post(`${base}/shell/authorizations`, () => {
        return HttpResponse.json(
          {
            error: { code: "FORBIDDEN", message: "Desktop Shell is disabled" },
          },
          { status: 403 },
        );
      }),
    );

    await expect(
      createShellCommand().parseAsync([
        "node",
        "okou",
        "request-access",
        "--reason",
        "Read the project",
      ]),
    ).rejects.toThrow("process.exit called");
    expect(error.mock.calls.flat().join("\n")).toContain(
      "403: Desktop Shell is disabled",
    );
  });

  it("requests access once and returns the trusted approval link without dispatching Shell input", async () => {
    const requests: unknown[] = [];
    server.use(
      http.post(`${base}/shell/authorizations`, async ({ request }) => {
        requests.push(await request.json());
        return HttpResponse.json({
          id: session.id,
          status: "pending",
          computerName: "Work Mac",
          requestExpiresAt: "2099-10-20T11:00:00.000Z",
          authorizationUrl: `https://app.okou.ai/computer-use/shell/authorize/${session.id}`,
        });
      }),
    );
    await createShellCommand().parseAsync([
      "node",
      "okou",
      "request-access",
      "--connection-id",
      desktopConnectionId,
      "--reason",
      "Run project tests",
    ]);
    expect(requests).toStrictEqual([
      { hostId: desktopConnectionId, reason: "Run project tests" },
    ]);
    expect(log.mock.calls.flat().join("\n")).toContain(
      `https://app.okou.ai/computer-use/shell/authorize/${session.id}`,
    );
    expect(log.mock.calls.flat().join("\n")).toContain("end the current Run");
  });

  it("preserves structured access state in JSON and gives recovery guidance for a rejected command", async () => {
    const approved = {
      id: session.id,
      status: "approved",
      computerName: "Work Mac",
      grantExpiresAt: "2099-10-20T11:00:00.000Z",
      authorizationUrl: `https://app.okou.ai/computer-use/shell/authorize/${session.id}`,
    };
    server.use(
      http.post(`${base}/shell/authorizations`, async ({ request }) => {
        expect(await request.json()).toStrictEqual({ reason: "Run tests" });
        return HttpResponse.json(approved);
      }),
      http.post(`${base}/shell/commands`, () => {
        return HttpResponse.json(
          {
            error: {
              code: "SHELL_AUTHORIZATION_REQUIRED",
              message:
                "Run okou computer-use shell request-access --reason <reason>, share its link, and end this Run.",
            },
          },
          { status: 403 },
        );
      }),
    );
    await createShellCommand().parseAsync([
      "node",
      "okou",
      "request-access",
      "--reason",
      "Run tests",
      "--json",
    ]);
    expect(JSON.parse(String(log.mock.calls[0]?.[0]))).toStrictEqual(approved);
    await expect(
      createShellCommand().parseAsync(["node", "okou", "cmd", "pwd"]),
    ).rejects.toThrow("process.exit called");
    expect(error.mock.calls.flat().join("\n")).toContain("request-access");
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

it("adds the standard callback parameters to Shell access links only when requested", async () => {
  const threadId = "20000000-0000-4000-8000-000000000001";
  vi.stubEnv("OKOU_CHAT_THREAD_ID", threadId);
  server.use(
    http.post(`${base}/shell/authorizations`, () => {
      return HttpResponse.json({
        id: session.id,
        status: "pending",
        computerName: "Work Mac",
        authorizationUrl: `https://app.okou.ai/computer-use/shell/authorize/${session.id}`,
      });
    }),
  );
  await createShellCommand().parseAsync([
    "node",
    "okou",
    "request-access",
    "--reason",
    "Inspect project",
    "--callback-prompt",
    "Recheck access and continue",
    "--json",
  ]);
  const output = JSON.parse(String(log.mock.calls.at(-1)?.[0]));
  const url = new URL(output.authorizationUrl);
  expect(url.searchParams.get("threadId")).toBe(threadId);
  expect(url.searchParams.get("callbackPrompt")).toBe(
    "Recheck access and continue",
  );
});
