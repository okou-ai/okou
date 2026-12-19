import { loopbackProofSchema } from "@okouai/api-contracts/validators/computer-use";
import type { NodeTunnelV3ConnectResponse } from "@okouai/api-contracts/contracts/node-tunnel";
import { boolean, number, object, string, uuid } from "zod";
import { NodeTunnelError, type NativeTunnelLink } from "../session";
import { ByteStreamChannel } from "./mux";

// Chromium's WebSocketStream applies backpressure in both directions. Browsers
// without it stay on WASM rather than buffering an unbounded WebSocket queue.
interface Socket {
  opened: Promise<{
    readable: ReadableStream<string | ArrayBuffer | Uint8Array>;
    writable: WritableStream<string | Uint8Array>;
  }>;
  closed: Promise<unknown>;
  close(): void;
}
declare const WebSocketStream: new (
  url: string,
  options: { signal: AbortSignal },
) => Socket;

const ADDRESS = "ws://127.0.0.1:18443/v3";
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
const CHUNK = 64 * 1024;

function socket(signal: AbortSignal) {
  const deadline = AbortSignal.any([signal, AbortSignal.timeout(20_000)]);
  const ws = new WebSocketStream(ADDRESS, {
    signal: AbortSignal.any([signal, AbortSignal.timeout(3000)]),
  });
  const closed = ws.closed.then(
    () => {
      return "Bridge closed";
    },
    () => {
      return "Bridge disconnected";
    },
  );
  const close = () => {
    return ws.close();
  };
  const ready = () => {
    return deadline.removeEventListener("abort", close);
  };
  deadline.addEventListener("abort", close, { once: true });
  void closed.then(ready);
  const opened = ws.opened.then(({ readable, writable }) => {
    const reader = readable.getReader();
    const writer = writable.getWriter();
    return {
      reader,
      writer,
      async exchange(message: unknown): Promise<unknown> {
        await writer.write(JSON.stringify(message));
        const { value } = await reader.read();
        if (typeof value !== "string")
          throw new Error("Invalid local bridge response");
        return JSON.parse(value);
      },
    };
  });
  return { opened, close, closed, ready };
}

let unavailable = false;

/** Probe only on the first dial, never on renewal. No credentials cross the
 * socket until connectV3 authenticates the signature over our fresh challenge. */
export async function probeLoopback(signal: AbortSignal) {
  if (
    unavailable ||
    typeof WebSocketStream === "undefined" ||
    location.origin !== "https://app.okou.ai"
  )
    return;
  signal.throwIfAborted();
  const control = socket(signal);
  const io = await control.opened.catch(() => {
    signal.throwIfAborted();
    unavailable = true;
    return undefined;
  });
  if (!io) return;
  const challenge = crypto.randomUUID();
  try {
    const proof = loopbackProofSchema.parse(await io.exchange({ challenge }));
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
      }: NodeTunnelV3ConnectResponse): Promise<NativeTunnelLink> {
        if (bridgeNonce !== proof.nonce)
          throw new NodeTunnelError(
            "unauthorized",
            "Local node was not verified",
          );
        const ready = sessionSchema.parse(
          await io.exchange({
            ticket,
            nodeId: target.nodeId,
            relayToken: target.relayToken,
          }),
        );
        control.ready();
        transferred = true;
        return localLink(control, io, ready);
      },
    };
  } catch (error) {
    control.close();
    throw error;
  }
}

type LocalSocket = ReturnType<typeof socket>;

function localLink(
  control: LocalSocket,
  io: Awaited<LocalSocket["opened"]>,
  ready: ReturnType<typeof sessionSchema.parse>,
): NativeTunnelLink {
  const { session, key } = ready;
  let sample = ready.network;
  let sampling = false;
  const lifetime = new AbortController();
  void control.closed.then(() => {
    return lifetime.abort();
  });
  let streams = 0;
  return {
    closed: control.closed,
    // Return the latest complete sample and refresh only while the UI asks.
    networkStats() {
      if (!sampling && !lifetime.signal.aborted) {
        sampling = true;
        void io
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
      const ws = socket(lifetime.signal);
      streams++;
      void ws.closed.then(() => {
        streams--;
      });
      try {
        const data = await ws.opened;
        const ack = streamSchema.parse(await data.exchange({ session }));
        if (ack.key !== key)
          throw new NodeTunnelError("unauthorized", "Local listener changed");
        ws.ready();
        lifetime.signal.addEventListener("abort", ws.close, {
          once: true,
        });
        void ws.closed.then(() => {
          return lifetime.signal.removeEventListener("abort", ws.close);
        });
        const abort = () => {
          void io.writer.write(JSON.stringify(ack.id)).catch(control.close);
          ws.close();
        };
        return channel(ws, data, abort);
      } catch (error) {
        ws.close();
        throw error;
      }
    },
  };
}

function channel(
  ws: LocalSocket,
  data: Awaited<LocalSocket["opened"]>,
  abort: () => void,
) {
  return new ByteStreamChannel({
    abort,
    onClose(callback) {
      void ws.closed.then(callback);
    },
    readable: new ReadableStream({
      async pull(controller) {
        const { value } = await data.reader.read();
        if (value === undefined || typeof value === "string")
          throw new Error("Missing local stream FIN");
        if (!value.byteLength) controller.close();
        else
          controller.enqueue(
            value instanceof Uint8Array ? value : new Uint8Array(value),
          );
      },
      cancel: abort,
    }),
    writable: new WritableStream({
      async write(bytes) {
        for (let i = 0; i < bytes.length; i += CHUNK)
          await data.writer.write(bytes.subarray(i, i + CHUNK));
      },
      close() {
        return data.writer.write(new Uint8Array());
      },
      abort,
    }),
  });
}
