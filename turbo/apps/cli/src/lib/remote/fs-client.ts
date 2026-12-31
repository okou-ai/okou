import { spawn } from "node:child_process";
import { once } from "node:events";
import { ensureRemoteDaemon } from "./daemon";
import type { RemoteTransferDirection } from "./rsync-client";

/** Keep local paths and file I/O in the initiating process, outside the persistent daemon. */
export async function runFileTransfer(
  options: ({ readonly deviceId: string } | { readonly threadId: string }) & {
    readonly direction: RemoteTransferDirection;
    readonly local: string;
    readonly remote: string;
    readonly reason: string;
    readonly stats?: boolean;
  },
): Promise<void> {
  const socket = await ("threadId" in options
    ? ensureRemoteDaemon(options.threadId, "thread-fs")
    : ensureRemoteDaemon(options.deviceId, "fs"));
  const child = spawn(
    process.env.OKOU_NODE_BIN ?? "okou-node",
    [
      "__fs",
      ...(options.stats ? ["--stats"] : []),
      "--",
      socket,
      options.direction,
      options.local,
      options.remote,
      options.reason,
    ],
    { stdio: ["ignore", "inherit", "inherit"] },
  );
  const cancel = () => {
    child.kill("SIGTERM");
  };
  process.once("SIGINT", cancel);
  process.once("SIGTERM", cancel);
  try {
    const [code, signal] = await once(child, "close");
    if (code !== 0) {
      throw new Error(
        `okou-node file transfer failed (${String(code ?? signal)}). Check helper and device support for tree transfers.`,
      );
    }
  } finally {
    process.off("SIGINT", cancel);
    process.off("SIGTERM", cancel);
  }
}
