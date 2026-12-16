import { answerNode } from "./trickle";
import type { PreparedRtc } from "./webrtc";
import { openRelayTunnel, type NodeTunnelPipeGrant } from "./index";
import type { NodeTunnelStream } from "./session";

/** One fresh, scoped browser session. Only transport establishment may fall
 * back to the relay. Never replay a service open or application bytes. */
export async function openBrowserService(options: {
  readonly authorization: {
    readonly nodeId: string;
    readonly ticket: string;
  };
  readonly rtc?: PreparedRtc;
  readonly grant: NodeTunnelPipeGrant;
  readonly version: string;
  readonly target: string;
  readonly signal: AbortSignal;
}) {
  const { authorization, signal, target } = options;
  const link = {
    ticket: authorization.ticket,
    expectedNodeId: authorization.nodeId,
    client: { kind: "web" as const, version: options.version },
    signal,
  };
  let direct = true;
  const session = await openRelayTunnel({
    onStage(stage) {
      if (stage === "relay") direct = false;
    },
    ...link,
    grant: options.grant,
    rtc: options.rtc,
    answerNode,
  });
  try {
    signal.throwIfAborted();
    if (!session.welcome.services.includes(target)) {
      throw new UnsupportedServiceError();
    }
    const stream = await session.openStream(target, { signal });
    return { session, stream, direct };
  } catch (error) {
    session.close();
    throw error;
  }
}
export class UnsupportedServiceError extends Error {}

const MAX_RECORD = 16384;
const TAG = 16;
function exactReader(next: () => Promise<Uint8Array>) {
  let pending: Uint8Array = new Uint8Array();
  return async function read(size: number) {
    const result = new Uint8Array(size);
    let offset = 0;
    while (offset < size) {
      if (!pending.length) {
        pending = await next();
        if (!pending.length) throw new Error("Desktop stream closed");
      }
      const n = Math.min(size - offset, pending.length);
      result.set(pending.subarray(0, n), offset);
      pending = pending.subarray(n);
      offset += n;
    }
    return result;
  };
}

function counter() {
  let sequence = 0n;
  return () => {
    const iv = new Uint8Array(12);
    new DataView(iv.buffer).setBigUint64(4, sequence++);
    return { name: "AES-GCM", iv };
  };
}

/** Matches okou-node/node/desktop.rs. The private wake secret authenticates
 * both ephemeral keys. Neither it nor the traffic keys traverse the relay.
 * Exactly one reader and one serialized writer own the two counters. */
export async function secureDesktopStream(
  stream: NodeTunnelStream,
  pairingKey: string,
  purpose: "okou-screen-v2" | "okou-terminal-v1" | "okou-clipboard-v1",
) {
  const reader = stream.readable.getReader();
  const read = exactReader(async () => {
    const chunk = await reader.read();
    if (chunk.done) throw new Error("Desktop stream closed");
    return chunk.value;
  });
  const writer = stream.writable.getWriter();
  const ec = { name: "ECDH", namedCurve: "P-256" };
  const pair = await crypto.subtle.generateKey(ec, false, ["deriveBits"]);
  const client = new Uint8Array(
    await crypto.subtle.exportKey("raw", pair.publicKey),
  );
  await writer.write(client);
  const host = await read(65);
  const remote = await crypto.subtle.importKey("raw", host, ec, false, []);
  const shared = await crypto.subtle.deriveBits(
    { name: "ECDH", public: remote },
    pair.privateKey,
    256,
  );
  const base = await crypto.subtle.importKey("raw", shared, "HKDF", false, [
    "deriveBits",
  ]);
  const salt = Uint8Array.from(
    atob(pairingKey.replaceAll("-", "+").replaceAll("_", "/")),
    (c) => {
      return c.charCodeAt(0);
    },
  );
  const info = new Uint8Array([
    ...new TextEncoder().encode(purpose),
    ...client,
    ...host,
  ]);
  const keys = await crypto.subtle.deriveBits(
    { name: "HKDF", hash: "SHA-256", salt, info },
    base,
    512,
  );
  const tx = await crypto.subtle.importKey(
    "raw",
    keys.slice(0, 32),
    "AES-GCM",
    false,
    ["encrypt"],
  );
  const rx = await crypto.subtle.importKey(
    "raw",
    keys.slice(32),
    "AES-GCM",
    false,
    ["decrypt"],
  );
  // Count only successfully transferred desktop payload, excluding pairing and AEAD framing.
  let sent = 0;
  let received = 0;
  const nextWrite = counter();
  const nextRead = counter();
  async function send(bytes: Uint8Array<ArrayBuffer>) {
    const encrypted = await crypto.subtle.encrypt(nextWrite(), tx, bytes);
    const record = new Uint8Array(2 + encrypted.byteLength);
    new DataView(record.buffer).setUint16(0, encrypted.byteLength);
    record.set(new Uint8Array(encrypted), 2);
    await writer.write(record);
    sent += bytes.byteLength;
  }
  async function receive() {
    const length = new DataView((await read(2)).buffer).getUint16(0);
    if (length < TAG || length > MAX_RECORD + TAG)
      throw new Error("Invalid desktop record");
    const bytes = await crypto.subtle.decrypt(
      nextRead(),
      rx,
      await read(length),
    );
    received += bytes.byteLength;
    return bytes;
  }
  await send(new Uint8Array());
  if ((await receive()).byteLength !== 0)
    throw new Error("Invalid desktop confirmation");
  return {
    get sent() {
      return sent;
    },
    get received() {
      return received;
    },
    receive,
    read: exactReader(async () => {
      return new Uint8Array(await receive());
    }),
    async write(bytes: Uint8Array<ArrayBuffer>) {
      for (let start = 0; start < bytes.length; start += MAX_RECORD) {
        await send(bytes.subarray(start, start + MAX_RECORD));
      }
    },
  };
}
