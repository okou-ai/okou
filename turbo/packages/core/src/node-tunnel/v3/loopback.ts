import { loopbackProofSchema } from "@okouai/api-contracts/validators/computer-use";
import type { TunnelV3DialGrant } from "./client";
import { boolean, number, object, string, uuid } from "zod";
import {
  LocalStreamClosedError,
  NodeTunnelError,
  type NativeTunnelLink,
} from "../session";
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
// Reuse the dial socket for credits and resets, even during a stalled upload.
const ADDRESS = "ws://127.0.0.1:18443/v3/window";
const WINDOW = 16;
const CHUNK = 64 * 1024;
const MAX_BUFFERED = WINDOW * CHUNK;

// The local listener controls CloseEvent.reason. Only these protocol codes
// may reach the caller or its error reports.
const dialFailures = new Set([
  "invalid_dial",
  "ticket_invalid",
  "ticket_expired",
  "wrong_audience",
  "bridge_grant_missing",
  "nonce_mismatch",
  "wrong_service",
  "host_changed",
  "invalid_target",
  "invalid_routes",
  "endpoint_setup_failed",
  "authorization_timeout",
  "connect_start",
  "handshake_failed",
  "connection_failed",
  "dial_timeout",
  "access_revoked",
  "shutdown",
]);

export class LocalBridgeResponseError extends NodeTunnelError {
  override name = "LocalBridgeResponseError";
}

const interruptions = {
  bridge: new Set(["connection_closed", "session_ended"]),
  stream: new Set(["connection_closed", "stream_reset", "forward_failed"]),
};

const services = new Set([
  "svc:control",
  "svc:resources",
  "svc:terminal",
  "svc:screen",
  "svc:chrome-profiles",
  "svc:meta",
  "svc:fs",
]);

function validFrame(data: unknown): data is string | ArrayBuffer {
  if (typeof data === "string") return data.length <= CHUNK;
  return data instanceof ArrayBuffer && data.byteLength <= CHUNK;
}

async function socket(signal: AbortSignal, role: "bridge" | "stream") {
  signal.throwIfAborted();
  const ws = new WebSocket(ADDRESS);
  ws.binaryType = "arraybuffer";
  const deadline = AbortSignal.any([signal, AbortSignal.timeout(20_000)]);
  const opening = AbortSignal.timeout(3000);
  function ready() {
    deadline.removeEventListener("abort", close);
  }
  const done = new AbortController();
  const { signal: closed } = done;
  function onClose(callback: () => void) {
    if (closed.aborted) callback();
    else closed.addEventListener("abort", callback, { once: true });
  }
  function close() {
    if (closed.aborted) return;
    ready();
    opening.removeEventListener("abort", close);
    done.abort();
    ws.close();
  }
  opening.addEventListener("abort", close, { once: true });
  deadline.addEventListener("abort", close, { once: true });
  let disconnected = false;
  function disconnect() {
    if (closed.aborted) return;
    disconnected = true;
    close();
  }
  let dialFailure: string | undefined;
  let interruption: string | undefined;
  ws.onclose = (event) => {
    if (closed.aborted) return;
    if (event.code === 4000 && dialFailures.has(event.reason)) {
      dialFailure = event.reason;
    }
    if (event.code === 4001 && interruptions[role].has(event.reason)) {
      interruption = event.reason;
    }
    if (event.wasClean) close();
    else disconnect();
  };
  ws.onerror = disconnect;
  const reader = new ReadableStream<string | ArrayBuffer>(
    {
      start(controller) {
        onClose(() => {
          controller.close();
        });
        ws.onmessage = ({ data }: MessageEvent<unknown>) => {
          if (closed.aborted) return;
          if (!controller.desiredSize || !validFrame(data)) {
            interruption = `${role}_frame_rejected`;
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
      reject(new Error("Local bridge unavailable"));
    };
    closed.addEventListener("abort", failed, { once: true });
    ws.onopen = () => {
      closed.removeEventListener("abort", failed);
      opening.removeEventListener("abort", close);
      resolve();
    };
  });
  function command(value: unknown) {
    // The peer can start closing while the API grant is pending. Let its
    // close event deliver the reason before ending the exchange.
    if (closed.aborted || ws.readyState !== WebSocket.OPEN) return;
    const text = JSON.stringify(value);
    if (text.length > CHUNK || ws.bufferedAmount > MAX_BUFFERED - CHUNK) {
      interruption = `${role}_frame_rejected`;
      disconnect();
      return;
    }
    ws.send(text);
  }
  return {
    reader,
    close,
    disconnect,
    closed,
    ready,
    onClose,
    get disconnected() {
      return disconnected;
    },
    get interruption() {
      return (
        interruption ?? `${role}_${disconnected ? "disconnected" : "closed"}`
      );
    },
    command,
    async exchange(message: object | "stats"): Promise<unknown> {
      command(message);
      const { done, value } = await reader.read();
      if (done) {
        signal.throwIfAborted();
        if (dialFailure && message !== "stats" && "ticket" in message) {
          throw new LocalBridgeResponseError(
            dialFailure,
            `Local bridge dial failed (${dialFailure})`,
          );
        }
        if (deadline.aborted) {
          throw new LocalBridgeResponseError(
            "timeout",
            "Local bridge handshake timed out",
          );
        }
        throw new LocalBridgeResponseError(
          "internal",
          "Local bridge closed before replying",
        );
      }
      if (typeof value !== "string") {
        disconnect();
        throw new LocalBridgeResponseError(
          "protocol_error",
          "Local bridge sent a binary reply",
        );
      }
      return JSON.parse(value);
    },
    async write(bytes: Uint8Array) {
      // Standard WebSocket has no drain event. Poll only under backpressure.
      while (ws.bufferedAmount + bytes.byteLength > MAX_BUFFERED) {
        closed.throwIfAborted();
        await new Promise((resolve) => {
          return setTimeout(resolve, 4);
        });
      }
      closed.throwIfAborted();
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
  const control = await socket(signal, "bridge").catch(() => {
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

interface LocalSession {
  readonly control: LocalSocket;
  readonly lifetime: AbortSignal;
  abortCause: string;
}

function localLink(
  control: LocalSocket,
  ready: ReturnType<typeof sessionSchema.parse>,
): NativeTunnelLink {
  const { session, key } = ready;
  let sample = ready.network;
  let sampling = false;
  // A pending stream handshake must distinguish losing the bridge from
  // the caller closing the link. Only the latter is a cancellation.
  const link = new AbortController();
  const { signal: lifetime } = link;
  const owner: LocalSession = {
    control,
    lifetime,
    abortCause: "session_aborted",
  };
  let streams = 0;
  return {
    closed: new Promise((resolve) => {
      control.onClose(() => {
        const reason = control.disconnected
          ? "Bridge disconnected"
          : "Bridge closed";
        if (!lifetime.aborted) {
          link.abort(new LocalBridgeResponseError("internal", reason));
        }
        resolve(reason);
      });
    }),
    // Return the latest complete sample and refresh only while the UI asks.
    networkStats() {
      if (!sampling && !lifetime.aborted) {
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
    close(reason, mode) {
      if (mode === "abort") link.abort(new NodeTunnelError("internal", reason));
      else link.abort();
      control.close();
    },
    get streamCount() {
      return streams;
    },
    get openFailure() {
      // The resource monitor uses the bridge error to stop automatic redials.
      return lifetime.reason instanceof NodeTunnelError
        ? lifetime.reason
        : undefined;
    },
    async open(target) {
      streams++;
      const ws = await socket(lifetime, "stream").catch((error: unknown) => {
        streams--;
        lifetime.throwIfAborted();
        throw error;
      });
      ws.onClose(() => {
        streams--;
      });
      try {
        const ack = streamSchema.parse(await ws.exchange({ session }));
        if (ack.key !== key)
          throw new NodeTunnelError("unauthorized", "Local listener changed");
        ws.closed.throwIfAborted();
        ws.ready();
        return channel(ws, ack.id, owner, target);
      } catch (error) {
        ws.close();
        throw error;
      }
    },
  };
}

function channel(
  ws: LocalSocket,
  id: string,
  owner: LocalSession,
  target?: string,
) {
  const { control, lifetime } = owner;
  // Record the first cause at close time. Cleanup can run after socket loss
  // but before a pending read resumes.
  let end: string | undefined;
  function cancel() {
    if (ws.closed.aborted) return;
    end = "cancelled";
    ws.disconnect();
  }
  lifetime.addEventListener(
    "abort",
    () => {
      if (lifetime.reason instanceof LocalBridgeResponseError) {
        end = control.interruption;
      } else {
        end =
          lifetime.reason instanceof NodeTunnelError
            ? owner.abortCause
            : "cancelled";
      }
      ws.close();
    },
    { signal: ws.closed },
  );
  ws.onClose(() => {
    if (ws.disconnected) control.command(id);
  });
  async function* download() {
    let consumed = 0;
    for (;;) {
      const { done, value } = await ws.reader.read();
      if (done) {
        if (end === "cancelled") ws.closed.throwIfAborted();
        const cause = end ?? ws.interruption;
        // The V3 control reader aborts the session after this rejection.
        // Keep its reset distinct from a reset of the affected service.
        if (target === undefined && end === undefined) {
          owner.abortCause =
            cause === "connection_closed" ? cause : `control_${cause}`;
        }
        const service = target ?? "svc:control";
        throw new LocalStreamClosedError({
          service: services.has(service) ? service : "unknown",
          cause,
        });
      }
      if (typeof value === "string") {
        ws.disconnect();
        throw new NodeTunnelError(
          "protocol_error",
          "Expected binary stream data",
        );
      }
      if (!value.byteLength) return;
      if (++consumed % (WINDOW / 2) === 0) control.command(`ack:${id}`);
      yield new Uint8Array(value);
    }
  }
  return new ByteStreamChannel({
    abort: cancel,
    onClose: ws.onClose,
    readable: download(),
    writable: new WritableStream({
      async write(bytes) {
        for (let i = 0; i < bytes.length; i += CHUNK)
          await ws.write(bytes.subarray(i, i + CHUNK));
      },
      close() {
        return ws.write(new Uint8Array());
      },
      abort: cancel,
    }),
  });
}
