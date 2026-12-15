import { mkdtempSync, rmSync } from "node:fs";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { http, HttpResponse } from "msw";
import { afterEach, expect, it, vi } from "vitest";
import {
  connectionDir,
  daemonSocketPath,
  ensurePrivateDir,
} from "../../lib/remote/paths";
import { server } from "../../mocks/server";
import { createRemoteCommand, remoteCommand } from "../remote";

const chatThreadId = "a0000000-0000-4000-8000-000000000001";
const desktopConnectionId = "c0000000-0000-4000-8000-000000000002";
const iosConnectionId = "c0000000-0000-4000-8000-000000000003";
const connections = [
  {
    id: desktopConnectionId,
    kind: "desktop",
    displayName: "Work Mac",
    lastSeenAt: null,
    accessAllowed: false,
    accessExpiresAt: null,
  },
  {
    id: iosConnectionId,
    kind: "ios",
    displayName: "Work iPhone",
    lastSeenAt: null,
    accessAllowed: false,
    accessExpiresAt: null,
  },
];
const devices = connections.map(
  ({ id, kind, displayName, lastSeenAt, accessAllowed, accessExpiresAt }) => {
    return {
      id,
      displayName,
      accessAllowed,
      accessExpiresAt,
      connections: [
        { id, kind, displayName, lastSeenAt, sshDependencyIds: [] },
      ],
    };
  },
);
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

it("prints exact connection IDs and builds a Chat-scoped approval link from the Run directory", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({ chatThreadId, devices });
    }),
  );
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  await remoteCommand.parseAsync(["list", "--json"], { from: "user" });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toEqual({ connections });

  await remoteCommand.parseAsync(
    [
      "request-access",
      desktopConnectionId,
      "--reason",
      "Check build + test logs",
      "--callback-prompt",
      "Continue checking logs",
      "--json",
    ],
    { from: "user" },
  );
  const action = JSON.parse(String(log.mock.lastCall?.[0])) as {
    authorizationUrl: string;
  };
  const url = new URL(action.authorizationUrl);
  expect(url.origin).toBe("https://app.okou.ai");
  expect(url.pathname).toBe(`/chats/${chatThreadId}`);
  expect(url.searchParams.get("remoteConnectionApproval")).toBe(
    desktopConnectionId,
  );
  expect(url.searchParams.get("reason")).toBe("Check build + test logs");
  expect(url.searchParams.get("callbackPrompt")).toBe("Continue checking logs");
  expect(url.searchParams.get("threadId")).toBe(chatThreadId);
});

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
          desktopConnectionId,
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
    "exec",
    "upload",
    "download",
    "delegate",
    "pipe",
  ]);
});

it("delegates only the selected services and streams the ticket to the client", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  server.use(
    http.post(
      "http://localhost:3000/api/node-tunnel/delegate",
      async ({ request }) => {
        expect(await request.json()).toEqual({
          connectionId: desktopConnectionId,
          services: ["tcp", "svc:fs"],
        });
        return HttpResponse.json({ ticket: "test.jwt.value", ticketExp: 123 });
      },
    ),
  );
  const output = vi.spyOn(process.stdout, "write").mockReturnValue(true);
  await createRemoteCommand().parseAsync(
    [
      "delegate",
      "--connection-id",
      desktopConnectionId,
      "--services",
      "tcp",
      "svc:fs",
    ],
    { from: "user" },
  );
  expect(output).toHaveBeenCalledWith("test.jwt.value\n");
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

it("only claims an explicit peer loopback port without resolving a device", async () => {
  const payload = Buffer.from(
    JSON.stringify({
      runId: chatThreadId,
      scope: "okou",
      capabilities: ["sandbox-node:publish"],
    }),
  ).toString("base64url");
  vi.stubEnv("OKOU_TOKEN", "vm0_sandbox_header." + payload + ".signature");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const requests: unknown[] = [];
  server.use(
    http.post(
      "http://localhost:3000/api/node-tunnel/sandbox/port",
      async ({ request }) => {
        requests.push(await request.json());
        return HttpResponse.json(
          {
            error: {
              code: "NOT_FOUND",
              message: "No matching published Sandbox service",
            },
          },
          { status: 404 },
        );
      },
    ),
  );
  const error = vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("process.exit called");
  });
  const peer = "a0000000-0000-4000-8000-000000000002";
  for (const [extra, message] of [
    [["--connection-id", desktopConnectionId], "either"],
    [["--remote-host", "example.com"], "127.0.0.1"],
    [[], "No matching published Sandbox service"],
  ] as const) {
    error.mockClear();
    await expect(
      createRemoteCommand().parseAsync(
        [
          "pipe",
          "38658",
          "--run-id",
          peer,
          "--remote-port",
          "38657",
          "--reason",
          "Test peer",
          ...extra,
        ],
        { from: "user" },
      ),
    ).rejects.toThrow("process.exit called");
    expect(error.mock.calls.flat().join("\n")).toContain(message);
  }
  expect(requests).toEqual([{ runId: peer, port: 38657 }]);
});

it("claims only the peer agent with chat-event:write and rejects ambiguous destinations", async () => {
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const requests: unknown[] = [];
  server.use(
    http.post(
      "http://localhost:3000/api/node-tunnel/sandbox/context",
      async ({ request }) => {
        requests.push(await request.json());
        return HttpResponse.json(
          { error: { code: "NOT_FOUND", message: "Peer agent is offline" } },
          { status: 404 },
        );
      },
    ),
  );
  const error = vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("process.exit called");
  });
  const peer = "a0000000-0000-4000-8000-000000000002";
  const service = ["--service", "svc:agent"];
  const run = ["--run-id", peer];
  for (const [capability, args, message] of [
    ["sandbox-node:publish", [...run, ...service], "chat-event:write"],
    ["chat-event:write", [...run, "--service", "svc:exec"], "svc:agent"],
    [
      "chat-event:write",
      [...service, "--connection-id", desktopConnectionId],
      "--run-id",
    ],
    [
      "chat-event:write",
      [...run, ...service, "--remote-port", "3000"],
      "--remote-port",
    ],
    ["chat-event:write", [...run, ...service], "Peer agent is offline"],
  ] as const) {
    const payload = Buffer.from(
      JSON.stringify({
        runId: chatThreadId,
        scope: "okou",
        capabilities: [capability],
      }),
    ).toString("base64url");
    vi.stubEnv("OKOU_TOKEN", "vm0_sandbox_header." + payload + ".signature");
    error.mockClear();
    await expect(
      createRemoteCommand().parseAsync(
        ["pipe", "38658", "--reason", "Peer agent", ...args],
        { from: "user" },
      ),
    ).rejects.toThrow("process.exit called");
    expect(error.mock.calls.flat().join("\n")).toContain(message);
  }
  expect(requests).toEqual([{ runId: peer }]);
});

it("guides unapproved device access and rejects unsupported connection kinds", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const error = vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("process.exit called");
  });

  server.use(
    http.get("http://localhost:3000/api/run/remote-devices/directory", () => {
      return HttpResponse.json({ chatThreadId, devices });
    }),
  );

  await expect(
    remoteCommand.parseAsync(
      [
        "exec",
        "--connection-id",
        desktopConnectionId,
        "--reason",
        "Echo greeting",
        "echo hi",
      ],
      { from: "user" },
    ),
  ).rejects.toThrow("process.exit called");
  expect(error.mock.calls.flat().join("\n")).toContain(
    `okou remote request-access ${desktopConnectionId}`,
  );

  error.mockClear();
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
      [
        "pipe",
        "--connection-id",
        iosConnectionId,
        "--reason",
        "Forward dev server",
        "3000",
      ],
      { from: "user" },
    ),
  ).rejects.toThrow("process.exit called");
  expect(error.mock.calls.flat().join("\n")).toContain(
    "only supported for Desktop/Node connections",
  );

  error.mockClear();
  await expect(
    remoteCommand.parseAsync(
      [
        "exec",
        "--connection-id",
        iosConnectionId,
        "--reason",
        "Echo greeting",
        "echo hi",
      ],
      { from: "user" },
    ),
  ).rejects.toThrow("process.exit called");
  expect(error.mock.calls.flat().join("\n")).toContain(
    "supported for Desktop connections",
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
      [
        "exec",
        "--connection-id",
        desktopConnectionId,
        "--reason",
        "Missing command",
      ],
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
        "--connection-id",
        desktopConnectionId,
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
        "--connection-id",
        desktopConnectionId,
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
  ensurePrivateDir(connectionDir(desktopConnectionId));
  const sockPath = daemonSocketPath(desktopConnectionId);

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
              connectionId: desktopConnectionId,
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
        "--connection-id",
        desktopConnectionId,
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

it("shows and manages one Node by its registration ID", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const root = "http://localhost:3000/api";
  const node = root + "/remote-devices/" + desktopConnectionId;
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
  await remote.parseAsync(["show", desktopConnectionId, "--json"], {
    from: "user",
  });
  expect(JSON.parse(String(log.mock.lastCall?.[0]))).toEqual(connections[0]);
  await remote.parseAsync(["rename", desktopConnectionId, "Studio"], {
    from: "user",
  });
  await remote.parseAsync(["delete", desktopConnectionId], { from: "user" });
  expect(mutations).toEqual([{ displayName: "Studio" }, "deleted"]);
});

it("explains the desktop access and uncertain delivery checks before connecting", async () => {
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  await remoteCommand.parseAsync(["guide"], { from: "user" });
  expect(log).toHaveBeenCalledWith(expect.stringContaining("accessAllowed"));
  expect(log).toHaveBeenCalledWith(
    expect.stringContaining("disposition.retry"),
  );
});

it.each([true, false])(
  "requests Mac access with batchAccess=%s",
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
              unifiedAccess: !batchAccess,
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
    for (const args of [[], ["--service", "fs"]]) {
      await createRemoteCommand().parseAsync(
        [
          "request-access",
          desktopConnectionId,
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
      const params = new URL(action.authorizationUrl).searchParams;
      expect(params.get("callbackPrompt")).toBe("Build the app");
      expect(params.get("threadId")).toBe(chatThreadId);
      expect(params.get("remoteConnectionApproval")).toBe(desktopConnectionId);
      expect(params.get("remoteService")).toBe(
        batchAccess ? (args.length ? "fs" : "exec") : null,
      );
    }
  },
);

it("binds a request to the exact service even when another service is allowed", async () => {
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
      desktopConnectionId,
      "--service",
      "forward",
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
  expect(
    new URL(action.authorizationUrl).searchParams.get("remoteService"),
  ).toBe("forward");
});

it("reports the owner's audience and live Ably quality in list and show", async () => {
  vi.stubEnv("OKOU_TOKEN", "remote-device-run-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  const sharing = { scope: "members", userIds: ["user_alice", "user_bob"] };
  server.use(
    http.get(
      "http://localhost:3000/api/run/remote-devices/directory",
      ({ request }) => {
        const inspect = new URL(request.url).searchParams.get("inspect");
        if (inspect !== "all" && inspect !== desktopConnectionId)
          return new HttpResponse(null, { status: 400 });
        return HttpResponse.json({
          chatThreadId,
          devices: [
            {
              ...devices[0],
              sharing,
              status: "online",
              ablyLatencyMs: inspect === "all" ? 100 : 0,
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
        ablyLatencyMs: 100,
        networkQuality: "fair",
      },
      connections[1],
    ],
  });
  await remote.parseAsync(["show", desktopConnectionId], { from: "user" });
  expect(log.mock.lastCall?.[0]).toContain(
    "online · Ably 0 ms (fast) · shared with: user_alice, user_bob",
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
        ablyLatencyMs: 200,
      },
      "online · Ably 200 ms (slow) · sharing: organization",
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
