import type { NodeTunnelStream } from "./session";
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

export type InteractiveAccess =
  { kind: "quic"; id: string } | { kind: "paired"; key: string };

type Purpose = "okou-screen-v2" | "okou-terminal-v1" | "okou-clipboard-v1";

export async function interactiveChannel(
  stream: NodeTunnelStream,
  access: InteractiveAccess,
  purpose: Purpose,
) {
  const reader = stream.readable.getReader();
  const writer = stream.writable.getWriter();
  const next = async () => {
    const chunk = await reader.read();
    if (chunk.done) throw new Error("Interactive stream closed");
    return chunk.value;
  };
  const records =
    access.kind === "paired"
      ? await pairedRecords(exactReader(next), writer, access.key, purpose)
      : undefined;
  let sent = 0;
  let received = 0;
  const read = exactReader(records?.receive ?? next);
  return {
    get sent() {
      return sent;
    },
    get received() {
      return received;
    },
    async read(size: number) {
      const bytes = await read(size);
      received += bytes.byteLength;
      return bytes;
    },
    async write(bytes: Uint8Array<ArrayBuffer>) {
      if (records) {
        for (let start = 0; start < bytes.length; start += MAX_RECORD) {
          await records.send(bytes.subarray(start, start + MAX_RECORD));
        }
      } else {
        await writer.write(bytes);
      }
      sent += bytes.byteLength;
    },
  };
}

// Only installed peers without stream grants require the paired record protocol.
async function pairedRecords(
  read: ReturnType<typeof exactReader>,
  writer: WritableStreamDefaultWriter<Uint8Array>,
  pairingKey: string,
  purpose: Purpose,
) {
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
  const nextWrite = counter();
  const nextRead = counter();
  async function send(bytes: Uint8Array<ArrayBuffer>) {
    const encrypted = await crypto.subtle.encrypt(nextWrite(), tx, bytes);
    const record = new Uint8Array(2 + encrypted.byteLength);
    new DataView(record.buffer).setUint16(0, encrypted.byteLength);
    record.set(new Uint8Array(encrypted), 2);
    await writer.write(record);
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
    return new Uint8Array(bytes);
  }
  await send(new Uint8Array());
  if ((await receive()).byteLength !== 0)
    throw new Error("Invalid desktop confirmation");
  return { send, receive };
}
