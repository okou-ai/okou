import { loopbackProofSchema } from "@okouai/api-contracts/validators/computer-use";
import type { TunnelV3DialGrant } from "./client";
import { boolean, number, object, string, uuid } from "zod";
import { NodeTunnelError, type NativeTunnelLink } from "../session";
import { ByteStreamChannel } from "./mux";

const networkSchema = object({
  direct: boolean(),
  rttMs: number().nullable(),
  homeRelay: string().nullable(),
  pathRelay: string().nullable(),
});
const sessionSchema = object({
  session: uuid(),
  key: uuid(),
  network: networkSchema,
});
const streamSchema = object({ id: uuid(), key: uuid() });

// The windowed endpoint lets older listeners decline before authentication.
// A separate control socket carries credits and resets even during a stalled upload.
const ADDRESS = "ws://127.0.0.1:18443/v3/window";
const WINDOW = 16;
const CHUNK = 64 * 1024;
const MAX_BUFFERED = WINDOW * CHUNK;

function validFrame(data: unknown): data is string | ArrayBuffer {
  if (typeof data === "string") return data.length <= CHUNK;
  return data instanceof ArrayBuffer && data.byteLength <= CHUNK;
}

async function socket(signal: AbortSignal) {
  signal.throwIfAborted();
  const ws = new WebSocket(ADDRESS);
  ws.binaryType = "arraybuffer";
  const deadline = AbortSignal.any([signal, AbortSignal.timeout(20_000)]);
  const opening = AbortSignal.timeout(3000);
  const ready = () => {
    return deadline.removeEventListener("abort", close);
  };
  const done = new AbortController();
  let disconnected = false;
  function onClose(callback: () => void) {
    if (done.signal.aborted) callback();
    else done.signal.addEventListener("abort", callback, { once: true });
  }
  function close() {
    if (done.signal.aborted) return;
    ready();
    opening.removeEventListener("abort", close);
    done.abort();
    ws.close();
  }
  opening.addEventListener("abort", close, { once: true });
  deadline.addEventListener("abort", close, { once: true });
  function disconnect() {
    disconnected = true;
    close();
  }
  ws.onclose = (event) => {
    if (event.wasClean) close();
    else disconnect();
  };
  ws.onerror = disconnect;
  const closed = new Promise<string>((resolve) => {
    onClose(() => {
      resolve(disconnected ? "Bridge disconnected" : "Bridge closed");
    });
  });
  const reader = new ReadableStream<string | ArrayBuffer>(
    {
      start(controller) {
        onClose(() => {
          controller.close();
        });
        ws.onmessage = ({ data }: MessageEvent<unknown>) => {
          if (done.signal.aborted) return;
          if (!controller.desiredSize || !validFrame(data)) {
            disconnect();
            return;
          }
          controller.enqueue(data);
        };
      },
    },
    { highWaterMark: WINDOW + 1 },
  ).getReader();
  await new Promise<void>((resolve, reject) => {
    const failed = () => {
      return reject(new Error("Local bridge unavailable"));
    };
    done.signal.addEventListener("abort", failed, { once: true });
    ws.onopen = () => {
      done.signal.removeEventListener("abort", failed);
      opening.removeEventListener("abort", close);
      resolve();
    };
  });
  function command(value: unknown) {
    if (done.signal.aborted) return;
    const text = JSON.stringify(value);
    if (
      text.length > CHUNK ||
      ws.readyState !== WebSocket.OPEN ||
      ws.bufferedAmount > MAX_BUFFERED - CHUNK
    ) {
      disconnect();
      return;
    }
    ws.send(text);
  }
  return {
    reader,
    close,
    closed,
    ready,
    onClose,
    get disconnected() {
      return disconnected;
    },
    command,
    async exchange(message: unknown): Promise<unknown> {
      command(message);
      const { value } = await reader.read();
      if (typeof value !== "string")
        throw new Error("Invalid local bridge response");
      return JSON.parse(value);
    },
    async write(bytes: Uint8Array) {
      // Standard WebSocket has no drain event. Poll only under backpressure.
      while (ws.bufferedAmount + bytes.byteLength > MAX_BUFFERED) {
        done.signal.throwIfAborted();
        await new Promise((resolve) => {
          return setTimeout(resolve, 4);
        });
      }
      done.signal.throwIfAborted();
      if (ws.readyState !== WebSocket.OPEN) throw new Error("Bridge closed");
      ws.send(
        bytes.buffer instanceof ArrayBuffer
          ? new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength)
          : bytes.slice(),
      );
    },
  };
}

let unavailable = false;

/** Probe only on the first dial, never on renewal. No credentials cross the
 * socket until connectV3 authenticates the signature over our fresh challenge. */
export async function probeLoopback(signal: AbortSignal) {
  if (
    unavailable ||
    typeof WebSocket === "undefined" ||
    globalThis.location?.origin !== "https://app.okou.ai"
  )
    return;
  signal.throwIfAborted();
  const control = await socket(signal).catch(() => {
    signal.throwIfAborted();
    unavailable = true;
    return undefined;
  });
  if (!control) return;
  const challenge = crypto.randomUUID();
  try {
    const proof = loopbackProofSchema.parse(
      await control.exchange({ challenge }),
    );
    let transferred = false;
    return {
      proof: { ...proof, challenge },
      [Symbol.dispose]() {
        if (!transferred) control.close();
      },
      async dial({
        ticket,
        target,
        bridgeNonce,
      }: TunnelV3DialGrant): Promise<NativeTunnelLink> {
        if (bridgeNonce !== proof.nonce)
          throw new NodeTunnelError(
            "unauthorized",
            "Local node was not verified",
          );
        const ready = sessionSchema.parse(
          await control.exchange({
            ticket,
            nodeId: target.nodeId,
            relayToken: target.relayToken,
          }),
        );
        control.ready();
        transferred = true;
        return localLink(control, ready);
      },
    };
  } catch (error) {
    control.close();
    throw error;
  }
}

type LocalSocket = Awaited<ReturnType<typeof socket>>;

function localLink(
  control: LocalSocket,
  ready: ReturnType<typeof sessionSchema.parse>,
): NativeTunnelLink {
  const { session, key } = ready;
  let sample = ready.network;
  let sampling = false;
  const lifetime = new AbortController();
  control.onClose(() => {
    return lifetime.abort();
  });
  let streams = 0;
  return {
    closed: control.closed,
    // Return the latest complete sample and refresh only while the UI asks.
    networkStats() {
      if (!sampling && !lifetime.signal.aborted) {
        sampling = true;
        void control
          .exchange("stats")
          .then((value) => {
            sample = networkSchema.parse(value);
            sampling = false;
          })
          .catch(control.close);
      }
      return {
        direct: sample.direct,
        rttMs: sample.rttMs ?? undefined,
        homeRelay: sample.homeRelay ?? undefined,
        pathRelay: sample.pathRelay ?? undefined,
      };
    },
    close() {
      lifetime.abort();
      control.close();
    },
    get streamCount() {
      return streams;
    },
    async open() {
      lifetime.signal.throwIfAborted();
      streams++;
      const ws = await socket(lifetime.signal).catch((error: unknown) => {
        streams--;
        throw error;
      });
      ws.onClose(() => {
        streams--;
        lifetime.signal.removeEventListener("abort", ws.close);
      });
      try {
        const ack = streamSchema.parse(await ws.exchange({ session }));
        if (ack.key !== key)
          throw new NodeTunnelError("unauthorized", "Local listener changed");
        lifetime.signal.throwIfAborted();
        ws.ready();
        lifetime.signal.addEventListener("abort", ws.close, {
          once: true,
        });
        return channel(ws, control, ack.id);
      } catch (error) {
        ws.close();
        throw error;
      }
    },
  };
}

function channel(ws: LocalSocket, control: LocalSocket, id: string) {
  let consumed = 0;
  let cancelled = false;
  function abort() {
    if (cancelled) return;
    cancelled = true;
    control.command(id);
    ws.close();
  }
  ws.onClose(() => {
    if (ws.disconnected) abort();
  });
  return new ByteStreamChannel({
    abort,
    onClose: ws.onClose,
    readable: new ReadableStream({
      async pull(controller) {
        const { value } = await ws.reader.read();
        if (value === undefined || typeof value === "string")
          throw new Error("Missing local stream FIN");
        if (!value.byteLength) {
          controller.close();
          return;
        }
        controller.enqueue(new Uint8Array(value));
        if (++consumed === WINDOW / 2) {
          consumed = 0;
          control.command(`ack:${id}`);
        }
      },
      cancel: abort,
    }),
    writable: new WritableStream({
      async write(bytes) {
        for (let i = 0; i < bytes.length; i += CHUNK)
          await ws.write(bytes.subarray(i, i + CHUNK));
      },
      close() {
        return ws.write(new Uint8Array());
      },
      abort,
    }),
  });
}
