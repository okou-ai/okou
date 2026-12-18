import { spawn } from "node:child_process";
import { chmodSync, writeFileSync } from "node:fs";
import { createConnection } from "node:net";
import { join } from "node:path";
import { pipeline } from "node:stream/promises";
import { ensureRemoteDaemon, type DaemonRequest } from "./daemon";
import { connectionDir, ensurePrivateDir } from "./paths";

export type RemoteTransferDirection = "upload" | "download";

const RSH_SOCK_ENV = "OKOU_REMOTE_RSYNC_SOCK";
const RSH_LITERAL_PATH_ENV = "OKOU_REMOTE_LITERAL_PATH";
const RSH_REASON_ENV = "OKOU_REMOTE_RSYNC_REASON";

function shellQuote(value: string): string {
  return `'${value.replaceAll("'", "'\\''")}'`;
}

function writeRshShim(connectionId: string): string {
  const dir = connectionDir(connectionId);
  ensurePrivateDir(dir);
  const shimPath = join(dir, "rsh.sh");
  const entry = process.argv[1];
  if (!entry) {
    throw new Error("Cannot locate okou CLI entrypoint for rsync transport");
  }
  const script = [
    "#!/bin/sh",
    `exec ${shellQuote(process.execPath)} ${shellQuote(entry)} remote __rsh -- "$@"`,
    "",
  ].join("\n");
  writeFileSync(shimPath, script, { mode: 0o700 });
  chmodSync(shimPath, 0o700);
  return shimPath;
}

export interface RemoteRsyncOptions {
  readonly connectionId: string;
  readonly v3?: boolean;
  readonly service?: "control" | "shared-control";
  readonly direction: RemoteTransferDirection;
  readonly sourcePath: string;
  readonly destinationPath: string;
  readonly reason?: string;
}

/**
 * Transfers a file or directory over the connection's shared `okou pipe`
 * using `rsync --rsh`, without opening any loopback TCP port on the host.
 */
export async function runDesktopRemoteRsync(
  options: RemoteRsyncOptions,
): Promise<void> {
  const sockPath = await ensureRemoteDaemon(
    options.connectionId,
    options.service,
    options.v3,
  );
  const rshProgram = writeRshShim(options.connectionId);

  const remotePath =
    options.direction === "upload"
      ? options.destinationPath
      : options.sourcePath;
  const rsyncArgs = [
    "-rlt",
    "--no-secluded-args",
    "-e",
    rshProgram,
    options.direction === "upload"
      ? options.sourcePath
      : `okou-remote:${remotePath}`,
    options.direction === "upload"
      ? `okou-remote:${remotePath}`
      : options.destinationPath,
  ];

  await new Promise<void>((resolve, reject) => {
    const child = spawn("rsync", rsyncArgs, {
      stdio: ["ignore", "pipe", "pipe"],
      env: {
        ...process.env,
        [RSH_SOCK_ENV]: sockPath,
        [RSH_LITERAL_PATH_ENV]: remotePath,
        ...(options.reason ? { [RSH_REASON_ENV]: options.reason } : {}),
      },
    });
    let stderr = "";
    child.stderr.on("data", (chunk: Buffer) => {
      stderr += chunk.toString("utf8");
    });
    child.stdout.on("data", (chunk: Buffer) => {
      process.stdout.write(chunk);
    });
    child.once("error", (error) => {
      reject(new Error(`Failed to run local rsync: ${error.message}`));
    });
    child.once("exit", (code, signal) => {
      if (code === 0) {
        resolve();
        return;
      }
      const detail = stderr.trim();
      reject(
        new Error(
          detail ||
            `rsync ${options.direction} failed (code=${code ?? "null"}, signal=${signal ?? "none"})`,
        ),
      );
    });
  });
}

/**
 * Stdio bridge invoked by local `rsync -e` via `okou remote __rsh`.
 * Receives `<host> rsync --server ... <escaped-path>` from rsync, swaps in the
 * exact literal remote path, and bridges raw stdio over the daemon's Unix socket.
 */
export async function runRemoteRshBridge(
  rshArgs: readonly string[],
): Promise<number> {
  const sockPath = process.env[RSH_SOCK_ENV];
  const literalPath = process.env[RSH_LITERAL_PATH_ENV];
  if (!sockPath || !literalPath) {
    console.error("okou remote __rsh: missing rsync transport environment");
    return 1;
  }
  // rshArgs: [host, "rsync", "--server", ...]
  const serverIndex = rshArgs.indexOf("--server");
  if (serverIndex === -1) {
    console.error("okou remote __rsh: expected --server in rsync arguments");
    return 1;
  }
  const serverArgs = rshArgs.slice(serverIndex);
  if (serverArgs.length === 0) {
    console.error("okou remote __rsh: empty rsync server arguments");
    return 1;
  }
  serverArgs[serverArgs.length - 1] = literalPath;

  return new Promise<number>((resolve) => {
    const socket = createConnection({ path: sockPath, allowHalfOpen: true });
    let headerBuf = Buffer.alloc(0);
    let handshakeDone = false;

    const fail = (message: string) => {
      console.error(`okou remote __rsh: ${message}`);
      socket.destroy();
      resolve(1);
    };

    socket.once("connect", () => {
      const reason = process.env[RSH_REASON_ENV]?.trim();
      const req: DaemonRequest = {
        type: "rsync",
        args: serverArgs,
        ...(reason ? { reason } : {}),
      };
      socket.write(`${JSON.stringify(req)}\n`);
    });

    const onHandshakeData = (chunk: Buffer) => {
      headerBuf = Buffer.concat([headerBuf, chunk]);
      const newline = headerBuf.indexOf(0x0a);
      if (newline === -1) {
        if (headerBuf.byteLength > 64 * 1024) {
          fail("Daemon handshake header too large");
        }
        return;
      }
      socket.off("data", onHandshakeData);
      const headerLine = headerBuf.subarray(0, newline).toString("utf8").trim();
      const rest = headerBuf.subarray(newline + 1);
      let response: { ok?: boolean; error?: string };
      try {
        response = JSON.parse(headerLine) as { ok?: boolean; error?: string };
      } catch {
        fail("Malformed daemon handshake response");
        return;
      }
      if (!response.ok) {
        fail(response.error ?? "Remote rsync stream rejected");
        return;
      }
      handshakeDone = true;
      // The first rsync bytes can arrive in the same read as the handshake.
      // Put them back so the whole download observes stdout backpressure.
      socket.pause();
      if (rest.byteLength) socket.unshift(rest);
      process.stdin.pipe(socket);
      void pipeline(socket, process.stdout, { end: false }).then(
        () => {
          process.stdin.unpipe(socket);
          socket.end();
          resolve(0);
        },
        () => {
          socket.destroy();
          resolve(1);
        },
      );
    };

    socket.on("data", onHandshakeData);

    socket.once("error", (error) => {
      if (!handshakeDone) fail(error.message);
    });
    socket.once("end", () => {
      if (!handshakeDone) fail("Daemon closed before handshake completed");
    });
  });
}
