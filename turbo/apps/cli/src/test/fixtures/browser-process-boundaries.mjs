import childProcess from "node:child_process";
import { appendFileSync, closeSync, readFileSync, writeSync } from "node:fs";
import { syncBuiltinESMExports } from "node:module";
import { createConnection, createServer } from "node:net";
import { fileURLToPath, URL } from "node:url";
import process from "node:process";
import { setupServer } from "msw/node";

const config = JSON.parse(readFileSync("boundaries.json", "utf8"));

function serveRpc() {
  const request = JSON.parse(readFileSync(0, "utf8"));
  if (
    request.version !== 1 ||
    !["browser.use", "browser.create"].includes(request.method)
  ) {
    process.exitCode = 2;
    return;
  }
  appendFileSync("rpc.ndjson", JSON.stringify(request) + "\n");
  process.stdout.write(
    JSON.stringify({
      type: "result",
      data: {
        ok: true,
        browser: {
          threadId: "c0000000-0000-4000-a000-000000000010",
          name: request.params.name ?? "browser",
          status: "active",
          viewerUrl: "https://app.okou.ai/browsers/test-output",
          screenshotUrl: null,
          timeoutMinutes: 240,
          idleExpiresAt: "2026-11-03T10:10:00.000Z",
          suspendedAt: null,
          suspensionReason: null,
          createdAt: "2026-11-03T10:00:00.000Z",
          updatedAt: "2026-11-03T10:00:00.000Z",
        },
      },
    }) + "\n",
  );
}

function serveBridge() {
  if (config.startupFailure) {
    writeSync(4, '{"error":"private-fixture-detail"}\n');
    closeSync(4);
    return;
  }
  const remote = new URL(config.cdpUrl);
  // Stand-in for the external native helper. Firecracker tests own real vsock.
  const server = createServer((client) => {
    const upstream = createConnection({
      host: remote.hostname,
      port: Number(remote.port),
    });
    client.on("error", () => {
      upstream.destroy();
    });
    upstream.on("error", () => {
      client.destroy();
    });
    client.pipe(upstream).pipe(client);
  });
  server.listen(0, "127.0.0.1", () => {
    writeSync(4, JSON.stringify({ port: server.address().port }) + "\n");
    closeSync(4);
  });
}

function installBoundaries() {
  const spawn = childProcess.spawn;
  const spawnSync = childProcess.spawnSync;
  const fixture = fileURLToPath(import.meta.url);
  childProcess.spawn = (program, args, options) => {
    if (
      program !== "/usr/local/bin/runner-rpc-client" &&
      program !== "/usr/local/bin/guest-task-exec"
    )
      return spawn(program, args, options);
    const childOptions = {
      ...options,
      env: { ...process.env, ...options.env, NODE_OPTIONS: "" },
    };
    if (program === "/usr/local/bin/runner-rpc-client") {
      if (args.length !== 0) throw new Error("Expected a one-shot RPC");
      return spawn(process.execPath, [fixture, "rpc"], childOptions);
    }
    let target = args;
    if (args[0] !== "stop") {
      if (
        args.join(" ") !==
        "--report-fd 3 -- /usr/local/bin/runner-rpc-client browser-bridge --ready-fd 4"
      )
        throw new Error("Expected the managed Browser bridge");
      target = [
        ...args.slice(0, 3),
        process.execPath,
        fixture,
        "bridge",
        process.cwd(),
      ];
    }
    return spawn(
      "python3",
      [
        fileURLToPath(new URL("./guest-task-helper.py", import.meta.url)),
        "normal",
        process.cwd(),
        ...target,
      ],
      childOptions,
    );
  };
  childProcess.spawnSync = (program, args, options) => {
    if (program !== "agent-browser") return spawnSync(program, args, options);
    return spawnSync(
      process.execPath,
      [
        "-e",
        'const fs = require("node:fs"); const endpoint = process.argv.at(-1); fs.writeFileSync("endpoint", endpoint); const {driverExit} = JSON.parse(fs.readFileSync("boundaries.json", "utf8")); if (driverExit) process.exit(driverExit); const port = Number(new URL(endpoint).port); require("node:net").createConnection({host:"127.0.0.1", port}, function(){ this.destroy(); });',
        "--",
        ...args,
      ],
      { ...options, env: { ...process.env, NODE_OPTIONS: "" } },
    );
  };
  syncBuiltinESMExports();
  // The production CLI must make no legacy HTTP acquisition in this fixture.
  setupServer().listen({ onUnhandledRequest: "error" });
}

switch (process.argv[2]) {
  case "rpc":
    serveRpc();
    break;
  case "bridge":
    serveBridge();
    break;
  default:
    installBoundaries();
}
