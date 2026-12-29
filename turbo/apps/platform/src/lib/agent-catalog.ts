import {
  CipherSuite,
  DhkemP256HkdfSha256,
  HkdfSha256,
  Aes256Gcm,
} from "@hpke/core";
import { openDB, type DBSchema } from "idb";
import {
  array,
  enum as zEnum,
  literal,
  number,
  object,
  string,
  uuid,
  discriminatedUnion,
  type infer as Infer,
} from "zod";
import { now } from "./time.ts";

const entry = object({
  instanceId: uuid(),
  name: string().min(1).max(32),
  agent: zEnum(["claude", "codex", "antigravity"]),
  state: string().optional().default("unknown"),
  folderLabel: string(),
});
const update = discriminatedUnion("kind", [
  object({ kind: literal("snapshot"), sessions: array(entry) }),
  object({ kind: literal("status"), instanceId: uuid(), state: string() }),
  object({ kind: literal("health") }),
]);
const part = object({
  challenge: uuid(),
  epoch: uuid(),
  revision: number().int().positive(),
  endpoint: string().min(1),
  permit: uuid(),
  data: string(),
  index: number().int().nonnegative(),
  total: number().int().positive().max(280),
});
export type AgentSummary = Infer<typeof entry>;
export interface CatalogSnapshot {
  readonly sessions: readonly AgentSummary[];
  readonly revision: number;
  readonly epoch: string;
  readonly permit: string;
  readonly endpoint: string;
}
export type Reading = CatalogSnapshot | "offline" | "loading" | "failed";
interface Pair {
  browser: CryptoKeyPair;
  computer?: string;
  cacheKey: CryptoKey;
}
interface LocalDirectory extends DBSchema {
  pairing: { key: string; value: Pair };
  snapshot: {
    key: string;
    value: { iv: Uint8Array<ArrayBuffer>; bytes: ArrayBuffer };
  };
}

function encode(data: Uint8Array) {
  return btoa(String.fromCharCode(...data))
    .replaceAll("/", "_")
    .replaceAll("+", "-")
    .replace(/=+$/u, "");
}
function decode(text: string) {
  return Uint8Array.from(
    atob(text.replaceAll("_", "/").replaceAll("-", "+")),
    (c) => {
      return c.charCodeAt(0);
    },
  );
}
function suite() {
  return new CipherSuite({
    kem: new DhkemP256HkdfSha256(),
    kdf: new HkdfSha256(),
    aead: new Aes256Gcm(),
  });
}
async function directory() {
  const db = await openDB<LocalDirectory>("okou.agent-catalog", 1, {
    upgrade(db) {
      db.createObjectStore("pairing");
      db.createObjectStore("snapshot");
    },
  });
  return {
    db,
    [Symbol.dispose]() {
      db.close();
    },
  };
}
export async function pairing(owner: string, host: string) {
  using store = await directory();
  const { db } = store;
  return await db.get("pairing", owner + host);
}

export async function browserCode(owner: string, host: string) {
  let pair = await pairing(owner, host);
  if (!pair) {
    const browser = await crypto.subtle.generateKey(
      { name: "ECDH", namedCurve: "P-256" },
      false,
      ["deriveBits"],
    );
    const cacheKey = await crypto.subtle.generateKey(
      { name: "AES-GCM", length: 256 },
      false,
      ["encrypt", "decrypt"],
    );
    pair = { browser, cacheKey };
    using store = await directory();
    const { db } = store;
    {
      await db.add("pairing", pair, owner + host);
    }
  }
  return encode(
    new Uint8Array(
      await crypto.subtle.exportKey("raw", pair.browser.publicKey),
    ),
  );
}
export async function confirmComputer(
  owner: string,
  host: string,
  key: string,
) {
  const pair = await pairing(owner, host);
  if (!pair || pair.computer) {
    throw new Error("Pairing is no longer pending");
  }
  await suite().kem.deserializePublicKey(decode(key));
  using store = await directory();
  const { db } = store;
  await db.put("pairing", { ...pair, computer: key }, owner + host);
}
export async function forgetCatalog(owner: string, host?: string) {
  using store = await directory();
  const { db } = store;
  const tx = db.transaction(["pairing", "snapshot"], "readwrite");
  const keys = host
    ? [owner + host]
    : (await tx.objectStore("pairing").getAllKeys()).filter((k) => {
        return k.startsWith(owner);
      });
  for (const key of keys) {
    await tx.objectStore("snapshot").delete(key);
    await tx.objectStore("pairing").delete(key);
  }
  await tx.done;
}

const snapshot = object({ at: number(), sessions: array(entry) });
export async function previousCatalog(owner: string, host: string, pair: Pair) {
  using store = await directory();
  const { db } = store;
  const value = await db.get("snapshot", owner + host);
  if (!value) {
    return;
  }
  const bytes = await crypto.subtle.decrypt(
    {
      name: "AES-GCM",
      iv: value.iv,
      additionalData: new TextEncoder().encode(owner + host),
    },
    pair.cacheKey,
    value.bytes,
  );
  return snapshot.parse(JSON.parse(new TextDecoder().decode(bytes)));
}
// The browser can carry the selected instance to a new window without
// putting the name, instance id or a live attachment permit in a URL.
export async function createAgentRef(
  owner: string,
  host: string,
  instanceId: string,
) {
  const pair = await pairing(owner, host);
  if (!pair?.computer) {
    return;
  }
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ref = await crypto.subtle.encrypt(
    {
      name: "AES-GCM",
      iv,
      additionalData: new TextEncoder().encode("selection/" + owner + host),
    },
    pair.cacheKey,
    new TextEncoder().encode(JSON.stringify({ instanceId, at: now() })),
  );
  return encode(Uint8Array.from([...iv, ...new Uint8Array(ref)]));
}

export async function resolveAgentRef(
  owner: string,
  host: string,
  ref: string,
) {
  const pair = await pairing(owner, host);
  if (!pair?.computer || ref.length > 256) {
    return;
  }
  const data = decode(ref);
  const bytes = await crypto.subtle.decrypt(
    {
      name: "AES-GCM",
      iv: data.slice(0, 12),
      additionalData: new TextEncoder().encode("selection/" + owner + host),
    },
    pair.cacheKey,
    data.slice(12),
  );
  const { instanceId, at } = object({ instanceId: uuid(), at: number() }).parse(
    JSON.parse(new TextDecoder().decode(bytes)),
  );
  return now() - at < 3_600_000 ? instanceId : undefined;
}

async function remember(
  key: string,
  pair: Pair,
  sessions: readonly AgentSummary[],
  signal: AbortSignal,
) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const bytes = await crypto.subtle.encrypt(
    { name: "AES-GCM", iv, additionalData: new TextEncoder().encode(key) },
    pair.cacheKey,
    new TextEncoder().encode(JSON.stringify({ at: now(), sessions })),
  );
  using store = await directory();
  const { db } = store;
  signal.throwIfAborted();
  await db.put("snapshot", { iv, bytes }, key);
}

// One authenticated reader per computer, with a fresh challenge on every
// subscription. The relay neither chooses public keys nor supplies revisions.
export async function createCatalogReader(
  owner: string,
  host: string,
  pair: Pair,
  signal: AbortSignal,
) {
  const hpke = suite();
  const prefix = "okou-agent-catalog/v1/" + host + "/";
  const computer = await hpke.kem.deserializePublicKey(
    decode(pair.computer ?? ""),
  );
  const key = await hpke.kem.serializePublicKey(pair.browser.publicKey);
  let challenge = crypto.randomUUID();
  let current: CatalogSnapshot | undefined;
  let assemble = createAssembler();
  return {
    async subscribe() {
      challenge = crypto.randomUUID();
      current = undefined;
      assemble = createAssembler();
      const { enc, ct } = await hpke.seal(
        {
          recipientPublicKey: computer,
          senderKey: pair.browser,
          info: new TextEncoder().encode(prefix + "subscribe"),
        },
        new TextEncoder().encode(
          JSON.stringify({ challenge, issued: Math.floor(now() / 1000) }),
        ),
      );
      return encode(
        Uint8Array.from([
          ...new Uint8Array(key),
          ...new Uint8Array(enc),
          ...new Uint8Array(ct),
        ]),
      );
    },
    async receive(box: string): Promise<CatalogSnapshot | "gap" | undefined> {
      const data = decode(box);
      const plaintext = await hpke.open(
        {
          recipientKey: pair.browser,
          senderPublicKey: computer,
          enc: data.slice(0, 65),
          info: new TextEncoder().encode(prefix + "update"),
        },
        data.slice(65),
      );
      signal.throwIfAborted();
      const frame = part.parse(JSON.parse(new TextDecoder().decode(plaintext)));
      if (frame.challenge !== challenge) {
        return;
      }
      const bytes = assemble(frame);
      if (!bytes || bytes === "gap") {
        return bytes;
      }
      const change = update.parse(JSON.parse(new TextDecoder().decode(bytes)));
      const { revision, epoch, permit, endpoint } = frame;
      if (
        current &&
        (epoch !== current.epoch ||
          endpoint !== current.endpoint ||
          permit !== current.permit)
      ) {
        return "gap";
      }
      if (current && revision < current.revision) {
        return;
      }
      if (change.kind === "health") {
        return current?.revision === revision ? current : "gap";
      }
      if (current && revision === current.revision) {
        return;
      }
      if (change.kind === "snapshot") {
        current = {
          revision,
          epoch,
          endpoint,
          permit,
          sessions: change.sessions.filter((row) => {
            return row.state !== "ended";
          }),
        };
      } else {
        if (
          !current ||
          current.revision + 1 !== revision ||
          !current.sessions.some((row) => {
            return row.instanceId === change.instanceId;
          })
        ) {
          return "gap";
        }
        current = {
          ...current,
          revision,
          sessions: current.sessions
            .map((row) => {
              return row.instanceId === change.instanceId
                ? { ...row, state: change.state }
                : row;
            })
            .filter((row) => {
              return row.state !== "ended";
            }),
        };
      }
      await remember(owner + host, pair, current.sessions, signal);
      return current;
    },
  };
}

function createAssembler() {
  let chunks: Uint8Array[] = [];
  let first: Infer<typeof part> | undefined;
  function assemble(frame: Infer<typeof part>) {
    if (frame.index === 0) {
      first = frame;
      chunks = [];
    }
    if (
      !first ||
      frame.index !== chunks.length ||
      first.epoch !== frame.epoch ||
      first.total !== frame.total ||
      first.revision !== frame.revision ||
      first.endpoint !== frame.endpoint ||
      first.permit !== frame.permit
    ) {
      return "gap";
    }
    const chunk = decode(frame.data);
    if (chunk.length > 30_000) {
      return "gap";
    }
    chunks.push(chunk);
    if (chunks.length < frame.total) {
      return undefined;
    }
    const size = chunks.reduce((n, c) => {
      return n + c.length;
    }, 0);
    if (size > 8 * 1024 * 1024) {
      return "gap";
    }
    const bytes = new Uint8Array(size);
    let pos = 0;
    for (const c of chunks) {
      bytes.set(c, pos);
      pos += c.length;
    }
    chunks = [];
    first = undefined;
    return bytes;
  }

  return assemble;
}
