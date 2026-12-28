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
): Promise<number | CdpFault | null> {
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
  signal.throwIfAborted();
  const clock = await readClock(client, sessionId, frame.id, current, signal);
  signal.throwIfAborted();
  if (!(clock instanceof CdpFault) || clock.code !== -32_000) {
    return clock;
  }
  // Only the clock request can renew its isolated world. Re-read the main
  // frame and require a new document before a single retry.
  const next = await readFrame();
  signal.throwIfAborted();
  if (!current()) {
    return null;
  }
  if (
    next.id === frame.id &&
    (!frame.loaderId || !next.loaderId || next.loaderId === frame.loaderId)
  ) {
    return clock;
  }
  return readClock(client, sessionId, next.id, current, signal);
}

async function readClock(
  client: CdpClient,
  sessionId: string,
  frameId: string,
  current: () => boolean,
  signal: AbortSignal,
): Promise<number | CdpFault | null> {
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
  const clock = await client.exchange(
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
  if (clock instanceof CdpFault) {
    return current() ? clock : null;
  }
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
