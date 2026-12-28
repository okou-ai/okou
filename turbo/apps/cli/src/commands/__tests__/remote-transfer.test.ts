import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { server } from "../../mocks/server";
import { runFileTransfer } from "../../lib/remote/fs-client";
import { runDesktopRemoteRsync } from "../../lib/remote/rsync-client";
import { createRemoteCommand } from "../remote";

vi.mock("../../lib/remote/fs-client", () => {
  return { runFileTransfer: vi.fn() };
});
vi.mock("../../lib/remote/rsync-client", () => {
  return {
    runDesktopRemoteRsync: vi.fn(),
  };
});

const id = "c0000000-0000-4000-8000-000000000002";
const url = "http://localhost:3000";
const options = [
  "--connection-id",
  id.toUpperCase(),
  "--reason",
  " File    copy ",
];

function directory(access: Record<string, unknown>) {
  server.use(
    http.get(`${url}/api/run/remote-devices/directory`, () => {
      return HttpResponse.json({
        chatThreadId: "a0000000-0000-4000-8000-000000000001",
        devices: [
          {
            id,
            displayName: "Computer",
            accessAllowed: true,
            accessExpiresAt: null,
            serviceSessions: true,
            supportsTunnelV3: true,
            connections: [
              {
                id,
                kind: "desktop",
                displayName: "Computer",
                lastSeenAt: null,
              },
            ],
            ...access,
          },
        ],
      });
    }),
  );
}

function run(...args: string[]) {
  return createRemoteCommand().parseAsync([...args, ...options], {
    from: "user",
  });
}

beforeEach(() => {
  vi.stubEnv("OKOU_TOKEN", "test-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", url);
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("exit");
  });
  vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(console, "log").mockImplementation(() => {});
});

afterEach(() => {
  vi.unstubAllEnvs();
  vi.restoreAllMocks();
  vi.clearAllMocks();
});

it("keeps the comparison command hidden and the public rsync commands listed", () => {
  const help = createRemoteCommand().helpInformation();
  expect(help).toContain("upload");
  expect(help).toContain("download");
  expect(help).not.toContain("__fs");
});

it.each(["upload", "download"] as const)(
  "pins the transport and maps %s paths on a shared computer",
  async (direction) => {
    const services = [{ service: "fs", action: "allow", expiresAt: null }];
    directory({ sharedWithMe: true, services });
    const paths =
      direction === "upload"
        ? ["./local", "~/remote"]
        : ["~/remote", "./local"];
    await run("__fs", direction, ...paths, "--stats");
    expect(runFileTransfer).toHaveBeenCalledWith({
      connectionId: id,
      direction,
      reason: "File copy",
      local: "./local",
      remote: "~/remote",
      stats: true,
    });
    expect(console.log).not.toHaveBeenCalled();
    await expect(run(direction, ...paths)).rejects.toThrow("exit");
    expect(runDesktopRemoteRsync).not.toHaveBeenCalled();
    directory({
      sharedWithMe: true,
      services: [
        ...services,
        { service: "exec", action: "allow", expiresAt: null },
      ],
    });
    await run(direction, ...paths);
    expect(runDesktopRemoteRsync).toHaveBeenCalledWith({
      connectionId: id,
      direction,
      reason: "File copy",
      service: "shared-control",
      sourcePath: paths[0],
      destinationPath: paths[1],
    });
    expect(runFileTransfer).toHaveBeenCalledTimes(1);
  },
);

it.each([
  { accessAllowed: false },
  { accessExpiresAt: "2000-01-01T00:00:00.000Z" },
  { services: [{ service: "fs", action: "deny", expiresAt: null }] },
  { services: [{ service: "exec", action: "allow", expiresAt: null }] },
])(
  "rejects unavailable or expired file access before starting a helper",
  async (access) => {
    directory(access);
    await expect(
      run("__fs", "download", "~/remote", "./local"),
    ).rejects.toThrow("exit");
    expect(process.exit).toHaveBeenCalledWith(1);
    expect(runFileTransfer).not.toHaveBeenCalled();
    expect(runDesktopRemoteRsync).not.toHaveBeenCalled();
  },
);

it("keeps the agent shell capability check on both transports", async () => {
  const payload = Buffer.from(
    JSON.stringify({ scope: "okou", capabilities: [] }),
  ).toString("base64url");
  vi.stubEnv("OKOU_TOKEN", `vm0_sandbox_header.${payload}.test`);
  directory({
    sharedWithMe: true,
    services: ["fs", "exec"].map((service) => {
      return { service, action: "allow", expiresAt: null };
    }),
  });
  for (const prefix of [[], ["__fs"]]) {
    await expect(
      run(...prefix, "upload", "./local", "~/remote"),
    ).rejects.toThrow("exit");
    expect(console.error).toHaveBeenLastCalledWith(
      expect.stringContaining("computer-use:shell:write"),
    );
  }
  expect(runFileTransfer).not.toHaveBeenCalled();
  expect(runDesktopRemoteRsync).not.toHaveBeenCalled();
});

it("propagates a managed helper failure without retrying over exec", async () => {
  directory({
    managed: true,
    resourcePolicy: { action: "allow", expiresAt: null },
    services: ["exec", "fs"].map((service) => {
      return {
        service,
        action: "allow",
        expiresAt: null,
      };
    }),
  });
  vi.mocked(runFileTransfer).mockRejectedValueOnce(
    new Error("Incompatible file daemon"),
  );
  await expect(run("__fs", "upload", "./local", "~/remote")).rejects.toThrow(
    "exit",
  );
  expect(console.error).toHaveBeenCalledWith(
    expect.stringContaining("Incompatible file daemon"),
  );
  expect(process.exit).toHaveBeenCalledWith(1);
  expect(runDesktopRemoteRsync).not.toHaveBeenCalled();
});
