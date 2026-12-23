import type { Readable } from "node:stream";
import { number, strictObject } from "zod";

import { launchGuestTask } from "../../lib/guest-task";

const STARTUP_TIMEOUT_MS = 30_000;
const MAX_READY_BYTES = 256;
const readySchema = strictObject({ port: number().int().min(1).max(65_535) });

async function readPort(pipe: Readable): Promise<number> {
  const timer = setTimeout(() => {
    pipe.destroy(new Error("Browser bridge startup timed out"));
  }, STARTUP_TIMEOUT_MS);
  try {
    const chunks: Buffer[] = [];
    let size = 0;
    for await (const chunk of pipe as AsyncIterable<unknown>) {
      if (!Buffer.isBuffer(chunk)) throw new Error("Invalid readiness report");
      size += chunk.length;
      if (size > MAX_READY_BYTES) throw new Error("Oversized readiness report");
      chunks.push(chunk);
    }
    const record = Buffer.concat(chunks, size);
    if (size === 0 || record.indexOf(10) !== size - 1) {
      throw new Error("Missing complete readiness report");
    }
    const raw: unknown = JSON.parse(record.toString("utf8"));
    return readySchema.parse(raw).port;
  } finally {
    clearTimeout(timer);
    pipe.destroy();
  }
}

export async function launchBrowserBridge(chrome?: {
  connectionId: string;
  profileId: string;
  tab: string;
  key: string;
  title?: string;
}) {
  const entry = process.argv[1];
  if (chrome && !entry) throw new Error("CLI entry point missing");
  const task = await launchGuestTask(
    chrome ? process.execPath : "/usr/local/bin/runner-rpc-client",
    chrome && entry
      ? [
          entry,
          "browser",
          "__chrome",
          chrome.connectionId,
          chrome.profileId,
          chrome.tab,
          chrome.key,
          ...(chrome.title ? ["--title=" + chrome.title] : []),
        ]
      : ["browser-bridge", "--ready-fd", "4"],
    {
      stdin: "ignore",
      stdout: "ignore",
      stderr: "ignore",
      env: process.env,
      readyPipe: true,
    },
  );
  try {
    if (!task.ready) throw new Error("Missing Browser bridge readiness pipe");
    const port = await readPort(task.ready);
    return {
      endpoint:
        `ws://127.0.0.1:${port}/devtools/browser` +
        (chrome ? "/" + chrome.key : ""),
      detach: task.detach,
      stop: task.stop,
    };
  } catch {
    await task.stop();
    throw new Error(
      chrome
        ? "Could not attach Chrome. Check Desktop, Control, profile and tab availability. Update older Chrome extensions before using agent-browser."
        : "Could not start the managed Browser bridge",
    );
  }
}
