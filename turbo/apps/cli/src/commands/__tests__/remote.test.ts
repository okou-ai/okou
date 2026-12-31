import {
  stubChatActions,
  issuedActions,
  actionPath,
} from "../../test/fixtures/chat-actions";
import { writeFileSync, mkdtempSync, rmSync } from "node:fs";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { http, HttpResponse } from "msw";
import { afterEach, expect, it, vi } from "vitest";
import {
  deviceDir,
  daemonSocketPath,
  ensurePrivateDir,
} from "../../lib/remote/paths";
import { server } from "../../mocks/server";
import { capturedRunToken } from "../../test/fixtures/captured-run-token";
import { createRemoteCommand, remoteCommand } from "../remote";
import { daemonKey } from "../../lib/remote/daemon";
stubChatActions();

const chatThreadId = "a0000000-0000-4000-8000-000000000001";
const desktopDeviceId = "c0000000-0000-4000-8000-000000000002";
const buildDeviceId = "c0000000-0000-4000-8000-000000000003";
const connections = [
  {
    id: desktopDeviceId,
    kind: "desktop",
    serviceSessions: true,
    supportsTunnelV3: true,
    displayName: "Work Mac",
    lastSeenAt: null,
    accessAllowed: false,
    accessExpiresAt: null,
  },
  {
    id: buildDeviceId,
    kind: "desktop",
    serviceSessions: true,
    supportsTunnelV3: true,
    displayName: "Build Mac",
    lastSeenAt: null,
    services: [{ service: "control", action: "ask", expiresAt: null }],
  },
];
const devices = connections.map(({ id, kind, displayName, lastSeenAt }) => {
  return {
    id,
    displayName,
    accessAllowed: false,
    accessExpiresAt: null,
    serviceSessions: true,
    supportsTunnelV3: true,
    ...(id === buildDeviceId
      ? { services: [{ service: "exec", action: "ask", expiresAt: null }] }
      : {}),
    connections: [{ id, kind, displayName, lastSeenAt }],
  };
});
afterEach(() => {
  remoteCommand.commands
    .find((cmd) => {
      return cmd.name() === "exec";
    })
    ?.setOptionValue("stdin", undefined);
  process.exitCode = undefined;
  vi.unstubAllEnvs();
  vi.restoreAllMocks();
});

it("reports Run directory kinds in list and show output", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const hosts = ["standalone", "android", "desktop"].map((kind, index) => {
    const id = `d0000000-0000-4000-8000-00000000000${index}`;
    const displayName = `Device ${index}`;
    return {
      id,
      displayName,
      accessAllowed: false,
      accessExpiresAt: null,
      connections: [{ id, kind, displayName, lastSeenAt: null }],
    };
  });
  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({ chatThreadId, devices: hosts });
    }),
  );
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  await createRemoteCommand().parseAsync(["list", "--json"], { from: "user" });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toMatchObject({
    connections: [
      { kind: "standalone" },
      { kind: "android" },
      { kind: "desktop" },
    ],
  });
  const node = hosts[0]!;
  log.mockClear();
  await createRemoteCommand().parseAsync(["list"], { from: "user" });
  expect(log.mock.calls.flat().join("\n")).toContain(
    `standalone: ${node.displayName} (${node.id})`,
  );
  await createRemoteCommand().parseAsync(["show", node.id], { from: "user" });
  expect(log.mock.lastCall?.[0]).toContain("standalone: Device 0");
  await createRemoteCommand().parseAsync(["show", node.id, "--json"], {
    from: "user",
  });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toMatchObject({
    id: node.id,
    kind: "standalone",
  });
});

it("shows a phone alongside computers with standard Control and Network services in a Run directory", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
  const id = "c0000000-0000-4000-8000-000000000004";
  const displayName = "Pixel";
  const phone = {
    id,
    displayName,
    accessAllowed: false,
    accessExpiresAt: null,
    supportsTunnelV3: true,
    serviceSessions: true,
    services: [
      { service: "exec", action: "ask", expiresAt: null },
      { service: "fs", action: "ask", expiresAt: null },
      { service: "forward", action: "ask", expiresAt: null },
    ],
    connections: [
      {
        id,
        displayName,
        kind: "android",
        lastSeenAt: null,
      },
    ],
  };
  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({ chatThreadId, devices: [...devices, phone] });
    }),
  );
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  await remoteCommand.parseAsync(["list", "--json"], { from: "user" });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toEqual({
    connections: [
      ...connections,
      {
        id,
        displayName,
        lastSeenAt: null,
        kind: "android",
        supportsTunnelV3: true,
        serviceSessions: true,
        services: [
          { service: "control", action: "ask", expiresAt: null },
          { service: "network", action: "ask", expiresAt: null },
        ],
      },
    ],
  });
  await createRemoteCommand().parseAsync(["show", id], { from: "user" });
  expect(log.mock.lastCall?.[0]).toContain("android: Pixel");
  expect(log.mock.lastCall?.[0]).toContain("control=ask, network=ask");

  await createRemoteCommand().parseAsync(
    [
      "request-access",
      id,
      "--reason",
      "Run checks on phone",
      "--callback-prompt",
      "Continue after approval",
      "--json",
    ],
    { from: "user" },
  );
  const approval = JSON.parse(String(log.mock.lastCall?.[0])) as {
    deviceId: string;
    displayName: string;
    authorizationUrl: string;
  };
  expect(approval.deviceId).toBe(id);
  expect(approval.displayName).toBe(displayName);
  const approvalUrl = new URL(approval.authorizationUrl);
  expect(approvalUrl.pathname + approvalUrl.search).toBe(actionPath);
  expect(issuedActions[0]?.request).toMatchObject({
    arguments: { items: [{ deviceId: id, service: "control" }] },
  });
});

it("prints exact device IDs and builds a Chat-scoped approval link from the Run directory", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({ chatThreadId, devices });
    }),
  );
  server.use(
    http.get("*/api/feature-switches/enabled", () => {
      return HttpResponse.json({ enabled: ["approvalPresentation"] });
    }),
  );
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  await remoteCommand.parseAsync(["list", "--json"], { from: "user" });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toEqual({ connections });

  await remoteCommand.parseAsync(
    [
      "request-access",
      buildDeviceId,
      "--reason",
      "Check build + test logs",
      "--callback-prompt",
      "Continue checking logs",
      "--approval",
      JSON.stringify({
        title: "Check the last build",
        details: ["Compare the test logs"],
        groups: [{ title: "Checks", items: [{ label: "Release build" }] }],
      }),
      "--json",
    ],
    { from: "user" },
  );
  const action = JSON.parse(String(log.mock.lastCall?.[0])) as {
    authorizationUrl: string;
  };
  const url = new URL(action.authorizationUrl);
  expect(url.origin).toBe("https://app.okou.ai");
  expect(url.pathname + url.search).toBe(actionPath);
  expect(issuedActions[0]).toMatchObject({
    presentation: {
      title: "Check the last build",
      details: ["Compare the test logs"],
      groups: [{ title: "Checks", items: [{ label: "Release build" }] }],
    },
    resumePrompt: "Continue checking logs",
    request: {
      actionType: "remote.access",
      arguments: {
        items: [
          {
            deviceId: buildDeviceId,
            service: "control",
            reason: "Check build + test logs",
          },
        ],
      },
    },
  });

  log.mockClear();
  await createRemoteCommand().parseAsync(
    [
      "request-access",
      buildDeviceId,
      "--reason",
      "Check build + test logs",
      "--callback-prompt",
      "Continue checking logs",
    ],
    { from: "user" },
  );
  const textOutput = log.mock.calls.flat().join("\n");
  expect(textOutput).toContain(
    "Return the exact callback URL above verbatim, without rewriting, shortening, reconstructing, or omitting any query parameters. Then end the current turn. When the user completes the action, Okou will automatically start the next round with the callback prompt.",
  );
});

it.each([
  { title: "Allow", actions: [{ id: "approve" }] },
  { title: "Allow", reviewRequired: false },
  { title: "Allow", durations: ["forever"] },
  {
    title: "Group",
    groups: [{ title: "Devices", items: [{ label: "A", groups: [] }] }],
  },
  { title: "Check \u202e order" },
])(
  "rejects invalid approval copy before requesting access: %j",
  async (copy) => {
    const command = createRemoteCommand().commands.find((subcommand) => {
      return subcommand.name() === "request-access";
    })!;
    const help = command.helpInformation();
    expect(help).toContain("--approval <json>");
    expect(help).toContain("Control or Network");
    expect(help).not.toContain("merchant");
    command.exitOverride().configureOutput({ writeErr: () => {} });
    await expect(
      command.parseAsync(
        [
          buildDeviceId,
          "--reason",
          "Check usage",
          "--callback-prompt",
          "Continue the check",
          "--approval",
          JSON.stringify(copy),
        ],
        { from: "user" },
      ),
    ).rejects.toThrow("Invalid approval copy");
    expect(issuedActions).toHaveLength(0);
  },
);

it.each([[], ["--callback-prompt", "SOMETHING_AGENT_WANT_TO_BE_CALLBACK"]])(
  "rejects a device approval without a real next step (%s)",
  async (...flags) => {
    vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
    server.use(
      http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
        return HttpResponse.json({ chatThreadId, devices });
      }),
    );
    const log = vi.spyOn(console, "log").mockImplementation(() => {});
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    vi.spyOn(process, "exit").mockImplementation(() => {
      throw new Error("process.exit called");
    });
    await expect(
      createRemoteCommand().parseAsync(
        [
          "request-access",
          buildDeviceId,
          "--reason",
          "Deploy the test page",
          ...flags,
          "--json",
        ],
        { from: "user" },
      ),
    ).rejects.toThrow("process.exit called");
    expect(error.mock.calls.flat().join(" ")).toContain("--callback-prompt");
    expect(log).not.toHaveBeenCalled();
  },
);

it("exposes unified exec, upload, download, and pipe subcommands without shell", () => {
  vi.stubEnv("OKOU_TOKEN", "personal-access-token");
  const visibleSubcommands = createRemoteCommand()
    .commands.filter((cmd) => {
      return !(cmd as { _hidden?: boolean })._hidden;
    })
    .map((cmd) => {
      return cmd.name();
    });
  expect(visibleSubcommands).toEqual([
    "guide",
    "list",
    "resources",
    "show",
    "rename",
    "delete",
    "request-access",
    "agent",
    "exec",
    "upload",
    "download",
    "pipe",
  ]);
});

it("shows publish in remote help only for Runs with Sandbox publication", () => {
  for (const enabled of [false, true]) {
    const payload = Buffer.from(
      JSON.stringify({
        scope: "okou",
        capabilities: enabled ? ["sandbox-node:publish"] : [],
      }),
    ).toString("base64url");
    vi.stubEnv("OKOU_TOKEN", "vm0_sandbox_header." + payload + ".signature");
    expect(
      createRemoteCommand().helpInformation().includes("publish [options]"),
    ).toBe(enabled);
  }
});

it("limits Thread pipes to loopback TCP and separately authorized agent services", async () => {
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const threadId = "a0000000-0000-4000-8000-000000000002";
  const requests: unknown[] = [];
  server.use(
    http.post(
      "http://localhost:3000/api/node-tunnel/v3/connect",
      async ({ request }) => {
        requests.push(await request.json());
        return HttpResponse.json(
          { error: { code: "NOT_FOUND", message: "Thread offline" } },
          { status: 404 },
        );
      },
    ),
  );
  vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("process.exit called");
  });
  for (const [capabilities, args] of [
    [[], []],
    [[], ["--service", "svc:agent"]],
    [["sandbox-node:publish"], ["--remote-host", "example.com"]],
    [
      ["sandbox-node:publish"],
      ["--service", "svc:agent", "--remote-port", "3000"],
    ],
    [["sandbox-node:publish"], ["--device-id", desktopDeviceId]],
    [["sandbox-node:publish"], ["--remote-port", "3000"]],
    [["sandbox-node:publish"], ["--service", "svc:fs"]],
    [["sandbox-node:publish"], ["--service", "svc:exec"]],
    [
      ["sandbox-node:publish"],
      ["--service", "svc:network", "--remote-port", "3000"],
    ],
    [["sandbox-node:publish"], ["--service", "svc:agent:context"]],
    [["sandbox-node:publish"], ["--service", "svc:agent"]],
  ] as const) {
    const payload = Buffer.from(
      JSON.stringify({ runId: chatThreadId, scope: "okou", capabilities }),
    ).toString("base64url");
    vi.stubEnv("OKOU_TOKEN", "vm0_sandbox_header." + payload + ".signature");
    await expect(
      createRemoteCommand().parseAsync(
        ["pipe", "38658", "--reason", "Peer", "--thread-id", threadId, ...args],
        { from: "user" },
      ),
    ).rejects.toThrow("process.exit called");
  }
  expect(requests).toEqual([
    { threadId, target: "svc:network" },
    { threadId, target: "svc:network" },
    { threadId, target: "svc:agent:context" },
    { threadId, target: "svc:agent" },
  ]);
});

it("denies agent input without Control even with Network access", async () => {
  vi.stubEnv("OKOU_TOKEN", capturedRunToken(["computer-use:shell:write"]));
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({
        chatThreadId,
        devices: [
          {
            ...devices[0],
            services: [
              { service: "exec", action: "deny", expiresAt: null },
              { service: "forward", action: "allow", expiresAt: null },
            ],
          },
        ],
      });
    }),
  );
  const error = vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("exit");
  });

  await expect(
    createRemoteCommand().parseAsync(
      [
        "agent",
        "send",
        "--device-id",
        desktopDeviceId,
        "--name",
        "home",
        "--text",
        "hi",
      ],
      { from: "user" },
    ),
  ).rejects.toThrow("exit");
  expect(error.mock.calls.flat().join(" ")).toContain(
    "control access is denied",
  );
});

it("guides unapproved access and rejects unsupported computer services", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const error = vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("process.exit called");
  });

  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({
        chatThreadId,
        devices: [
          {
            ...devices[0],
            services: [
              { service: "exec", action: "ask", expiresAt: null },
              { service: "forward", action: "allow", expiresAt: null },
            ],
            accessAllowed: true,
          },
        ],
      });
    }),
  );

  await expect(
    remoteCommand.parseAsync(
      [
        "exec",
        "--device-id",
        desktopDeviceId,
        "--reason",
        "Echo greeting",
        "echo hi",
      ],
      { from: "user" },
    ),
  ).rejects.toThrow("process.exit called");
  expect(error.mock.calls.flat().join("\n")).toContain(
    `okou remote request-access ${desktopDeviceId}`,
  );

  error.mockClear();
  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({
        chatThreadId,
        devices: [{ ...devices[1], services: [] }],
      });
    }),
  );

  await expect(
    remoteCommand.parseAsync(
      [
        "pipe",
        "--device-id",
        buildDeviceId,
        "--reason",
        "Forward dev server",
        "3000",
      ],
      { from: "user" },
    ),
  ).rejects.toThrow("process.exit called");
  expect(error.mock.calls.flat().join("\n")).toContain(
    "forward is unavailable on Build Mac",
  );

  error.mockClear();
  await expect(
    remoteCommand.parseAsync(
      [
        "exec",
        "--device-id",
        buildDeviceId,
        "--reason",
        "Echo greeting",
        "echo hi",
      ],
      { from: "user" },
    ),
  ).rejects.toThrow("process.exit called");
  expect(error.mock.calls.flat().join("\n")).toContain(
    "exec is unavailable on Build Mac",
  );

  // Verify --reason is required on exec, upload, download, and pipe.
  for (const name of ["exec", "upload", "download", "pipe"]) {
    const sub = remoteCommand.commands.find((c) => {
      return c.name() === name;
    });
    const reasonOpt = sub?.options.find((opt) => {
      return opt.long === "--reason";
    });
    expect(reasonOpt?.required).toBe(true);
  }
});

it("supports --stdin on remote exec and rejects ambiguous or empty input", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const error = vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("process.exit called");
  });

  const approvedDevices = devices.map((d) => {
    return { ...d, accessAllowed: true };
  });
  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({ chatThreadId, devices: approvedDevices });
    }),
  );

  await expect(
    remoteCommand.parseAsync(
      ["exec", "--device-id", desktopDeviceId, "--reason", "Missing command"],
      { from: "user" },
    ),
  ).rejects.toThrow("process.exit called");
  expect(error.mock.calls.flat().join("\n")).toContain(
    "Provide a <command> argument or pass --stdin",
  );

  error.mockClear();
  await expect(
    remoteCommand.parseAsync(
      [
        "exec",
        "--device-id",
        desktopDeviceId,
        "--reason",
        "Conflicting input",
        "--stdin",
        "echo hi",
      ],
      { from: "user" },
    ),
  ).rejects.toThrow("process.exit called");
  expect(error.mock.calls.flat().join("\n")).toContain(
    "Pass either a <command> argument or --stdin, not both.",
  );

  error.mockClear();
  vi.spyOn(process.stdin, Symbol.asyncIterator).mockImplementationOnce(
    async function* () {
      yield Buffer.from("   \n");
      return undefined;
    },
  );
  await expect(
    remoteCommand.parseAsync(
      [
        "exec",
        "--device-id",
        desktopDeviceId,
        "--reason",
        "Empty stdin",
        "--stdin",
      ],
      { from: "user" },
    ),
  ).rejects.toThrow("process.exit called");
  expect(error.mock.calls.flat().join("\n")).toContain(
    "Stdin command is empty.",
  );

  const script = "python3 - << 'EOF'\nprint('hello \"world\"')\nEOF\n";
  vi.spyOn(process.stdin, Symbol.asyncIterator).mockImplementationOnce(
    async function* () {
      yield Buffer.from(script);
      return undefined;
    },
  );

  const tempDir = mkdtempSync(join(tmpdir(), "okou-remote-stdin-"));
  vi.stubEnv("TMPDIR", tempDir);
  const key = await daemonKey(desktopDeviceId, "control");
  ensurePrivateDir(deviceDir(key));
  const sockPath = daemonSocketPath(key);

  let receivedExec: {
    readonly command?: string;
    readonly reason?: string;
  } | null = null;
  const daemonServer = createServer((socket) => {
    let buf = "";
    socket.on("data", (chunk) => {
      buf += chunk.toString("utf8");
      const newlineIdx = buf.indexOf("\n");
      if (newlineIdx === -1) return;
      const req = JSON.parse(buf.slice(0, newlineIdx)) as {
        readonly type: string;
        readonly command?: string;
        readonly reason?: string;
      };
      if (req.type === "ping") {
        socket.end(`${JSON.stringify({ ok: true })}\n`);
        return;
      }
      if (req.type === "exec") {
        receivedExec = req;
        const jobId = "job-stdin";
        const stdoutPath = join(tempDir, "stdout");
        const stderrPath = join(tempDir, "stderr");
        const statusPath = join(tempDir, "status.json");
        const output = Buffer.from("ran-from-stdin\n", "utf8");
        socket.write(
          `${JSON.stringify({ type: "created", jobId, stdoutPath, stderrPath, statusPath })}\n`,
        );
        socket.write(
          `${JSON.stringify({ type: "data", stream: "stdout", base64: output.toString("base64") })}\n`,
        );
        socket.end(
          `${JSON.stringify({
            type: "exited",
            status: {
              jobId,
              deviceId: desktopDeviceId,
              pid: 1234,
              state: "exited",
              exitCode: 0,
              signal: null,
              stdoutBytes: output.byteLength,
              stderrBytes: 0,
              stdoutTruncatedRemote: false,
              stderrTruncatedRemote: false,
              remoteStdoutPath: null,
              remoteStderrPath: null,
              startedAt: "2026-12-10T10:00:00.000Z",
              finishedAt: "2026-12-10T10:00:01.000Z",
              error: null,
            },
          })}\n`,
        );
      }
    });
  });

  await new Promise<void>((resolve, reject) => {
    daemonServer.once("error", reject);
    daemonServer.listen(sockPath, () => {
      resolve();
    });
  });

  const stdoutChunks: string[] = [];
  vi.spyOn(process.stdout, "write").mockImplementation((chunk) => {
    stdoutChunks.push(
      typeof chunk === "string" ? chunk : Buffer.from(chunk).toString("utf8"),
    );
    return true;
  });

  try {
    await remoteCommand.parseAsync(
      [
        "exec",
        "--device-id",
        desktopDeviceId,
        "--reason",
        "Run multiline script",
        "--stdin",
      ],
      { from: "user" },
    );
  } finally {
    await new Promise<void>((resolve) => {
      daemonServer.close(() => {
        resolve();
      });
    });
    rmSync(tempDir, { recursive: true, force: true });
  }

  expect(receivedExec).toMatchObject({
    command: script,
    reason: "Run multiline script",
  });
  expect(stdoutChunks.join("")).toBe("ran-from-stdin\n");
  expect(process.exitCode).toBe(0);
});

it("shows the update command only for Runs with the update capability", () => {
  for (const enabled of [false, true]) {
    vi.stubEnv(
      "OKOU_TOKEN",
      capturedRunToken(
        enabled
          ? ["computer-use:write", "computer-use:update"]
          : ["computer-use:write"],
      ),
    );
    expect(
      createRemoteCommand().helpInformation().includes("update [options]"),
    ).toBe(enabled);
  }
});

it("updates an owned computer without a grant and verifies the online version", async () => {
  vi.stubEnv(
    "OKOU_TOKEN",
    capturedRunToken(["computer-use:write", "computer-use:update"]),
  );
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const root = "http://localhost:3000/api";
  const requests: unknown[] = [];
  let version = "1.9.0";
  server.use(
    http.get(root + "/run/remote-devices/directory", ({ request }) => {
      const id = new URL(request.url).searchParams.get("inspect");
      return HttpResponse.json({
        chatThreadId,
        devices:
          id === desktopDeviceId
            ? [
                {
                  ...devices[0],
                  status: "online",
                  software: {
                    product: "node",
                    version,
                    supportsRemoteUpdate: true,
                  },
                },
              ]
            : [],
      });
    }),
    http.get(root + "/remote-devices/releases", () => {
      return HttpResponse.json({ desktop: null, node: "1.10.0" });
    }),
    http.post(
      root + "/remote-devices/" + desktopDeviceId + "/update",
      async ({ request }) => {
        requests.push(await request.json());
        version = "1.10.1";
        return new HttpResponse(null, { status: 202 });
      },
    ),
  );
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  const remote = createRemoteCommand();
  const args = ["update", desktopDeviceId, "--json"];
  await remote.parseAsync(args, { from: "user" });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toEqual({
    deviceId: desktopDeviceId,
    status: "updated",
    previousVersion: "1.9.0",
    version: "1.10.1",
  });
  await remote.parseAsync(args, { from: "user" });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toEqual({
    deviceId: desktopDeviceId,
    status: "current",
    version: "1.10.1",
  });
  expect(requests).toEqual([{ currentVersion: "1.9.0" }]);
});

it.each([
  [{ sharedWithMe: true }, "Only the owner"],
  [{ status: "offline" }, "Reconnect"],
  [
    {
      software: {
        product: "node",
        version: "1.24.2",
        supportsRemoteUpdate: false,
      },
    },
    "Update locally",
  ],
])(
  "explains why a computer cannot be updated remotely (%j)",
  async (fields, reason) => {
    vi.stubEnv(
      "OKOU_TOKEN",
      capturedRunToken(["computer-use:write", "computer-use:update"]),
    );
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    server.use(
      http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
        return HttpResponse.json({
          chatThreadId,
          devices: [
            {
              ...devices[0],
              status: "online",
              software: {
                product: "desktop",
                version: "1.27.0",
                supportsRemoteUpdate: true,
              },
              ...fields,
            },
          ],
        });
      }),
    );
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    vi.spyOn(process, "exit").mockImplementation(() => {
      throw new Error("exit");
    });
    await expect(
      createRemoteCommand().parseAsync(["update", desktopDeviceId], {
        from: "user",
      }),
    ).rejects.toThrow("exit");
    expect(error).toHaveBeenCalledWith(expect.stringContaining(reason));
  },
);

it("shows and manages one Node by its registration ID", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const root = "http://localhost:3000/api";
  const node = root + "/remote-devices/" + desktopDeviceId;
  const mutations: unknown[] = [];
  server.use(
    http.get(root + "/run/remote-devices/directory", () => {
      return HttpResponse.json({
        chatThreadId,
        devices,
      });
    }),
    http.patch(node, async ({ request }) => {
      mutations.push(await request.json());
      return HttpResponse.json({ ...devices[0], displayName: "Studio" });
    }),
    http.delete(node, () => {
      mutations.push("deleted");
      return new HttpResponse(null, { status: 204 });
    }),
  );
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  const remote = createRemoteCommand();
  await remote.parseAsync(["list", "--json"], { from: "user" });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toEqual({ connections });
  await remote.parseAsync(["show", desktopDeviceId, "--json"], {
    from: "user",
  });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toEqual(connections[0]);
  await remote.parseAsync(["rename", desktopDeviceId, "Studio"], {
    from: "user",
  });
  await remote.parseAsync(["delete", desktopDeviceId], { from: "user" });
  expect(mutations).toEqual([{ displayName: "Studio" }, "deleted"]);
});

it("explains the desktop access and uncertain delivery checks before connecting", async () => {
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  await remoteCommand.parseAsync(["guide"], { from: "user" });
  expect(log).toHaveBeenCalledWith(
    expect.stringContaining(
      "Foreground Chrome needs no extension or profile lookup",
    ),
  );
  expect(log).toHaveBeenCalledWith(
    expect.stringContaining(
      "verify the requested window, profile, tab and account",
    ),
  );
  expect(log).toHaveBeenCalledWith(
    expect.stringContaining("--service network"),
  );
  expect(log).toHaveBeenCalledWith(
    expect.stringContaining("disposition.retry"),
  );
  expect(log).toHaveBeenCalledWith(expect.stringContaining("type --stdin"));
});

it.each([true, false])(
  "requests Control on Mac or Node with batchAccess=%s",
  async (batchAccess) => {
    vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
    server.use(
      http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
        return HttpResponse.json({
          chatThreadId,
          devices: [
            {
              ...devices[0],
              unifiedAccess: batchAccess,
              batchAccess,
              services: [
                { service: "exec", action: "ask", expiresAt: null },
                { service: "fs", action: "ask", expiresAt: null },
              ],
            },
          ],
        });
      }),
    );
    const log = vi.spyOn(console, "log").mockImplementation(() => {});
    for (const args of [[], ["--service", "control"], ["--service", "fs"]]) {
      await createRemoteCommand().parseAsync(
        [
          "request-access",
          desktopDeviceId,
          ...args,
          "--reason",
          "Build",
          "--callback-prompt",
          "Build the app",
          "--json",
        ],
        { from: "user" },
      );
      const action = JSON.parse(String(log.mock.lastCall?.[0])) as {
        authorizationUrl: string;
      };
      expect(new URL(action.authorizationUrl).pathname).toBe(actionPath);
      expect(issuedActions.at(-1)).toMatchObject({
        resumePrompt: "Build the app",
        request: {
          arguments: {
            items: [{ deviceId: desktopDeviceId, service: "control" }],
          },
        },
      });
    }
  },
);

it.each(["network", "forward"])(
  "binds %s to Network even when Control is allowed",
  async (service) => {
    vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
    server.use(
      http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
        return HttpResponse.json({
          chatThreadId,
          devices: [
            {
              ...devices[0],
              accessAllowed: true,
              services: [
                { service: "exec", action: "allow", expiresAt: null },
                { service: "forward", action: "ask", expiresAt: null },
              ],
            },
          ],
        });
      }),
    );
    const log = vi.spyOn(console, "log").mockImplementation(() => {});
    await createRemoteCommand().parseAsync(
      [
        "request-access",
        desktopDeviceId,
        "--service",
        service,
        "--reason",
        "Preview",
        "--callback-prompt",
        "Check the preview",
        "--json",
      ],
      { from: "user" },
    );
    const action = JSON.parse(String(log.mock.lastCall?.[0])) as {
      authorizationUrl: string;
    };
    expect(new URL(action.authorizationUrl).pathname).toBe(actionPath);
    expect(issuedActions.at(-1)?.request).toMatchObject({
      arguments: {
        items: [{ deviceId: desktopDeviceId, service: "network" }],
      },
    });
  },
);

it("never emits a whole-device approval for a computer with no scoped policies", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({ chatThreadId, devices });
    }),
  );
  const error = vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("exit");
  });
  await expect(
    createRemoteCommand().parseAsync(
      [
        "request-access",
        desktopDeviceId,
        "--reason",
        "Build",
        "--callback-prompt",
        "Continue build",
      ],
      { from: "user" },
    ),
  ).rejects.toThrow("exit");
  expect(error.mock.calls.flat().join(" ")).toContain("device-wide approval");
});

it.each(["control", "network"])(
  "refuses a denied %s request",
  async (service) => {
    vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    server.use(
      http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
        return HttpResponse.json({
          chatThreadId,
          devices: [
            {
              ...devices[0],
              services: [
                { service: "exec", action: "ask", expiresAt: null },
                {
                  service: "fs",
                  action: "deny",
                  expiresAt: null,
                },
                {
                  service: "forward",
                  action: "deny",
                  expiresAt: null,
                },
              ],
            },
          ],
        });
      }),
    );
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    const log = vi.spyOn(console, "log").mockImplementation(() => {});
    vi.spyOn(process, "exit").mockImplementation(() => {
      throw new Error("exit");
    });
    await expect(
      createRemoteCommand().parseAsync(
        [
          "request-access",
          desktopDeviceId,
          "--service",
          service,
          "--reason",
          "Build",
          "--callback-prompt",
          "Continue build",
          "--json",
        ],
        { from: "user" },
      ),
    ).rejects.toThrow("exit");
    expect(error.mock.calls.flat().join(" ")).toContain(
      "unavailable or denied",
    );
    expect(log).not.toHaveBeenCalled();
  },
);

it("reports the owner's audience in list and show", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const sharing = { scope: "members", userIds: ["user_alice", "user_bob"] };
  server.use(
    http.get(
      "http://localhost:3000/api/run/remote-devices/directory",
      ({ request }) => {
        const inspect = new URL(request.url).searchParams.get("inspect");
        if (inspect !== "all" && inspect !== desktopDeviceId)
          return new HttpResponse(null, { status: 400 });
        return HttpResponse.json({
          chatThreadId,
          devices: [
            {
              ...devices[0],
              sharing,
              status: "online",
            },
            devices[1],
          ],
        });
      },
    ),
  );
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  const remote = createRemoteCommand();
  await remote.parseAsync(["list", "--json"], { from: "user" });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toEqual({
    connections: [
      {
        ...connections[0],
        sharing,
        status: "online",
      },
      connections[1],
    ],
  });
  await remote.parseAsync(["show", desktopDeviceId], { from: "user" });
  expect(log.mock.lastCall?.[0]).toContain(
    "online · shared with: user_alice, user_bob",
  );
});

it("keeps incoming shares distinct from private and organization-wide hosts", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  const remote = createRemoteCommand();
  for (const [metadata, label] of [
    [{ sharedWithMe: true }, "shared with me"],
    [
      { sharing: { scope: "private" }, status: "offline" },
      "offline · sharing: private",
    ],
    [
      {
        sharing: { scope: "organization" },
        status: "online",
      },
      "online · sharing: organization",
    ],
  ] as const) {
    server.use(
      http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
        return HttpResponse.json({
          chatThreadId,
          devices: [{ ...devices[0], ...metadata }],
        });
      }),
    );
    await remote.parseAsync(["list"], { from: "user" });
    expect(log.mock.calls.at(-2)?.[0]).toContain(label);
  }
});

it("shows each service once and keeps partial, expired and denied grants distinct", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const until = "2099-02-01T00:00:00Z";
  const earlier = "2099-01-01T00:00:00Z";
  const expired = "2000-01-01T00:00:00Z";
  const base = { ...devices[0], batchAccess: true, accessAllowed: true };
  let state = "active";
  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({
        chatThreadId,
        devices: [
          {
            ...base,
            services: [
              { service: "exec", action: "allow", expiresAt: null },
              {
                service: "fs",
                action: state === "denied" ? "deny" : "allow",
                expiresAt: state === "denied" ? null : until,
              },
              {
                service: "forward",
                action: "allow",
                expiresAt: state === "active" ? expired : until,
              },
            ],
            resourcePolicy: {
              action: "allow",
              expiresAt: state === "active" ? earlier : expired,
            },
          },
        ],
      });
    }),
  );
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  const remote = createRemoteCommand();
  await remote.parseAsync(["list", "--json"], { from: "user" });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toEqual({
    connections: [
      {
        id: desktopDeviceId,
        kind: "desktop",
        serviceSessions: true,
        supportsTunnelV3: true,
        displayName: "Work Mac",
        lastSeenAt: null,
        services: [
          { service: "control", action: "allow", expiresAt: earlier },
          { service: "network", action: "ask", expiresAt: null },
        ],
      },
    ],
  });
  for (const [next, action] of [
    ["partial", "ask"],
    ["denied", "deny"],
  ] as const) {
    state = next;
    await remote.parseAsync(["show", desktopDeviceId, "--json"], {
      from: "user",
    });
    expect(JSON.parse(String(log.mock.lastCall?.[0]))).toMatchObject({
      services: [
        { service: "control", action, expiresAt: null },
        { service: "network", action: "allow", expiresAt: until },
      ],
    });
  }
});

it("registers the same deduplicated, scoped remote request it links to", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
  const dir = mkdtempSync(join(tmpdir(), "remote-approval-"));
  const file = join(dir, "batch.json");
  const control = {
    deviceId: buildDeviceId,
    service: "control",
    reason: "Check + build",
  };
  writeFileSync(
    file,
    JSON.stringify([
      control,
      control,
      { ...control, service: "network", reason: "Transfer" },
    ]),
  );
  let posted: unknown;
  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({
        chatThreadId,
        devices: [
          {
            ...devices[1],
            services: ["exec", "fs", "forward"].map((service) => {
              return {
                service,
                action: "ask",
                expiresAt: null,
              };
            }),
          },
        ],
      });
    }),
    http.post(
      "http://localhost:3000/api/run/remote-devices/approval-requests",
      async ({ request }) => {
        posted = await request.json();
        return new HttpResponse(null, { status: 204 });
      },
    ),
  );
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  try {
    await createRemoteCommand().parseAsync(
      [
        "request-access",
        "--batch-file",
        file,
        "--callback-prompt",
        "Resume",
        "--json",
      ],
      { from: "user" },
    );
    const { authorizationUrl } = JSON.parse(String(log.mock.lastCall?.[0]));
    const url = new URL(authorizationUrl);
    expect(url.pathname + url.search).toBe(actionPath);
    expect(posted).toBeUndefined();
    expect(issuedActions[0]?.request.arguments).toEqual({
      items: [
        {
          deviceId: buildDeviceId,
          service: "control",
          reason: "Check + build",
          operations: ["exec", "fs"],
        },
        {
          deviceId: buildDeviceId,
          service: "network",
          reason: "Transfer",
          operations: ["forward"],
        },
      ],
    });
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

it("uses the non-resources Control daemon for resource-less devices and rejects remote update uniformly", async () => {
  vi.stubEnv(
    "OKOU_TOKEN",
    capturedRunToken(["computer-use:shell:write", "computer-use:update"]),
  );
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const phoneId = "c0000000-0000-4000-8000-000000000009";
  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({
        chatThreadId,
        devices: [
          {
            id: phoneId,
            displayName: "Pixel",
            accessAllowed: true,
            accessExpiresAt: null,
            supportsTunnelV3: true,
            serviceSessions: true,
            services: [
              { service: "exec", action: "allow", expiresAt: null },
              { service: "fs", action: "allow", expiresAt: null },
              { service: "forward", action: "ask", expiresAt: null },
            ],
            connections: [
              {
                id: phoneId,
                displayName: "Pixel",
                kind: "android",
                lastSeenAt: null,
              },
            ],
          },
        ],
      });
    }),
  );

  const tempDir = mkdtempSync(join(tmpdir(), "okou-remote-android-daemon-"));
  vi.stubEnv("TMPDIR", tempDir);
  const key = await daemonKey(phoneId, "shared-control");
  ensurePrivateDir(deviceDir(key));
  const sockPath = daemonSocketPath(key);

  let receivedCommand: string | undefined;
  const daemonServer = createServer((socket) => {
    let buf = "";
    socket.on("data", (chunk) => {
      buf += chunk.toString("utf8");
      const newlineIdx = buf.indexOf("\n");
      if (newlineIdx === -1) return;
      const req = JSON.parse(buf.slice(0, newlineIdx)) as {
        readonly type: string;
        readonly command?: string;
      };
      if (req.type === "ping") {
        socket.end(`${JSON.stringify({ ok: true })}\n`);
        return;
      }
      if (req.type === "exec") {
        receivedCommand = req.command;
        socket.write(
          `${JSON.stringify({
            type: "created",
            jobId: "job-android",
            dir: tempDir,
            stdoutPath: join(tempDir, "stdout"),
            stderrPath: join(tempDir, "stderr"),
            statusPath: join(tempDir, "status.json"),
          })}\n`,
        );
        socket.end(
          `${JSON.stringify({
            type: "exited",
            status: {
              jobId: "job-android",
              exitCode: 0,
              signal: null,
              timedOut: false,
              stdoutBytes: 0,
              stderrBytes: 0,
              remoteStdoutPath: null,
              remoteStderrPath: null,
            },
          })}\n`,
        );
        return;
      }
      socket.end(`${JSON.stringify({ ok: false, error: "unexpected" })}\n`);
    });
  });

  await new Promise<void>((resolve, reject) => {
    daemonServer.once("error", reject);
    daemonServer.listen(sockPath, () => {
      daemonServer.off("error", reject);
      resolve();
    });
  });

  const error = vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("process.exit called");
  });

  try {
    await createRemoteCommand().parseAsync(
      ["exec", "--device-id", phoneId, "--reason", "Check phone", "true"],
      { from: "user" },
    );
    expect(receivedCommand).toBe("true");
    expect(process.exitCode).toBe(0);

    await expect(
      createRemoteCommand().parseAsync(["update", phoneId], { from: "user" }),
    ).rejects.toThrow("process.exit called");
    expect(error.mock.calls.flat().join("\n")).toContain(
      "Remote update unavailable. Update locally on the computer.",
    );
  } finally {
    await new Promise<void>((resolve) => {
      daemonServer.close(() => {
        resolve();
      });
    });
    rmSync(tempDir, { recursive: true, force: true });
  }
});
