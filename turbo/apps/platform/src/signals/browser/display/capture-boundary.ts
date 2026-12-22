import type { CdpClient } from "../cdp/client.ts";
import { CdpFault, isRecord } from "../cdp/errors.ts";
import { releaseRuntimeObjects } from "../cdp/runtime-objects.ts";
import { positive } from "./geometry.ts";

/** Confirm an elapsed native clock boundary before a serialized capture start. */
export async function captureBoundary(
  client: CdpClient,
  sessionId: string,
  current: () => boolean,
  signal: AbortSignal,
): Promise<number | null> {
  signal.throwIfAborted();
  if (!current()) {
    return null;
  }
  const readFrame = async () => {
    const tree = await client.request(
      "Page.getFrameTree",
      undefined,
      sessionId,
      undefined,
      signal,
    );
    return tree.frameTree.frame;
  };
  const frame = await readFrame();
  const [attempt] = await Promise.allSettled([
    readClock(client, sessionId, frame.id, current, signal),
  ]);
  if (attempt.status === "fulfilled") {
    return attempt.value;
  }
  signal.throwIfAborted();
  if (!current()) {
    return null;
  }
  const error: unknown = attempt.reason;
  if (
    !(error instanceof CdpFault) ||
    error.kind !== "protocol" ||
    error.request?.method !== "Runtime.evaluate" ||
    error.code !== -32_000
  ) {
    throw error;
  }

  // A reload can replace the isolated world while retaining the main frame ID.
  // Retry only the clock read, once, with proof of a different document.
  const next = await readFrame();
  if (!current()) {
    return null;
  }
  if (
    next.id === frame.id &&
    (!frame.loaderId || !next.loaderId || next.loaderId === frame.loaderId)
  ) {
    throw error;
  }
  return readClock(client, sessionId, next.id, current, signal);
}

async function readClock(
  client: CdpClient,
  sessionId: string,
  frameId: string,
  current: () => boolean,
  signal: AbortSignal,
): Promise<number | null> {
  if (!current()) {
    return null;
  }
  const world = await client.request(
    "Page.createIsolatedWorld",
    {
      frameId,
      worldName: "okou-browser-display",
    },
    sessionId,
    undefined,
    signal,
  );
  if (!current()) {
    return null;
  }
  const release = (result: unknown) => {
    return releaseRuntimeObjects(client, sessionId, result);
  };
  const clock = await client.request(
    "Runtime.evaluate",
    {
      expression: `new Promise((resolve) => {
          const fence = Date.now() + 1;
          setTimeout(() => resolve({ fence, now: Date.now() }), 1);
        })`,
      contextId: world.executionContextId,
      awaitPromise: true,
      returnByValue: true,
    },
    sessionId,
    { late: release, phase: "capture-clock" },
    signal,
  );
  release(clock);
  if (!current()) {
    return null;
  }
  const value: unknown = clock.result.value;
  if (
    clock.exceptionDetails ||
    !isRecord(value) ||
    !Number.isSafeInteger(value.fence) ||
    !positive(value.fence) ||
    !Number.isSafeInteger(value.now) ||
    !positive(value.now) ||
    value.now < value.fence
  ) {
    throw new CdpFault(
      "display",
      "A fresh browser image could not be confirmed. Try synchronizing again.",
    );
  }
  return value.fence / 1000;
}
