import {
  issuedActions,
  stubChatActions,
  actionPath,
} from "../../../test/fixtures/chat-actions";
import { commandHelp } from "../../__tests__/helpers/command-help";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import type { ChildProcess, SpawnOptions } from "node:child_process";
import { once } from "node:events";

import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { HttpResponse, http } from "msw";
import {
  afterAll,
  afterEach,
  beforeEach,
  describe,
  expect,
  it,
  vi,
} from "vitest";

import { server } from "../../../mocks/server";
import { pluginInput } from "../../../test/fixtures/agent-browser-plugin";
import { browserCommand } from "../index";

const spawnSyncMock = vi.hoisted(() => {
  return vi.fn();
});
const external = vi.hoisted(() => {
  return {
    children: [] as {
      child: ChildProcess;
      closed: Promise<unknown>;
      args: string[];
    }[],
    replies: [] as { record: unknown; exit: number }[],
    directory: "",
  };
});
vi.mock("node:child_process", async (importOriginal) => {
  const original = await importOriginal<typeof import("node:child_process")>();
  return {
    ...original,
    spawnSync: spawnSyncMock,
    spawn(file: string, args: string[], options: SpawnOptions) {
      if (file === "/usr/local/bin/runner-rpc-client") {
        const reply = external.replies.shift();
        if (!reply) throw new Error("Unexpected Browser Runner RPC request");
        const program = `
          const fs = require("node:fs");
          const [directory, record, exit] = process.argv.slice(1);
          fs.appendFileSync(directory + "/rpc.ndjson", fs.readFileSync(0, "utf8") + "\\n");
          process.stdout.write(record + "\\n");
          process.exitCode = Number(exit);
        `;
        return original.spawn(
          process.execPath,
          [
            "-e",
            program,
            external.directory,
            JSON.stringify(reply.record),
            String(reply.exit),
          ],
          options,
        );
      }
      expect(file).toBe("/usr/local/bin/guest-task-exec");
      const program =
        args[0] === "stop"
          ? "process.exit(0)"
          : `
        const fs = require("node:fs");
        fs.writeSync(3, JSON.stringify({handle:"11111111-1111-4111-8111-111111111111",pid:process.pid})+"\\n"); fs.closeSync(3);
        fs.writeSync(4, '{"port":45678}\\n'); fs.closeSync(4);
      `;
      const child = original.spawn(process.execPath, ["-e", program], options);
      external.children.push({ child, closed: once(child, "exit"), args });
      return child;
    },
  };
});

const THREAD_ID = "c0000000-0000-4000-a000-000000000010";
const PROXY_URL = "ws://127.0.0.1:45678/devtools/browser";
const DEVICE_ID = "10000000-0000-4000-a000-000000000001";
const CHROME_TARGET = ["--device-id", DEVICE_ID, "--profile-id", THREAD_ID];

function browser(status: "active" | "suspended" = "active") {
  return {
    threadId: THREAD_ID,
    name: "booking",
    status,
    viewerUrl: `https://app.okou.ai/browsers/${THREAD_ID}`,
    liveUrl:
      status === "active"
        ? "https://live.browser-use.com/?wss=secret-live-token"
        : null,
    screenshotUrl: null,
    timeoutMinutes: 240,
    idleExpiresAt: status === "active" ? "2026-07-24T10:10:00.000Z" : null,
    suspendedAt: status === "suspended" ? "2026-07-24T10:05:00.000Z" : null,
    suspensionReason: status === "suspended" ? ("idle" as const) : null,
    createdAt: "2026-07-24T10:00:00.000Z",
    updatedAt: "2026-07-24T10:00:00.000Z",
    window:
      status === "active"
        ? {
            instanceId: "d0000000-0000-4000-a000-000000000010",
            primaryWindowId: 0,
          }
        : undefined,
  } as const;
}

function openResult(name = "booking") {
  const { liveUrl: _liveUrl, window: _window, ...safe } = browser();
  return {
    record: { type: "result", data: { ok: true, browser: { ...safe, name } } },
    exit: 0,
  };
}

function rpcRequests() {
  return readFileSync(join(external.directory, "rpc.ndjson"), "utf8")
    .trim()
    .split("\n")
    .map((line): unknown => {
      return JSON.parse(line);
    });
}

describe("okou browser command", () => {
  let directory = "";
  const consoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  const consoleError = vi.spyOn(console, "error").mockImplementation(() => {});
  const processExit = vi.spyOn(process, "exit").mockImplementation((() => {
    throw new Error("process.exit called");
  }) as never);

  beforeEach(() => {
    directory = mkdtempSync(join(tmpdir(), "okou-browser-mail-"));
    external.directory = directory;
    external.replies = [openResult()];
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_ID);
    vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", undefined);
    spawnSyncMock.mockReturnValue({ status: 0 });
  });

  afterEach(async () => {
    for (const { child, closed } of external.children.splice(0)) {
      child.ref();
      if (child.exitCode === null && child.signalCode === null) {
        child.kill("SIGKILL");
      }
      await closed;
    }
    consoleLog.mockClear();
    consoleError.mockClear();
    processExit.mockClear();
    spawnSyncMock.mockReset();
    vi.unstubAllEnvs();
    rmSync(directory, { recursive: true, force: true });
  });

  afterAll(() => {
    consoleLog.mockRestore();
    consoleError.mockRestore();
    processExit.mockRestore();
  });

  it("exposes the shared restart and chat Browser commands", () => {
    expect(
      browserCommand.commands.map((command) => {
        return command.name();
      }),
    ).toStrictEqual([
      "use",
      "request-access",
      "profiles",
      "tabs",
      "__plugin",
      "__chrome",
      "restart",
      "lease",
      "diagnose",
      "new",
      "status",
      "view",
      "tab",
      "input-request",
    ]);
  });

  describe("Cloud Browser access", () => {
    stubChatActions();
    it.each([true, false])(
      "requests consent without starting a session or exposing the task in the URL (presentation enabled: %s)",
      async (enabled) => {
        server.use(
          http.get("*/api/feature-switches/enabled", () => {
            return HttpResponse.json({
              enabled: enabled ? ["approvalPresentation"] : [],
            });
          }),
        );
        vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
        const presentation = { title: "查询订单的配送时间" };
        await browserCommand.parseAsync([
          "node",
          "cli",
          "request-access",
          "--approval",
          JSON.stringify(presentation),
        ]);
        expect(issuedActions).toStrictEqual([
          {
            schemaVersion: 1,
            request: { actionType: "browser.authorize", arguments: {} },
            ...(enabled ? { presentation } : {}),
          },
        ]);
        expect(consoleLog).toHaveBeenCalledWith(
          "https://app.okou.ai" + actionPath,
        );
        expect(spawnSyncMock).not.toHaveBeenCalled();
      },
    );
  });

  it("stops the observed instance before opening and attaching the replacement", async () => {
    const current = browser();
    external.replies = [
      { record: { type: "result", data: { ok: true } }, exit: 0 },
      openResult("reopened"),
    ];
    server.use(
      http.get("http://localhost:3000/api/browsers/current", () => {
        return HttpResponse.json({ browser: current });
      }),
    );

    await browserCommand.parseAsync(["node", "cli", "restart", "--json"]);

    expect(rpcRequests()).toStrictEqual([
      {
        version: 1,
        method: "browser.restart",
        params: { instanceId: current.window?.instanceId },
      },
      { version: 1, method: "browser.use", params: {} },
    ]);
    expect(spawnSyncMock).toHaveBeenCalledWith(
      "agent-browser",
      ["--session", "okou-browser", "--no-pin-tab", "connect", PROXY_URL],
      { stdio: "ignore", timeout: 30_000 },
    );
    const output = consoleLog.mock.calls.flat().join("\n");
    expect(JSON.parse(output)).toMatchObject({ browser: { name: "reopened" } });
  });

  it.each([
    {
      record: {
        type: "result",
        data: {
          ok: false,
          error: {
            status: 502,
            code: "BROWSER_STOP_FAILED",
            message: "Browser stop failed",
          },
        },
      },
      exit: 0,
      message: "Browser stop failed",
    },
    {
      record: { type: "error", code: "transport", delivery: "unknown" },
      exit: 1,
      message: "delivery: unknown",
    },
  ])(
    "stops the restart flow on $message",
    async ({ record, exit, message }) => {
      const current = browser();
      external.replies = [{ record, exit }, openResult()];
      server.use(
        http.get("http://localhost:3000/api/browsers/current", () => {
          return HttpResponse.json({ browser: current });
        }),
      );
      await expect(
        browserCommand.parseAsync(["node", "cli", "restart"]),
      ).rejects.toThrow("process.exit called");
      expect(rpcRequests()).toStrictEqual([
        {
          version: 1,
          method: "browser.restart",
          params: { instanceId: current.window?.instanceId },
        },
      ]);
      expect(spawnSyncMock).not.toHaveBeenCalled();
      expect(consoleError.mock.calls.flat().join("\n")).toContain(message);
    },
  );

  it("reports a completed stop and preserves Runner guidance if reopening fails", async () => {
    external.replies = [
      { record: { type: "result", data: { ok: true } }, exit: 0 },
      {
        record: {
          type: "result",
          data: {
            ok: false,
            error: {
              status: 403,
              code: "PRO_REQUIRED",
              message: "Managed Browser requires Pro",
            },
          },
        },
        exit: 0,
      },
    ];
    server.use(
      http.get("http://localhost:3000/api/browsers/current", () => {
        return HttpResponse.json({ browser: browser() });
      }),
    );
    await expect(
      browserCommand.parseAsync(["node", "cli", "restart"]),
    ).rejects.toThrow("process.exit called");
    const errors = consoleError.mock.calls.flat().join("\n");
    expect(errors).toContain("The old Browser stopped");
    expect(errors).toContain("okou upgrade pro");
    expect(spawnSyncMock).not.toHaveBeenCalled();
  });

  it("routes browser decisions to the relevant action before use", () => {
    const help = commandHelp(browserCommand);
    expect(help).toContain("okou browser use --help");
    expect(help).toContain("okou browser tab list");
    expect(help).toContain("okou browser tab select t2");
    expect(help).toContain("okou browser input-request --help");
    expect(help).toContain("okou browser view --help");
    expect(help).toContain("okou browser restart --help");
    expect(help).not.toContain('"fieldKind":"password"');

    expect(help).toContain("agent-browser plugin run okou help");
    expect(help).toContain("Desktop Computer Control grant");
    const attach = commandHelp(browserCommand, "use");
    for (const guidance of [help, attach]) {
      expect(guidance).toContain(
        "follow okou remote guide on the requested Mac without querying profiles",
      );
      expect(guidance).toContain("Never substitute targets or bypass a denial");
    }
    expect(attach).toContain(
      "For extension-bound tabs, use agent-browser --session",
    );
    expect(attach).toContain("Never replay an uncertain write with any tool");
    expect(attach).toContain("Chats use a shared Browser profile");
    expect(attach).toContain("keep new pages in this chat automatically");
    expect(attach).toContain(
      "Tab list shows safe origins without full URLs or titles",
    );
    expect(attach).toContain("stop if the intended page is ambiguous");
    expect(commandHelp(browserCommand, "restart")).toContain(
      "after a fresh okou browser use attempt",
    );
  });

  it("guides agents to native credential input before last-resort takeover", () => {
    const help = commandHelp(browserCommand, "input-request");
    expect(help).toContain("attached Cloud Browser");
    expect(help).toContain('"fieldKind":"password"');
    expect(help).toContain('"fieldKind":"one_time_code"');
    expect(help).toContain('--title "Sign in to download invoices"');
    expect(help).toContain('--reason "The website requires sign-in');
    expect(help).toContain("Every input-request requires --title and --reason");
    expect(help).toContain(
      "prefer input-request for user-held values in supported exact controls",
    );
    expect(help).toContain("submitting at most once");
    expect(help).toContain("okou browser view --help");
    const view = commandHelp(browserCommand, "view");
    expect(view).toContain("Direct Browser takeover is a last resort");
    expect(view).toContain(
      "An explicit user request to view the Browser is not a takeover",
    );
  });

  it("prints the existing Browser viewer URL for a user takeover", async () => {
    server.use(
      http.get("http://localhost:3000/api/browsers/current", () => {
        return HttpResponse.json({ browser: browser() }, { status: 200 });
      }),
    );

    await browserCommand.parseAsync(["node", "cli", "view"]);

    expect(consoleLog.mock.calls.flat()).toStrictEqual([
      `https://app.okou.ai/browsers/${THREAD_ID}`,
    ]);
    expect(spawnSyncMock).not.toHaveBeenCalled();
  });

  it("opens a named browser and attaches its scoped proxy to agent-browser", async () => {
    await browserCommand.parseAsync([
      "node",
      "cli",
      "new",
      "--name",
      "booking",
    ]);

    expect(rpcRequests()).toStrictEqual([
      { version: 1, method: "browser.create", params: { name: "booking" } },
    ]);
    expect(spawnSyncMock).toHaveBeenCalledWith(
      "agent-browser",
      ["--session", "okou-browser", "--no-pin-tab", "connect", PROXY_URL],
      { stdio: "ignore", timeout: 30_000 },
    );
    const output = consoleLog.mock.calls.flat().join("\n");
    expect(output).toContain(
      `[Open live browser](https://app.okou.ai/browsers/${THREAD_ID})`,
    );
  });

  it.each(["--device-id", "--connection-id"])(
    "binds separate named Chrome sessions with %s without the cloud runner or a public endpoint",
    async (flag) => {
      const sessions = new Set<string>();
      for (const profileId of [
        "11223300-0000-4000-8000-000000000001",
        "44556600-0000-4000-8000-000000000002",
      ]) {
        consoleLog.mockClear();
        await browserCommand.parseAsync([
          "node",
          "cli",
          "use",
          flag,
          DEVICE_ID,
          "--profile-id",
          profileId,
          "--new-tab",
          "--json",
        ]);
        const output = consoleLog.mock.calls.flat().join("");
        expect(output).toContain(profileId);
        expect(output).toContain(
          "A manual edit alone does not authorize submission",
        );
        expect(output).not.toContain(new URL(PROXY_URL).protocol);
        const session = output.match(/okou-chrome-[0-9a-f-]{36}/u)?.[0];
        expect(session).toBeDefined();
        sessions.add(session ?? "");
        expect(spawnSyncMock).toHaveBeenLastCalledWith(
          "agent-browser",
          [
            "--session",
            session,
            "--no-pin-tab",
            "connect",
            expect.stringMatching(
              /^ws:\/\/127\.0\.0\.1:45678\/devtools\/browser\/[a-f0-9-]{36}$/u,
            ),
          ],
          { stdio: "ignore", timeout: 30000 },
        );
      }
      expect(sessions.size).toBe(2);
      expect(external.replies).toHaveLength(1);
    },
  );

  it("passes a visible task name to the Chrome bridge as one option", async () => {
    expect(commandHelp(browserCommand, "use")).toContain("--title <title>");
    await browserCommand.parseAsync([
      "node",
      "cli",
      "use",
      ...CHROME_TARGET,
      "--new-tab",
      "--title",
      "  机票比价 ✈️  ",
    ]);

    expect(external.children).toHaveLength(1);
    expect(external.children[0]?.args.slice(-6)).toEqual([
      "__chrome",
      DEVICE_ID,
      THREAD_ID,
      "new",
      expect.any(String),
      "--title=机票比价 ✈️",
    ]);
    expect(external.replies).toHaveLength(1);
  });

  it.each([
    { selection: [], error: "--profile-id" },
    { selection: [...CHROME_TARGET, "--tab", THREAD_ID], error: "--title" },
  ])(
    "rejects a group title outside new Chrome tabs ($selection)",
    async ({ selection, error }) => {
      await expect(
        browserCommand.parseAsync([
          "node",
          "cli",
          "use",
          ...selection,
          "--title",
          "Research",
        ]),
      ).rejects.toThrow("process.exit called");
      expect(consoleError.mock.calls.flat().join("")).toContain(error);
      expect(external.children).toHaveLength(0);
      expect(external.replies).toHaveLength(1);
      expect(spawnSyncMock).not.toHaveBeenCalled();
    },
  );

  it.each([
    ["uploads.attach", "file in --payload"],
    ["content.export", "out in --payload"],
    ["page.screenshot", "agent-browser --session"],
    ["tabs.readMany", "agent-browser --session"],
    ["element.click", "agent-browser --session"],
    ["element.fill", "agent-browser --session"],
    ["input.key", "agent-browser --session"],
    ["downloads.wait", "downloads.status"],
  ])(
    "rejects invalid plugin input for %s before opening a tunnel",
    async (type, message) => {
      using _stdin = pluginInput(type, {
        deviceId: DEVICE_ID,
        profileId: THREAD_ID,
        args:
          type === "uploads.attach"
            ? { field: "chosen-file", file: { name: "untrusted" } }
            : type === "downloads.wait"
              ? { timeout: 120000 }
              : {},
      });
      await browserCommand.parseAsync(["node", "cli", "__plugin"]);
      expect(JSON.parse(consoleLog.mock.calls.flat().join(""))).toEqual({
        protocol: "agent-browser.plugin.v1",
        success: false,
        error: expect.stringContaining(message),
      });
      expect(external.children).toHaveLength(0);
      expect(spawnSyncMock).not.toHaveBeenCalled();
    },
  );

  it("rejects an incomplete Chrome selection without opening Cloud Browser", async () => {
    await expect(
      browserCommand.parseAsync([
        "node",
        "cli",
        "use",
        "--device-id",
        DEVICE_ID,
      ]),
    ).rejects.toThrow("process.exit called");
    expect(spawnSyncMock).not.toHaveBeenCalled();
    expect(external.replies).toHaveLength(1);
    expect(consoleError.mock.calls.flat().join("")).toContain("--profile-id");
  });

  it("opens the thread browser and explains native input before the viewer link without connected email", async () => {
    await browserCommand.parseAsync(["node", "cli", "use"]);

    expect(rpcRequests()).toStrictEqual([
      { version: 1, method: "browser.use", params: {} },
    ]);
    expect(spawnSyncMock).toHaveBeenCalledWith(
      "agent-browser",
      ["--session", "okou-browser", "--no-pin-tab", "connect", PROXY_URL],
      { stdio: "ignore", timeout: 30_000 },
    );
    const output = consoleLog.mock.calls.flat().join("\n");
    expect(output).toContain("2026-07-24T10:10:00.000Z");
    expect(output).toMatch(
      /okou browser input-request --help.*take over.*\[Open live browser\]/s,
    );
    expect(output).not.toContain("Connected-email login:");
  });

  it("fails closed if a Runner open response includes secret connection fields", async () => {
    const leaked = browser();
    external.replies = [
      {
        record: {
          type: "result",
          data: {
            ok: true,
            browser: {
              ...leaked,
              cdpUrl: "wss://connect.browser-use.com/?token=secret-cdp-token",
            },
          },
        },
        exit: 0,
      },
    ];
    await expect(
      browserCommand.parseAsync(["node", "cli", "use", "--json"]),
    ).rejects.toThrow("process.exit called");
    expect(consoleLog).not.toHaveBeenCalled();
    const errors = consoleError.mock.calls.flat().join("\n");
    expect(errors).toContain("protocol");
    expect(errors).not.toContain("secret-cdp-token");
    expect(errors).not.toContain("secret-live-token");
    expect(external.children).toHaveLength(0);
    expect(spawnSyncMock).not.toHaveBeenCalled();
  });

  it("preserves plan upgrade guidance for Runner business errors", async () => {
    external.replies = [
      {
        record: {
          type: "result",
          data: {
            ok: false,
            error: {
              status: 403,
              code: "PRO_REQUIRED",
              message: "Managed Browser requires Pro",
            },
          },
        },
        exit: 0,
      },
    ];
    await expect(
      browserCommand.parseAsync(["node", "cli", "use"]),
    ).rejects.toThrow("process.exit called");
    expect(consoleError.mock.calls.flat().join("\n")).toContain(
      "okou upgrade pro",
    );
    expect(spawnSyncMock).not.toHaveBeenCalled();
  });

  it.each([
    { slug: "gmail", admitted: true, connected: true, json: false },
    { slug: "microsoft-365", admitted: true, connected: true, json: true },
    { slug: "outlook-mail", admitted: true, connected: true, json: false },
    { slug: "gmail", admitted: false, connected: true, json: false },
    { slug: "gmail", admitted: true, connected: false, json: true },
    { slug: "github", admitted: true, connected: true, json: false },
  ])(
    "gates email login guidance for $slug (admitted=$admitted, connected=$connected, json=$json)",
    async ({ slug, admitted, connected, json }) => {
      const contextPath = join(directory, "context.json");
      writeFileSync(
        contextPath,
        JSON.stringify({
          schemaVersion: 1,
          targets: [
            {
              kind: "builtin",
              connectorSlug: slug,
              connectionId: admitted ? DEVICE_ID : null,
            },
          ],
        }),
      );
      vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", contextPath);
      server.use(
        http.post(
          "http://localhost:3000/api/connector-accounts/inspect",
          async ({ request }) => {
            const body = connectorAccountsContract.inspect.body.parse(
              await request.json(),
            );
            expect(body.selections).toStrictEqual([
              {
                target: { kind: "builtin", connectorSlug: slug },
                connectionId: DEVICE_ID,
              },
            ]);
            return HttpResponse.json({
              results: body.selections.map((selection) => {
                return {
                  ...selection,
                  kind: "available",
                  authMethod: "oauth",
                  displayName: null,
                  externalId: "mail-account",
                  externalUsername: null,
                  externalEmail: "work@example.test",
                  connectionStatus: connected
                    ? "connected"
                    : "reconnect-required",
                  reconnectReason: connected
                    ? null
                    : "provider_session_expired",
                  missingRequiredFields: [],
                  configuredFieldKeys: [],
                };
              }),
            });
          },
        ),
      );

      await browserCommand.parseAsync([
        "node",
        "cli",
        "use",
        ...(json ? ["--json"] : []),
      ]);

      const output = consoleLog.mock.calls.flat().join("\n");
      expect(output).toContain(`https://app.okou.ai/browsers/${THREAD_ID}`);
      if (json) {
        expect(JSON.parse(output)).toMatchObject({
          inputGuidance: expect.stringContaining(
            "okou browser input-request --help",
          ),
        });
      }
      if (admitted && connected && slug !== "github") {
        const guidance = json
          ? (JSON.parse(output) as { loginGuidance: string }).loginGuidance
          : output;
        expect(guidance).toContain("Connected-email login:");
        expect(guidance).toContain(`${slug} ("work@example.test")`);
        expect(guidance).toContain("Ask whether the user wants to sign in");
        expect(guidance).toContain(
          "agent-browser --session okou-browser eval --stdin",
        );
      } else {
        expect(output).not.toContain("Connected-email login:");
        expect(output).not.toContain("loginGuidance");
      }
    },
  );

  it("extends the lease by a fixed window and reports the new reclaim time", async () => {
    let leaseRequests = 0;
    let leaseBody: unknown;
    server.use(
      http.post(
        "http://localhost:3000/api/browsers/lease",
        async ({ request }) => {
          leaseRequests += 1;
          leaseBody = await request.json();
          return HttpResponse.json(
            { browser: browser("active") },
            { status: 200 },
          );
        },
      ),
    );

    await browserCommand.parseAsync(["node", "cli", "lease"]);

    expect(leaseRequests).toBe(1);
    // The lease is not parameterizable: every call buys the same fixed window.
    expect(leaseBody).toStrictEqual({});
    expect(spawnSyncMock).not.toHaveBeenCalled();
    const output = consoleLog.mock.calls.flat().join("\n");
    expect(output).toContain("2026-07-24T10:10:00.000Z");
  });

  it("keeps provider connection URLs out of JSON output", async () => {
    await browserCommand.parseAsync([
      "node",
      "cli",
      "new",
      "--name",
      "booking",
      "--json",
    ]);

    expect(spawnSyncMock).toHaveBeenCalledWith(
      "agent-browser",
      ["--session", "okou-browser", "--no-pin-tab", "connect", PROXY_URL],
      { stdio: "ignore", timeout: 30_000 },
    );
    const output = consoleLog.mock.calls.flat().join("\n");
    expect(output).not.toContain("secret-cdp-token");
    expect(output).not.toContain("secret-live-token");
    const parsedOutput = JSON.parse(output) as {
      readonly agentBrowserSession: string;
      readonly browser: Readonly<Record<string, unknown>>;
    };
    expect(parsedOutput).toMatchObject({
      browser: {
        threadId: THREAD_ID,
        viewerUrl: `https://app.okou.ai/browsers/${THREAD_ID}`,
      },
      agentBrowserSession: "okou-browser",
    });
    expect(parsedOutput.browser).not.toHaveProperty("liveUrl");
    expect(parsedOutput.browser).not.toHaveProperty("window");
  });

  it("documents the agent-browser session it actually attaches", async () => {
    await browserCommand.parseAsync(["node", "cli", "use", "--json"]);

    const { agentBrowserSession } = JSON.parse(
      consoleLog.mock.calls.flat().join("\n"),
    ) as { readonly agentBrowserSession: string };
    expect(spawnSyncMock).toHaveBeenCalledWith(
      "agent-browser",
      ["--session", agentBrowserSession, "--no-pin-tab", "connect", PROXY_URL],
      { stdio: "ignore", timeout: 30_000 },
    );

    // The help text is an instruction agents copy verbatim: a session name that
    // drifts from the attached one hands them a browser that was never connected.
    expect(commandHelp(browserCommand)).toContain(
      `agent-browser --session ${agentBrowserSession} snapshot -i`,
    );
  });

  it("lists only current-session IDs, selection and redacted origins", async () => {
    const secret = "private-oauth-code";
    spawnSyncMock.mockReturnValue({
      status: 0,
      stdout: JSON.stringify({
        success: true,
        data: {
          tabs: [
            {
              tabId: "t1",
              targetId: "A".repeat(32),
              url: `https://user:password@accounts.example.test/login?code=${secret}#fragment`,
              title: `title-${secret}`,
              label: `label-${secret}`,
              active: false,
            },
            {
              tabId: "t2",
              targetId: "B".repeat(32),
              url: "about:blank",
              title: `title-${secret}`,
              active: true,
            },
          ],
        },
      }),
      stderr: secret,
    });

    await browserCommand.parseAsync(["node", "cli", "tab", "list", "--json"]);

    expect(spawnSyncMock).toHaveBeenCalledWith(
      "agent-browser",
      ["--session", "okou-browser", "tab", "list", "--json"],
      {
        encoding: "utf8",
        timeout: 15_000,
        maxBuffer: 1024 * 1024,
        stdio: ["ignore", "pipe", "ignore"],
      },
    );
    const output = consoleLog.mock.calls.flat().join("\n");
    expect(JSON.parse(output)).toStrictEqual({
      tabs: [
        { id: "t1", origin: "https://accounts.example.test", active: false },
        { id: "t2", origin: "non-web", active: true },
      ],
    });
    expect(output).not.toContain(secret);
    expect(output).not.toContain("user:password");
    expect(consoleError.mock.calls.flat().join("\n")).toBe("");
  });

  it("does not guess which of two same-origin tabs is the input page", async () => {
    spawnSyncMock.mockReturnValue({
      status: 0,
      stdout: JSON.stringify({
        success: true,
        data: {
          tabs: [
            {
              tabId: "t1",
              targetId: "A".repeat(32),
              url: "https://login.example.test/one",
              active: true,
            },
            {
              tabId: "t2",
              targetId: "B".repeat(32),
              url: "https://login.example.test/two",
              active: false,
            },
          ],
        },
      }),
    });

    await browserCommand.parseAsync(["node", "cli", "tab", "list"]);

    expect(consoleLog.mock.calls.flat()).toStrictEqual([
      "t1 (selected) https://login.example.test",
      "t2 https://login.example.test",
    ]);
    expect(spawnSyncMock).toHaveBeenCalledTimes(1);
  });

  it("selects an explicit tab and verifies it without printing raw switch output", async () => {
    const secret = "private-oauth-code";
    spawnSyncMock
      .mockReturnValueOnce({
        status: 0,
        stdout: `✓ Secret ?code=${secret}`,
        stderr: secret,
      })
      .mockReturnValueOnce({
        status: 0,
        stdout: JSON.stringify({
          success: true,
          data: {
            tabs: [
              {
                tabId: "t1",
                targetId: "A".repeat(32),
                url: "https://other.example.test/",
                active: false,
              },
              {
                tabId: "t2",
                targetId: "B".repeat(32),
                url: `https://accounts.example.test/login?code=${secret}`,
                title: secret,
                active: true,
              },
            ],
          },
        }),
      });

    await browserCommand.parseAsync([
      "node",
      "cli",
      "tab",
      "select",
      "t2",
      "--json",
    ]);

    expect(
      spawnSyncMock.mock.calls.map((call) => {
        return call[1];
      }),
    ).toStrictEqual([
      ["--session", "okou-browser", "tab", "t2"],
      ["--session", "okou-browser", "tab", "list", "--json"],
    ]);
    const output = consoleLog.mock.calls.flat().join("\n");
    expect(JSON.parse(output)).toStrictEqual({
      tab: { id: "t2", origin: "https://accounts.example.test", active: true },
    });
    expect(output).not.toContain(secret);
  });

  it("uses an attached driver for tab commands without API credentials", async () => {
    vi.stubEnv("OKOU_TOKEN", undefined);
    const list = {
      status: 0,
      stdout: JSON.stringify({
        success: true,
        data: {
          tabs: [
            {
              tabId: "t1",
              targetId: "A".repeat(32),
              url: "https://example.test",
              active: true,
            },
          ],
        },
      }),
    };
    spawnSyncMock.mockReturnValue(list);
    await browserCommand.parseAsync(["node", "okou", "tab", "list", "--json"]);
    expect(JSON.parse(consoleLog.mock.calls.flat().join("\n"))).toStrictEqual({
      tabs: [{ id: "t1", origin: "https://example.test", active: true }],
    });
    consoleLog.mockClear();
    await browserCommand.parseAsync([
      "node",
      "okou",
      "tab",
      "select",
      "t1",
      "--json",
    ]);
    expect(JSON.parse(consoleLog.mock.calls.flat().join("\n"))).toStrictEqual({
      tab: { id: "t1", origin: "https://example.test", active: true },
    });
    expect(
      spawnSyncMock.mock.calls.map((call) => {
        return call[1];
      }),
    ).toStrictEqual([
      ["--session", "okou-browser", "tab", "list", "--json"],
      ["--session", "okou-browser", "tab", "t1"],
      ["--session", "okou-browser", "tab", "list", "--json"],
    ]);
  });

  it("does not echo invalid tab IDs in command errors", async () => {
    const secret = "synthetic-private-param";
    const invalidArguments = [
      ["tab", "select", `https://accounts.example.test/?code=${secret}`],
    ];
    for (const args of invalidArguments) {
      consoleError.mockClear();
      await expect(
        browserCommand.parseAsync(["node", "cli", ...args]),
      ).rejects.toThrow("process.exit called");
      expect(consoleError.mock.calls.flat().join("\n")).not.toContain(secret);
      expect(consoleLog.mock.calls.flat()).toStrictEqual([]);
      expect(spawnSyncMock).not.toHaveBeenCalled();
    }
  });

  it("fails closed without revealing malformed tab output or switch errors", async () => {
    const secret = "private-oauth-code";
    spawnSyncMock.mockReturnValueOnce({
      status: 0,
      stdout: `not JSON ${secret}`,
    });
    await expect(
      browserCommand.parseAsync(["node", "cli", "tab", "list"]),
    ).rejects.toThrow("process.exit called");
    expect(consoleError.mock.calls.flat().join("\n")).not.toContain(secret);
    expect(consoleLog.mock.calls.flat()).toStrictEqual([]);

    consoleError.mockClear();
    spawnSyncMock.mockReturnValueOnce({
      status: 1,
      stdout: secret,
      stderr: secret,
    });
    await expect(
      browserCommand.parseAsync(["node", "cli", "tab", "select", "t1"]),
    ).rejects.toThrow("process.exit called");
    expect(consoleError.mock.calls.flat().join("\n")).not.toContain(secret);
    expect(consoleLog.mock.calls.flat()).toStrictEqual([]);
  });

  it("does not claim selection when the post-switch tab is not active", async () => {
    spawnSyncMock
      .mockReturnValueOnce({ status: 0, stdout: "selected" })
      .mockReturnValueOnce({
        status: 0,
        stdout: JSON.stringify({
          success: true,
          data: {
            tabs: [
              {
                tabId: "t1",
                targetId: "A".repeat(32),
                url: "https://example.test",
                active: false,
              },
            ],
          },
        }),
      });
    await expect(
      browserCommand.parseAsync(["node", "cli", "tab", "select", "t1"]),
    ).rejects.toThrow("process.exit called");
    expect(consoleError.mock.calls.flat().join("\n")).toContain(
      "Browser tab selection could not be verified",
    );
  });
});
