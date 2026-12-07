import { createHmac, hkdfSync } from "node:crypto";
import { mkdtemp, readdir, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DatabaseSync } from "node:sqlite";
import { fileURLToPath } from "node:url";
import { convertV4MiniflareOptions, Miniflare } from "miniflare";
import { afterAll, beforeAll, describe, expect, it } from "vitest";

const TEST_MASTER_KEY = "0123456789abcdef".repeat(4);
const TEST_SIGNING_SECRET = Buffer.from(
  hkdfSync(
    "sha256",
    Buffer.from(TEST_MASTER_KEY, "hex"),
    "",
    "okou-pipe-signing-v1",
    32,
  ),
).toString("hex");
const PIPE_GRANT_TTL_SECONDS = 3 * 60 * 60;

let miniflare: Miniflare;
let baseUrl: URL;
let directory: string;

beforeAll(async () => {
  directory = await mkdtemp(join(tmpdir(), "pipe-worker-"));
  miniflare = new Miniflare(
    convertV4MiniflareOptions({
      name: "pipe-relay-test",
      scriptPath: fileURLToPath(
        new URL("../../dist/index.js", import.meta.url).href,
      ),
      modules: true,
      compatibilityDate: "2026-09-01",
      cf: false,
      telemetry: { enabled: false },
      resourcePersistencePath: directory,
      bindings: {
        PIPE_SIGNING_SECRET: TEST_SIGNING_SECRET,
      },
      durableObjects: {
        PIPE_RENDEZVOUS: { className: "PipeRendezvous", useSQLite: true },
      },
    }),
  );
  baseUrl = await miniflare.ready;
});

afterAll(async () => {
  await miniflare.dispose();
  await rm(directory, { recursive: true, force: true });
});

function pipeId(): string {
  return Buffer.from(crypto.getRandomValues(new Uint8Array(32))).toString(
    "base64url",
  );
}

function signPipe(
  id: string,
  exp = Math.floor(Date.now() / 1000) + PIPE_GRANT_TTL_SECONDS,
  secretHex = TEST_SIGNING_SECRET,
): { readonly exp: number; readonly sig: string } {
  const sig = createHmac("sha256", Buffer.from(secretHex, "hex"))
    .update(`v1:${id}:${exp}`)
    .digest("base64url");
  return { exp, sig };
}

function signedPipeUrl(
  origin: URL,
  id: string,
  role: string,
  grant = signPipe(id),
): URL {
  const url = new URL(`/v1/pipes/${id}`, origin);
  url.searchParams.set("role", role);
  url.searchParams.set("exp", String(grant.exp));
  url.searchParams.set("sig", grant.sig);
  return url;
}

interface Peer {
  readonly socket: WebSocket;
  readonly next: () => Promise<string | ArrayBuffer>;
  readonly closed: Promise<{ code: number; reason: string }>;
}

async function connect(id: string, role: string): Promise<Peer> {
  const url = signedPipeUrl(baseUrl, id, role);
  url.protocol = "ws:";
  const socket = new WebSocket(url.href);
  socket.binaryType = "arraybuffer";
  const queue: Array<string | ArrayBuffer> = [];
  const waiters: Array<(message: string | ArrayBuffer) => void> = [];
  socket.addEventListener("message", (event: MessageEvent) => {
    const data = event.data as string | ArrayBuffer;
    const waiter = waiters.shift();
    if (waiter) waiter(data);
    else queue.push(data);
  });
  const closed = new Promise<{ code: number; reason: string }>((resolve) => {
    socket.addEventListener("close", (event) => {
      resolve({ code: event.code, reason: event.reason });
    });
  });
  await new Promise<void>((resolve, reject) => {
    socket.addEventListener("open", () => {
      resolve();
    });
    socket.addEventListener("error", () => {
      reject(new Error(`Could not connect ${role}`));
    });
  });
  return {
    socket,
    closed,
    next: async () => {
      const queued = queue.shift();
      if (queued !== undefined) return queued;
      return new Promise((resolve) => {
        waiters.push(resolve);
      });
    },
  };
}

async function listDoInstanceSqliteFiles(root: string): Promise<string[]> {
  const files: string[] = [];
  const walk = async (dir: string): Promise<void> => {
    for (const entry of await readdir(dir, { withFileTypes: true })) {
      const full = join(dir, entry.name);
      if (entry.isDirectory()) await walk(full);
      else if (
        entry.name.endsWith(".sqlite") &&
        entry.name !== "metadata.sqlite"
      )
        files.push(full);
    }
  };
  await walk(join(root, "do"));
  return files;
}

async function listPendingDoAlarms(root: string): Promise<number> {
  const files = await listDoInstanceSqliteFiles(root);
  let alarms = 0;
  for (const file of files) {
    const db = new DatabaseSync(file);
    try {
      const hasMetadata = db
        .prepare(
          "SELECT 1 FROM sqlite_master WHERE type='table' AND name='_cf_METADATA'",
        )
        .get();
      if (!hasMetadata) continue;
      const statement = db.prepare(
        "SELECT value FROM _cf_METADATA WHERE key = 2",
      );
      statement.setReadBigInts(true);
      const row = statement.get();
      if (row) alarms += 1;
    } finally {
      db.close();
    }
  }
  return alarms;
}

describe("pipe relay", () => {
  it("pairs one client with one host and forwards binary both ways", async () => {
    const id = pipeId();
    const client = await connect(id, "client");
    const host = await connect(id, "host");

    expect(JSON.parse(String(await client.next()))).toEqual({
      type: "paired",
    });
    expect(JSON.parse(String(await host.next()))).toEqual({ type: "paired" });

    client.socket.send(new Uint8Array([1, 2, 3]));
    expect(new Uint8Array((await host.next()) as ArrayBuffer)).toEqual(
      new Uint8Array([1, 2, 3]),
    );
    host.socket.send(new Uint8Array([4, 5]));
    expect(new Uint8Array((await client.next()) as ArrayBuffer)).toEqual(
      new Uint8Array([4, 5]),
    );
  });

  it("ends the pipe for both sides only on an explicit close request", async () => {
    const id = pipeId();
    const client = await connect(id, "client");
    const host = await connect(id, "host");
    await client.next();
    await host.next();

    // Exceeds 123 UTF-8 bytes with multi-byte characters to verify byte-safe truncation.
    const reason = `关闭管道:${"测试原因".repeat(15)}`;
    client.socket.send(JSON.stringify({ type: "close", reason }));

    // Both sides learn from the message; the close frame follows it.
    expect(JSON.parse(String(await host.next()))).toEqual({
      type: "closed",
      reason,
    });
    expect(JSON.parse(String(await client.next()))).toEqual({
      type: "closed",
      reason,
    });
    const clientClosed = await client.closed;
    expect(clientClosed.code).toBe(1000);
    expect(Buffer.byteLength(clientClosed.reason, "utf8")).toBeLessThanOrEqual(
      123,
    );
  });

  it("clears Durable Object alarms after explicit close and lone-peer disconnect", async () => {
    const localDir = await mkdtemp(join(tmpdir(), "pipe-worker-alarm-"));
    const localMiniflare = new Miniflare(
      convertV4MiniflareOptions({
        name: "pipe-relay-alarm-test",
        scriptPath: fileURLToPath(
          new URL("../../dist/index.js", import.meta.url).href,
        ),
        modules: true,
        compatibilityDate: "2026-09-01",
        cf: false,
        telemetry: { enabled: false },
        resourcePersistencePath: localDir,
        bindings: {
          PIPE_SIGNING_SECRET: TEST_SIGNING_SECRET,
        },
        durableObjects: {
          PIPE_RENDEZVOUS: { className: "PipeRendezvous", useSQLite: true },
        },
      }),
    );
    let disposed = false;
    try {
      const localBaseUrl = await localMiniflare.ready;
      const openLocal = async (id: string, role: string): Promise<Peer> => {
        const url = signedPipeUrl(localBaseUrl, id, role);
        url.protocol = "ws:";
        const socket = new WebSocket(url.href);
        socket.binaryType = "arraybuffer";
        const queue: Array<string | ArrayBuffer> = [];
        const waiters: Array<(message: string | ArrayBuffer) => void> = [];
        socket.addEventListener("message", (event: MessageEvent) => {
          const data = event.data as string | ArrayBuffer;
          const waiter = waiters.shift();
          if (waiter) waiter(data);
          else queue.push(data);
        });
        const closed = new Promise<{ code: number; reason: string }>(
          (resolve) => {
            socket.addEventListener("close", (event) => {
              resolve({ code: event.code, reason: event.reason });
            });
          },
        );
        await new Promise<void>((resolve, reject) => {
          socket.addEventListener("open", () => {
            resolve();
          });
          socket.addEventListener("error", () => {
            reject(new Error(`Could not connect ${role}`));
          });
        });
        return {
          socket,
          closed,
          next: async () => {
            const queued = queue.shift();
            if (queued !== undefined) return queued;
            return new Promise((resolve) => {
              waiters.push(resolve);
            });
          },
        };
      };

      const pairedId = pipeId();
      const client = await openLocal(pairedId, "client");
      const host = await openLocal(pairedId, "host");
      await client.next();
      await host.next();
      client.socket.send(JSON.stringify({ type: "close", reason: "done" }));
      await host.next();
      await client.next();
      await client.closed;

      const loneId = pipeId();
      const lone = await openLocal(loneId, "client");
      lone.socket.close(1000, "cancelled");
      await lone.closed;

      // Disposing flushes SQLite WAL after the Durable Object handles both closes.
      await localMiniflare.dispose();
      disposed = true;
      expect(await listPendingDoAlarms(localDir)).toBe(0);
    } finally {
      if (!disposed) await localMiniflare.dispose();
      await rm(localDir, { recursive: true, force: true });
    }
  });

  it("keeps the peer open while the other side reconnects and pairs again", async () => {
    const id = pipeId();
    const client = await connect(id, "client");
    const firstHost = await connect(id, "host");
    await client.next();
    await firstHost.next();

    // Any close without a close request is a drop, whatever its code.
    firstHost.socket.close(1000, "network went away");
    await firstHost.closed;
    const host = await connect(id, "host");

    expect(JSON.parse(String(await host.next()))).toEqual({ type: "paired" });
    expect(JSON.parse(String(await client.next()))).toEqual({
      type: "paired",
    });
    client.socket.send(new Uint8Array([9]));
    expect(new Uint8Array((await host.next()) as ArrayBuffer)).toEqual(
      new Uint8Array([9]),
    );
  });

  it("replaces a socket when the same role reconnects before the drop is noticed", async () => {
    const id = pipeId();
    const client = await connect(id, "client");
    const stale = await connect(id, "host");
    await client.next();
    await stale.next();

    const host = await connect(id, "host");

    expect(JSON.parse(String(await stale.next()))).toEqual({
      type: "closed",
      reason: "Replaced by a newer connection",
    });
    expect(JSON.parse(String(await host.next()))).toEqual({ type: "paired" });
    expect(JSON.parse(String(await client.next()))).toEqual({
      type: "paired",
    });
    host.socket.send(new Uint8Array([7]));
    expect(new Uint8Array((await client.next()) as ArrayBuffer)).toEqual(
      new Uint8Array([7]),
    );
  });

  it("drops frames sent while the peer is away", async () => {
    const id = pipeId();
    const client = await connect(id, "client");
    client.socket.send(new Uint8Array([1]));
    const host = await connect(id, "host");
    await host.next();
    await client.next();

    client.socket.send(new Uint8Array([2]));

    // The frame sent without a peer never arrives; the sender replays it.
    expect(new Uint8Array((await host.next()) as ArrayBuffer)).toEqual(
      new Uint8Array([2]),
    );
  });

  it("answers liveness pings without involving the peer", async () => {
    const client = await connect(pipeId(), "client");

    client.socket.send("ping");

    expect(await client.next()).toBe("pong");
  });

  it("rejects malformed pipe requests", async () => {
    const id = pipeId();
    const short = await miniflare.dispatchFetch(
      new URL("/v1/pipes/too-short?role=client", baseUrl).href,
      { headers: { Upgrade: "websocket" } },
    );
    expect(short.status).toBe(404);

    const plain = await miniflare.dispatchFetch(
      new URL(`/v1/pipes/${id}?role=client`, baseUrl).href,
    );
    expect(plain.status).toBe(426);

    const role = await miniflare.dispatchFetch(
      new URL(`/v1/pipes/${id}?role=admin`, baseUrl).href,
      { headers: { Upgrade: "websocket" } },
    );
    expect(role.status).toBe(400);

    const duplicateRole = await miniflare.dispatchFetch(
      new URL(`/v1/pipes/${id}?role=client&role=host`, baseUrl).href,
      { headers: { Upgrade: "websocket" } },
    );
    expect(duplicateRole.status).toBe(400);
  });

  it("reports healthz 200 when configured and 503 when PIPE_SIGNING_SECRET is missing or invalid", async () => {
    const healthy = await miniflare.dispatchFetch(
      new URL("/healthz", baseUrl).href,
    );
    expect(healthy.status).toBe(200);
    expect(await healthy.text()).toBe("ok");

    for (const bindings of [
      undefined,
      { PIPE_SIGNING_SECRET: "not-64-hex-digits" },
    ]) {
      const misconfigured = new Miniflare(
        convertV4MiniflareOptions({
          name: "pipe-relay-misconfigured-test",
          scriptPath: fileURLToPath(
            new URL("../../dist/index.js", import.meta.url).href,
          ),
          modules: true,
          compatibilityDate: "2026-09-01",
          cf: false,
          telemetry: { enabled: false },
          ...(bindings ? { bindings } : {}),
          durableObjects: {
            PIPE_RENDEZVOUS: { className: "PipeRendezvous", useSQLite: true },
          },
        }),
      );
      try {
        const misconfiguredBase = await misconfigured.ready;
        const health = await misconfigured.dispatchFetch(
          new URL("/healthz", misconfiguredBase).href,
        );
        expect(health.status).toBe(503);

        const id = pipeId();
        const attempt = await misconfigured.dispatchFetch(
          signedPipeUrl(misconfiguredBase, id, "client").href,
          { headers: { Upgrade: "websocket" } },
        );
        expect(attempt.status).toBe(401);
      } finally {
        await misconfigured.dispose();
      }
    }
  });

  it("rejects unsigned, forged, cross-pipe, expired, and over-lived grants at the edge without instantiating Durable Objects", async () => {
    const authDir = await mkdtemp(join(tmpdir(), "pipe-worker-auth-"));
    const authMiniflare = new Miniflare(
      convertV4MiniflareOptions({
        name: "pipe-relay-auth-test",
        scriptPath: fileURLToPath(
          new URL("../../dist/index.js", import.meta.url).href,
        ),
        modules: true,
        compatibilityDate: "2026-09-01",
        cf: false,
        telemetry: { enabled: false },
        resourcePersistencePath: authDir,
        bindings: {
          PIPE_SIGNING_SECRET: TEST_SIGNING_SECRET,
        },
        durableObjects: {
          PIPE_RENDEZVOUS: { className: "PipeRendezvous", useSQLite: true },
        },
      }),
    );
    let disposed = false;
    try {
      const authBase = await authMiniflare.ready;
      const id = pipeId();
      const otherId = pipeId();
      const nowSeconds = Math.floor(Date.now() / 1000);

      const unsigned = await authMiniflare.dispatchFetch(
        new URL(`/v1/pipes/${id}?role=client`, authBase).href,
        { headers: { Upgrade: "websocket" } },
      );
      expect(unsigned.status).toBe(401);

      const wrongKey = await authMiniflare.dispatchFetch(
        signedPipeUrl(
          authBase,
          id,
          "client",
          signPipe(id, nowSeconds + 60, "ff".repeat(32)),
        ).href,
        { headers: { Upgrade: "websocket" } },
      );
      expect(wrongKey.status).toBe(401);

      const replayedAcrossPipe = await authMiniflare.dispatchFetch(
        signedPipeUrl(authBase, id, "client", signPipe(otherId)).href,
        { headers: { Upgrade: "websocket" } },
      );
      expect(replayedAcrossPipe.status).toBe(401);

      const expired = await authMiniflare.dispatchFetch(
        signedPipeUrl(authBase, id, "client", signPipe(id, nowSeconds)).href,
        { headers: { Upgrade: "websocket" } },
      );
      expect(expired.status).toBe(401);

      const overLived = await authMiniflare.dispatchFetch(
        signedPipeUrl(
          authBase,
          id,
          "client",
          signPipe(id, nowSeconds + PIPE_GRANT_TTL_SECONDS + 600),
        ).href,
        { headers: { Upgrade: "websocket" } },
      );
      expect(overLived.status).toBe(401);

      const validGrant = signPipe(id);
      const duplicateExpUrl = signedPipeUrl(authBase, id, "client", validGrant);
      duplicateExpUrl.searchParams.append("exp", String(validGrant.exp + 10));
      const duplicateExp = await authMiniflare.dispatchFetch(
        duplicateExpUrl.href,
        { headers: { Upgrade: "websocket" } },
      );
      expect(duplicateExp.status).toBe(401);

      const alphabet =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
      const lastCharIndex = alphabet.indexOf(validGrant.sig[42]!);
      const nonCanonicalSig = `${validGrant.sig.slice(0, 42)}${alphabet[lastCharIndex ^ 1]!}`;
      const nonCanonical = await authMiniflare.dispatchFetch(
        signedPipeUrl(authBase, id, "client", {
          exp: validGrant.exp,
          sig: nonCanonicalSig,
        }).href,
        { headers: { Upgrade: "websocket" } },
      );
      expect(nonCanonical.status).toBe(401);

      await authMiniflare.dispose();
      disposed = true;
      // None of the rejected requests reached PipeRendezvous, so no DO instance SQLite file exists.
      expect(await listDoInstanceSqliteFiles(authDir)).toEqual([]);
    } finally {
      if (!disposed) await authMiniflare.dispose();
      await rm(authDir, { recursive: true, force: true });
    }
  });
});
