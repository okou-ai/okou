import { createConnection } from "node:net";
import {
  ensureRemoteDaemon,
  type DaemonAgentEvent,
  type DaemonRequest,
} from "./daemon";

export interface RemoteAgentOptions {
  readonly deviceId: string;
  readonly service: "control" | "shared-control";
  readonly args: readonly string[];
  readonly socketPath?: string;
}

export interface RemoteAgentOutcome {
  readonly exitCode: number;
}

function normalizeExitCode(code: number | null): number {
  if (code === null) return 1;
  return code <= 255 ? code : 1;
}

/** Forwards `okou remote agent` directly to `herdr-core` on the target device. */
export async function runRemoteAgent(
  options: RemoteAgentOptions,
): Promise<RemoteAgentOutcome> {
  const sockPath =
    options.socketPath ??
    (await ensureRemoteDaemon(options.deviceId, options.service));

  return new Promise<RemoteAgentOutcome>((resolve, reject) => {
    const socket = createConnection({ path: sockPath, allowHalfOpen: true });
    let lineBuf = "";
    let settled = false;
    let piped = false;

    const cleanup = () => {
      process.off("SIGINT", stop);
      process.off("SIGTERM", stop);
      if (piped) {
        process.stdin.unpipe(socket);
        process.stdin.pause();
        piped = false;
      }
    };

    const finish = (outcome: RemoteAgentOutcome) => {
      if (settled) return;
      settled = true;
      cleanup();
      socket.destroy();
      resolve(outcome);
    };

    const fail = (error: Error) => {
      if (settled) return;
      settled = true;
      cleanup();
      socket.destroy();
      reject(error);
    };

    const stop = () => {
      fail(new Error("Interrupted"));
    };

    process.once("SIGINT", stop);
    process.once("SIGTERM", stop);

    socket.once("connect", () => {
      const req: DaemonRequest = {
        type: "agent",
        service: options.service,
        args: options.args,
      };
      socket.write(`${JSON.stringify(req)}\n`);
      if (process.stdin.isTTY) {
        socket.end();
      } else {
        piped = true;
        process.stdin.pipe(socket);
      }
    });

    socket.on("data", (chunk: Buffer) => {
      if (settled) return;
      lineBuf += chunk.toString("utf8");
      let newline = lineBuf.indexOf("\n");
      while (newline !== -1 && !settled) {
        const line = lineBuf.slice(0, newline).trim();
        lineBuf = lineBuf.slice(newline + 1);
        newline = lineBuf.indexOf("\n");
        if (!line) continue;
        const event = JSON.parse(line) as DaemonAgentEvent;
        if (event.type === "data") {
          const bytes = Buffer.from(event.base64, "base64");
          if (event.stream === "stdout") {
            process.stdout.write(bytes);
          } else {
            process.stderr.write(bytes);
          }
        } else if (event.type === "exited") {
          finish({ exitCode: normalizeExitCode(event.code) });
        } else if (event.type === "error") {
          fail(new Error(event.message));
        }
      }
    });

    socket.once("error", (error) => {
      fail(error);
    });

    socket.once("end", () => {
      if (!settled) {
        fail(new Error("Remote agent daemon disconnected before completion."));
      }
    });
  });
}
