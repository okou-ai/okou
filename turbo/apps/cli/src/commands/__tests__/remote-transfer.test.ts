import { once } from "node:events";
import { readFile, writeFile } from "node:fs/promises";
import { createServer } from "node:net";
import { join } from "node:path";
import { http, HttpResponse } from "msw";
import { expect, it, onTestFinished, vi } from "vitest";
import { createRemoteCommand } from "../remote";
import { testContext } from "../../test/cli-context";
import { capturedRunToken } from "../../test/fixtures/captured-run-token";
import { daemonKey } from "../../lib/remote/daemon";
import {
  deviceDir,
  daemonSocketPath,
  ensurePrivateDir,
} from "../../lib/remote/paths";

const cli = testContext();
const id = "c0000000-0000-4000-8000-000000000002";
const url = "https://api.okou.ai";
const options = ["--device-id", id.toUpperCase(), "--reason", " File    copy "];

function directory(access: Record<string, unknown>) {
  cli.use(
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
  return cli.runCli(["remote", ...args, ...options]);
}

// Exercise the actual daemon lookup and process launch. Only the external
// executables and the daemon's ping response are fixtures.
async function helpers(exit = 0) {
  const tmp = await cli.directory();
  vi.stubEnv("TMPDIR", tmp);
  vi.stubEnv("PATH", `${tmp}:${process.env.PATH}`);
  vi.stubEnv("OKOU_NODE_BIN", join(tmp, "okou-node"));
  const sockets = [];
  for (const service of ["fs", "rsync", "thread-fs"] as const) {
    const key = await daemonKey(id, service);
    ensurePrivateDir(deviceDir(key));
    const path = daemonSocketPath(key);
    const server = createServer((socket) => {
      socket.once("data", () => {
        socket.end('{"ok":true}\n');
      });
    });
    server.listen(path);
    await once(server, "listening");
    onTestFinished(async () => {
      await server[Symbol.asyncDispose]();
    });
    sockets.push(path);
  }
  for (const name of ["okou-node", "rsync"]) {
    await writeFile(
      join(tmp, name),
      `#!/bin/sh
printf '%s\\n' "${name}" "$OKOU_REMOTE_RSYNC_SOCK" "$OKOU_REMOTE_RSYNC_REASON" "$@" >> "$TMPDIR/calls"
exit ${exit}
`,
      { mode: 0o700 },
    );
  }
  return {
    fs: sockets[0],
    rsync: sockets[1],
    thread: sockets[2],
    async calls() {
      return (await readFile(join(tmp, "calls"), "utf8")).trimEnd().split("\n");
    },
  };
}

it.each(["upload", "download"])(
  "uses native file transfer for Thread %s without a device lookup",
  async (direction) => {
    vi.stubEnv(
      "OKOU_TOKEN",
      capturedRunToken(["computer-use:shell:write", "sandbox-node:publish"]),
    );
    const probe = await helpers();
    const paths =
      direction === "upload" ? ["local", "~/remote"] : ["~/remote", "local"];
    const result = await cli.runCli([
      "remote",
      direction,
      ...paths,
      "--thread-id",
      id.toUpperCase(),
      "--reason",
      "Copy",
    ]);
    expect(result.code).toBe(0);
    expect(await probe.calls()).toEqual([
      "okou-node",
      "",
      "",
      "__fs",
      "--",
      probe.thread,
      direction,
      "local",
      "~/remote",
      "Copy",
    ]);
  },
);

it("rejects ambiguous targets and missing shell access before starting a peer operation", async () => {
  vi.stubEnv("OKOU_TOKEN", capturedRunToken(["sandbox-node:publish"]));
  for (const args of [
    ["exec", "pwd"],
    ["upload", "input", "~/input"],
    ["download", "~/output", "output"],
  ]) {
    const command = [
      "remote",
      ...args,
      "--thread-id",
      id,
      "--reason",
      "Inspect files",
    ];
    const ambiguous = await cli.runCli([...command, "--device-id", id]);
    expect(ambiguous.code).toBe(1);
    expect(ambiguous.stderr).toContain(
      "Choose either --thread-id or --device-id",
    );
    const denied = await cli.runCli(command);
    expect(denied.code).toBe(1);
    expect(denied.stderr).toContain("computer-use:shell:write");
  }
});

it("keeps the comparison command out of both help levels", async () => {
  const top = await cli.runCli(["--help"]);
  const remote = createRemoteCommand().helpInformation();
  expect(top.stdout).toContain("remote");
  expect(top.stdout).not.toContain("__fs");
  expect(remote).toContain("upload");
  expect(remote).toContain("download");
  expect(remote).not.toContain("__fs");
});

it.each(["upload", "download"] as const)(
  "pins the transport and maps %s paths on a shared computer",
  async (direction) => {
    const probe = await helpers();
    const services = [{ service: "fs", action: "allow", expiresAt: null }];
    directory({ sharedWithMe: true, services });
    const paths =
      direction === "upload"
        ? ["./local dir", "~/remote"]
        : ["~/remote", "./local dir"];
    const native = await run("__fs", direction, ...paths, "--stats");
    expect(native).toMatchObject({ code: 0, stdout: "" });
    const args = [
      "okou-node",
      "",
      "",
      "__fs",
      "--stats",
      "--",
      probe.fs,
      direction,
      "./local dir",
      "~/remote",
      "File copy",
    ];
    expect(await probe.calls()).toEqual(args);
    expect((await run(direction, ...paths)).code).toBe(1);
    expect(await probe.calls()).toEqual(args);
    directory({
      sharedWithMe: true,
      services: [
        ...services,
        { service: "exec", action: "allow", expiresAt: null },
      ],
    });
    const baseline = await run(direction, ...paths);
    expect(baseline.code).toBe(0);
    expect(baseline.stdout).toContain(paths.join(" -> "));
    expect(await probe.calls()).toEqual([
      ...args,
      "rsync",
      probe.rsync,
      "File copy",
      "-rlt",
      "--no-secluded-args",
      "-e",
      expect.stringContaining("rsh.sh"),
      ...(direction === "upload"
        ? ["./local dir", "okou-remote:~/remote"]
        : ["okou-remote:~/remote", "./local dir"]),
    ]);
  },
);

it.each([
  { accessAllowed: false },
  { accessExpiresAt: "2000-01-01T00:00:00.000Z" },
  { services: [{ service: "fs", action: "deny", expiresAt: null }] },
  { services: [{ service: "exec", action: "allow", expiresAt: null }] },
])(
  "rejects unavailable or expired access before starting a helper",
  async (access) => {
    directory(access);
    const result = await run("__fs", "download", "~/remote", "./local");
    expect(result.code).toBe(1);
    expect(result.stderr).toMatch(
      /Update this computer|access is denied|fs is unavailable/,
    );
  },
);

it("uses the rsync socket on an owner connection with resources", async () => {
  const probe = await helpers();
  directory({});
  const result = await run("upload", "./local", "~/remote");
  expect(result.code, result.stderr).toBe(0);
  expect((await probe.calls()).slice(0, 2)).toEqual(["rsync", probe.rsync]);
});

it("keeps the agent shell capability check on both transports", async () => {
  vi.stubEnv("OKOU_TOKEN", capturedRunToken([]));
  directory({
    sharedWithMe: true,
    services: ["fs", "exec"].map((service) => {
      return { service, action: "allow", expiresAt: null };
    }),
  });
  for (const prefix of [[], ["__fs"]]) {
    const result = await run(...prefix, "upload", "./local", "~/remote");
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("computer-use:shell:write");
  }
});

it("propagates an incompatible helper's exit on a managed device without retrying over exec", async () => {
  const probe = await helpers(2);
  directory({
    managed: true,
    resourcePolicy: { action: "allow", expiresAt: null },
    services: ["exec", "fs"].map((service) => {
      return { service, action: "allow", expiresAt: null };
    }),
  });
  const result = await run("__fs", "upload", "./local", "~/remote");
  expect(result.code).toBe(1);
  expect(result.stderr).toContain("file transfer failed (2)");
  expect(await probe.calls()).toEqual([
    "okou-node",
    "",
    "",
    "__fs",
    "--",
    probe.fs,
    "upload",
    "./local",
    "~/remote",
    "File copy",
  ]);
});
