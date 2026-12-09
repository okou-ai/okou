import assert from "node:assert/strict";
import { Buffer } from "node:buffer";
import { execFileSync } from "node:child_process";
import { channel } from "node:diagnostics_channel";
import { on, once } from "node:events";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { createServer } from "node:https";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { gunzipSync, gzipSync } from "node:zlib";
import {
  createSecureContext,
  getCACertificates,
  setDefaultCACertificates,
} from "node:tls";
import "../src/__tests__/global-setup-env.ts";
import { createRunnerDispatchTransport } from "../src/runner-dispatch-transport.node.ts";
import {
  runnerDispatchHeaderTimings,
  runnerDispatchPath,
  withRunnerDispatchTransport,
} from "../src/signals/external/runner-dispatch-transport.ts";
import { reserveRunnerDispatch } from "../src/signals/external/runner-ingress.ts";
import { awaitWithSignal } from "../src/signals/utils.ts";

const dispatcherKeys = [
  Symbol.for("undici.globalDispatcher.1"),
  Symbol.for("undici.globalDispatcher.2"),
];
void globalThis.Request;
const nativeDispatchers = dispatcherKeys.map((key) => {
  return globalThis[key];
});
const { createRunnerDispatchPool } =
  await import("../src/runner-dispatch-pool.node.ts");
const { Agent } = await import("undici");

async function createPeerCredentials() {
  const directory = await mkdtemp(join(tmpdir(), "runner-transport-tls-"));
  try {
    const cert = join(directory, "cert.pem");
    const key = join(directory, "key.pem");
    execFileSync(
      "openssl",
      [
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-days",
        "1",
        "-subj",
        "/CN=localhost",
        "-addext",
        "subjectAltName=DNS:localhost,IP:::1",
        "-keyout",
        key,
        "-out",
        cert,
      ],
      { stdio: "ignore" },
    );
    return await Promise.all([readFile(cert), readFile(key)]);
  } finally {
    await rm(directory, { recursive: true, force: true });
  }
}

const [cert, key] = await createPeerCredentials();
setDefaultCACertificates([
  ...getCACertificates("default"),
  cert.toString("utf8"),
]);
const dispatchBody = JSON.stringify({ prompt: "Summarize the café menu" });

async function withPeer(signal, run, pool, reply) {
  const handshake = Promise.withResolvers();
  const secure = Promise.withResolvers();
  const firstClosed = Promise.withResolvers();
  const context = createSecureContext({ key, cert });
  const transport = createRunnerDispatchTransport({ ...pool, observe() {} });
  const sockets = new Set();
  const ports = [];
  const bodyPorts = [];
  const bodies = [];
  const requestPaths = [];
  const pending = [];
  let firstSocket;
  let released = false;
  function releaseHandshake() {
    released = true;
    for (const callback of pending.splice(0)) {
      callback(null, context);
    }
  }
  const server = createServer(
    {
      key,
      cert,
      ...(pool && { keepAliveTimeout: 300_000 }),
      SNICallback(_servername, callback) {
        handshake.resolve();
        if (released) {
          callback(null, context);
        } else {
          pending.push(callback);
        }
      },
    },
    (request, response) => {
      requestPaths.push(request.url);
      if (pool) {
        // Omit the timeout hint so the client uses its configured idle limit.
        response.setHeader("keep-alive", "max=1000");
      }
      const chunks = [];
      request.on("data", (chunk) => {
        chunks.push(chunk);
      });
      request.once("end", () => {
        const bytes = Buffer.concat(chunks);
        const body =
          request.headers["content-encoding"] === "gzip"
            ? gunzipSync(bytes).toString("utf8")
            : bytes.toString("utf8");
        bodyPorts.push(request.socket.remotePort ?? 0);
        bodies.push(body);
        const accept = () => {
          response.end(JSON.stringify({ disposition: "accepted" }));
        };
        if (reply) {
          reply(accept);
        } else {
          accept();
        }
      });
    },
  );
  server.on("connection", (socket) => {
    sockets.add(socket);
    socket.once("close", () => {
      sockets.delete(socket);
    });
    ports.push(socket.remotePort ?? 0);
    if (ports.length === 1) {
      firstSocket = socket;
      socket.once("close", firstClosed.resolve);
    }
  });
  server.once("secureConnection", secure.resolve);
  try {
    server.listen(0, "127.0.0.1");
    await once(server, "listening", { signal });
    const address = server.address();
    if (!address || typeof address === "string") {
      throw new Error("Expected a TCP fixture address");
    }
    await awaitWithSignal(
      run({
        origin: `https://localhost:${address.port}`,
        transport,
        ports,
        bodyPorts,
        bodies,
        requestPaths,
        firstHandshake: handshake.promise,
        firstSecureConnection: secure.promise,
        firstClosed: firstClosed.promise,
        releaseHandshake,
        closeFirstSocket() {
          firstSocket?.end();
        },
      }),
      signal,
    );
  } finally {
    releaseHandshake();
    const closed = once(server, "close");
    server.close();
    for (const socket of sockets) {
      socket.destroy();
    }
    await closed;
  }
}

async function waitForClientDrain(dispatcher, origin, signal) {
  for await (const [connectedOrigin, targets] of on(dispatcher, "connect", {
    signal,
  })) {
    if (connectedOrigin.origin === origin) {
      await once(targets.at(-1), "drain", { signal });
      return;
    }
  }
  throw new Error("Expected native fetch to connect to the HTTPS peer");
}

function waitForFetchClientDrain(origin, signal) {
  // Observe the default dispatcher shared by native fetch and Undici. Node 22
  // uses the v1 key, while newer Node versions expose the agent under v2.
  const dispatcher =
    globalThis[Symbol.for("undici.globalDispatcher.2")] ??
    globalThis[Symbol.for("undici.globalDispatcher.1")];
  assert.ok(dispatcher, "Expected native fetch to initialize its dispatcher");
  return waitForClientDrain(dispatcher, origin, signal);
}

function reserve(transport, runId, url, signal, encoding = "identity") {
  transport.reserve(
    runId,
    url,
    (body, connectionSignal) => {
      return {
        response: transport.request(url, {
          method: "POST",
          headers: {
            "content-type": "application/json",
            ...(encoding === "gzip" ? { "content-encoding": "gzip" } : {}),
          },
          body,
          duplex: "half",
          signal: connectionSignal,
        }),
        timing: { sendCount: 0 },
      };
    },
    signal,
    encoding,
  );
}

function reserveObserved(peer, runId, signal, warmCandidate) {
  const runnerId = "fixture-runner";
  const hostname = new globalThis.URL(peer.origin).host;
  withRunnerDispatchTransport(peer.transport, () => {
    reserveRunnerDispatch(
      { runnerId, hostname },
      runId,
      signal,
      "identity",
      warmCandidate,
    );
  });
  return peer.origin + runnerDispatchPath(runnerId, runId);
}

async function send(transport, url) {
  const signal = globalThis.AbortSignal.timeout(3000);
  const reserved = transport.take(url, dispatchBody, signal);
  try {
    const response = await (reserved?.response ??
      transport.request(url, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: dispatchBody,
        signal,
      }));
    assert.deepEqual(await response.json(), { disposition: "accepted" });
    return reserved?.timing;
  } finally {
    reserved?.clearDeadline();
  }
}

test("preserves the process-wide Fetch dispatcher", async () => {
  const pool = createRunnerDispatchPool();
  try {
    for (const [index, key] of dispatcherKeys.entries()) {
      assert.equal(globalThis[key], nativeDispatchers[index]);
    }
  } finally {
    await pool.destroy();
  }
});

test("measures header emission from the preconnection and dispatch boundaries", () => {
  const dispatchStartedAt = 25;
  const early = { preconnectStartedAt: 10, sentHeadersAt: 20, sendCount: 1 };
  assert.deepEqual(runnerDispatchHeaderTimings(early, dispatchStartedAt), {
    api_preconnect_send_headers_ms: 10,
    api_send_headers_ms: undefined,
  });
  assert.deepEqual(
    runnerDispatchHeaderTimings(
      { ...early, sentHeadersAt: 30 },
      dispatchStartedAt,
    ),
    { api_preconnect_send_headers_ms: 20, api_send_headers_ms: 5 },
  );
  assert.deepEqual(
    runnerDispatchHeaderTimings(
      { sentHeadersAt: 30, sendCount: 1 },
      dispatchStartedAt,
    ),
    { api_preconnect_send_headers_ms: undefined, api_send_headers_ms: 5 },
  );
  assert.deepEqual(
    runnerDispatchHeaderTimings({ ...early, sendCount: 2 }, dispatchStartedAt),
    {},
  );
});

test(
  "releases gzip bytes on its reserved HTTPS request",
  { timeout: 5000 },
  async (t) => {
    await withPeer(t.signal, async (peer) => {
      reserve(peer.transport, "gzip", peer.origin, t.signal, "gzip");
      await peer.firstHandshake;
      assert.deepEqual(peer.requestPaths, []);
      const reserved = peer.transport.take(
        peer.origin,
        gzipSync(dispatchBody),
        t.signal,
        "gzip",
      );
      assert.ok(reserved);
      try {
        peer.releaseHandshake();
        const response = await reserved.response;
        assert.deepEqual(await response.json(), { disposition: "accepted" });
        assert.deepEqual(peer.bodies, [dispatchBody]);
        assert.deepEqual(peer.bodyPorts, peer.ports);
      } finally {
        reserved.clearDeadline();
      }
    });
  },
);

test(
  "discards a reserved gzip POST when the offer uses plain JSON",
  { timeout: 5000 },
  async (t) => {
    await withPeer(t.signal, async (peer) => {
      reserve(peer.transport, "gzip", peer.origin, t.signal, "gzip");
      await peer.firstHandshake;
      assert.equal(
        peer.transport.take(peer.origin, dispatchBody, t.signal),
        undefined,
      );
      peer.releaseHandshake();
      await peer.firstClosed;
      assert.deepEqual(peer.requestPaths, []);
      await send(peer.transport, peer.origin);
      assert.deepEqual(peer.bodies, [dispatchBody]);
    });
  },
);

test(
  "starts TLS before sending a POST and reuses the resulting socket",
  { timeout: 5000 },
  async (test) => {
    await withPeer(test.signal, async (peer) => {
      const { transport } = peer;
      const run = new globalThis.AbortController();
      reserve(transport, "first", peer.origin, run.signal);
      reserve(transport, "second", `${peer.origin}/second`, run.signal);
      await peer.firstHandshake;
      assert.deepEqual(peer.requestPaths, []);

      const post = send(transport, peer.origin);
      run.abort();
      // Consuming the response can finish before the pool can reuse the client.
      const reusable = waitForFetchClientDrain(peer.origin, test.signal);
      peer.releaseHandshake();
      await Promise.all([post, reusable]);
      assert.deepEqual(peer.bodyPorts, peer.ports);
      assert.deepEqual(peer.bodies, [dispatchBody]);

      await send(transport, peer.origin);
      assert.equal(peer.ports.length, 1);
      assert.deepEqual(peer.bodyPorts, [peer.ports[0], peer.ports[0]]);
    });
  },
);

test(
  "shares the socket across reserved and direct POSTs once idle",
  { timeout: 5000 },
  async (t) => {
    const pool = createRunnerDispatchPool();
    try {
      await withPeer(
        t.signal,
        async (peer) => {
          const { transport, origin } = peer;
          assert.deepEqual(transport.poolStats(origin), {
            connected: 0,
            free: 0,
            pending: 0,
          });
          // Capture the Agent that native Fetch actually dispatches through.
          const dispatchObserver = t.mock.method(Agent.prototype, "dispatch");
          try {
            reserve(transport, "retained", origin, t.signal);
            await awaitWithSignal(peer.firstHandshake, t.signal);
          } finally {
            dispatchObserver.mock.restore();
          }
          const dispatcher = dispatchObserver.mock.calls[0]?.this;
          assert.ok(dispatcher, "Expected Fetch to use the Runner Agent");
          assert.deepEqual(peer.requestPaths, []);

          // Observe the effective idle delay while keeping real timer scheduling.
          const timerObserver = t.mock.method(globalThis, "setTimeout");
          try {
            const reusable = waitForClientDrain(dispatcher, origin, t.signal);
            peer.releaseHandshake();
            await Promise.all([send(transport, origin), reusable]);
            assert.ok(
              timerObserver.mock.calls.some(
                ({ arguments: [, milliseconds] }) => {
                  return milliseconds === 240_000;
                },
              ),
              "Expected the Runner Agent to schedule a 240-second idle timeout",
            );
          } finally {
            timerObserver.mock.restore();
          }
          assert.equal(transport.poolStats(origin).free, 1);
          await send(transport, origin + "/next");
          assert.deepEqual(peer.requestPaths, ["/", "/next"]);
          assert.deepEqual(peer.bodies, [dispatchBody, dispatchBody]);
          assert.equal(peer.ports.length, 1);
          assert.deepEqual(peer.bodyPorts, [peer.ports[0], peer.ports[0]]);
          assert.equal(transport.poolStats(origin).connected, 1);
        },
        pool,
      );
    } finally {
      await pool.destroy();
    }
  },
);

test(
  "opens another socket while every existing socket is busy",
  { timeout: 5000 },
  async (t) => {
    const pool = createRunnerDispatchPool();
    const replies = [];
    const received = Promise.withResolvers();
    try {
      await withPeer(
        t.signal,
        async ({ transport, origin, bodyPorts, releaseHandshake }) => {
          releaseHandshake();
          const sends = Promise.all(
            Array.from({ length: 5 }, (_, i) => {
              return send(transport, origin + "/" + i);
            }),
          );
          await Promise.race([received.promise, sends]);
          assert.equal(new Set(bodyPorts).size, 5);
          assert.deepEqual(transport.poolStats(origin), {
            connected: 5,
            free: 0,
            pending: 0,
          });
          for (const reply of replies) {
            reply();
          }
          await sends;
        },
        pool,
        (reply) => {
          replies.push(reply);
          if (replies.length === 5) {
            received.resolve();
          }
        },
      );
    } finally {
      await pool.destroy();
    }
  },
);

test(
  "sends the POST on a handshake that completed before dispatch",
  { timeout: 5000 },
  async (test) => {
    await withPeer(test.signal, async (peer) => {
      const { transport } = peer;
      reserve(transport, "ready", peer.origin, test.signal);
      await peer.firstHandshake;

      const { hostname, port } = new globalThis.URL(peer.origin);
      const client = Promise.withResolvers();
      const connected = channel("undici:client:connected");
      function onConnected({ connectParams, socket }) {
        if (
          connectParams.hostname === hostname &&
          String(connectParams.port) === port
        ) {
          client.resolve(socket);
        }
      }
      connected.subscribe(onConnected);
      test.after(() => {
        connected.unsubscribe(onConnected);
      });

      peer.releaseHandshake();
      const [, socket] = await Promise.all([
        peer.firstSecureConnection,
        client.promise,
      ]);
      assert.equal(socket.bytesWritten, 0);
      assert.deepEqual(peer.requestPaths, []);

      await send(transport, peer.origin);
      assert.equal(peer.ports.length, 1);
      assert.deepEqual(peer.bodyPorts, peer.ports);
      assert.deepEqual(peer.bodies, [dispatchBody]);
    });
  },
);

test(
  "cancels a speculative POST during TLS before it can send headers",
  { timeout: 5000 },
  async (test) => {
    await withPeer(test.signal, async (peer) => {
      const { transport } = peer;
      const run = new globalThis.AbortController();
      reserve(transport, "cancelled", peer.origin, run.signal);
      await peer.firstHandshake;
      run.abort();
      peer.releaseHandshake();

      await send(transport, peer.origin);
      assert.deepEqual(peer.requestPaths, ["/"]);
      assert.equal(peer.bodyPorts.length, 1);
    });
  },
);

test(
  "expires an unused handshake and never adopts it for a different request path",
  { timeout: 5000 },
  async (test) => {
    await withPeer(test.signal, async (peer) => {
      const { transport } = peer;
      reserve(transport, "unused", `${peer.origin}/unused`, test.signal);
      await peer.firstHandshake;
      peer.releaseHandshake();
      await send(transport, `${peer.origin}/other`);
      assert.deepEqual(peer.requestPaths, ["/other"]);
      assert.equal(peer.ports.length, 2);
      await peer.firstClosed;
    });
  },
);

async function warmUntilReady(t, peer, warmLifetimeMs) {
  const warmReady = Promise.withResolvers();
  const originalTimeout = globalThis.AbortSignal.timeout;
  const timeoutObserver = t.mock.method(
    globalThis.AbortSignal,
    "timeout",
    (milliseconds) => {
      const signal = originalTimeout.call(globalThis.AbortSignal, milliseconds);
      if (milliseconds === warmLifetimeMs) {
        warmReady.resolve();
      }
      return signal;
    },
  );
  try {
    const candidate = peer.transport.warmOrigin(peer.origin);
    await peer.firstHandshake;
    peer.releaseHandshake();
    await Promise.all([peer.firstSecureConnection, warmReady.promise]);
    return candidate;
  } finally {
    timeoutObserver.mock.restore();
  }
}

test(
  "pre-warms TLS with zero HTTP bytes, adopts it on POST, and preserves socket reuse telemetry",
  { timeout: 5000 },
  async (t) => {
    const warmLifetimeMs = 4321;
    const pool = createRunnerDispatchPool({
      warmSocketLifetimeMs: warmLifetimeMs,
    });
    try {
      await withPeer(
        t.signal,
        async (peer) => {
          const { transport, origin } = peer;
          const { hostname, port } = new globalThis.URL(origin);
          const onConnected = ({ connectParams, socket }) => {
            if (
              connectParams.hostname === hostname &&
              String(connectParams.port) === port
            ) {
              assert.equal(socket.bytesWritten, 0);
            }
          };
          channel("undici:client:connected").subscribe(onConnected);
          t.after(() => {
            channel("undici:client:connected").unsubscribe(onConnected);
          });

          const candidate = await warmUntilReady(t, peer, warmLifetimeMs);
          assert.deepEqual(peer.requestPaths, []);
          assert.equal(peer.ports.length, 1);

          // Capture the Agent dispatcher so we can wait for keep-alive drain.
          const dispatchObserver = t.mock.method(Agent.prototype, "dispatch");
          let firstUrl;
          try {
            firstUrl = reserveObserved(peer, "first", t.signal, candidate);
          } finally {
            dispatchObserver.mock.restore();
          }
          const dispatcher = dispatchObserver.mock.calls[0]?.this;
          assert.ok(dispatcher, "Expected Fetch to use the Runner Agent");
          const reusable = waitForClientDrain(dispatcher, origin, t.signal);
          const [firstTiming] = await Promise.all([
            send(transport, firstUrl),
            reusable,
          ]);
          assert.equal(firstTiming?.connection, "first_use");
          assert.equal(firstTiming.warmOriginOutcome, "ready_hit");
          assert.equal(peer.ports.length, 1);
          assert.deepEqual(peer.bodyPorts, [peer.ports[0]]);

          // Calling warmOrigin while a free keep-alive socket exists is a no-op.
          assert.equal(transport.poolStats(origin).free, 1);
          const skipped = transport.warmOrigin(origin);
          const secondUrl = reserveObserved(peer, "second", t.signal, skipped);
          const secondTiming = await send(transport, secondUrl);
          assert.equal(secondTiming?.connection, "reused");
          assert.equal(secondTiming.warmOriginOutcome, undefined);
          assert.equal(secondTiming.warmCandidateState, undefined);
          assert.equal(peer.ports.length, 1);
          assert.deepEqual(peer.bodyPorts, [peer.ports[0], peer.ports[0]]);
          assert.deepEqual(
            peer.requestPaths,
            [firstUrl, secondUrl].map((url) => {
              return new globalThis.URL(url).pathname;
            }),
          );
        },
        pool,
      );
    } finally {
      await pool.destroy();
    }
  },
);

test(
  "hands a ready warm socket to a reserved POST and releases the body on it",
  { timeout: 5000 },
  async (t) => {
    const warmLifetimeMs = 4322;
    const pool = createRunnerDispatchPool({
      warmSocketLifetimeMs: warmLifetimeMs,
    });
    try {
      await withPeer(
        t.signal,
        async (peer) => {
          const { transport, origin } = peer;
          await warmUntilReady(t, peer, warmLifetimeMs);

          reserve(transport, "warm-then-reserve", origin, t.signal);
          await send(transport, origin);
          assert.equal(peer.ports.length, 1);
          assert.deepEqual(peer.bodyPorts, [peer.ports[0]]);
          assert.deepEqual(peer.bodies, [dispatchBody]);
        },
        pool,
      );
    } finally {
      await pool.destroy();
    }
  },
);

test(
  "adopts an in-flight warmOrigin TLS handshake without opening a second connection",
  { timeout: 5000 },
  async (t) => {
    const pool = createRunnerDispatchPool();
    try {
      await withPeer(
        t.signal,
        async (peer) => {
          const { transport, origin } = peer;
          const candidate = transport.warmOrigin(origin);
          await peer.firstHandshake;
          // Duplicate warmOrigin for the same origin while connecting is a no-op.
          transport.warmOrigin(origin);

          const url = reserveObserved(peer, "in-flight", t.signal, candidate);
          const post = send(transport, url);
          peer.releaseHandshake();
          const timing = await post;

          assert.equal(timing?.warmOriginOutcome, "connecting_hit");
          assert.equal(peer.ports.length, 1);
          assert.deepEqual(peer.bodyPorts, [peer.ports[0]]);
          assert.deepEqual(peer.bodies, [dispatchBody]);
        },
        pool,
      );
    } finally {
      await pool.destroy();
    }
  },
);

test(
  "expires unused warm sockets and recovers when a peer closes a ready warm socket",
  { timeout: 5000 },
  async (t) => {
    const expiringPool = createRunnerDispatchPool({ warmSocketLifetimeMs: 40 });
    try {
      await withPeer(
        t.signal,
        async (peer) => {
          const { transport, origin } = peer;
          const candidate = transport.warmOrigin(origin);
          await peer.firstHandshake;
          peer.releaseHandshake();
          await peer.firstSecureConnection;
          await peer.firstClosed;
          assert.deepEqual(peer.requestPaths, []);

          const url = reserveObserved(
            peer,
            "after-expiry",
            t.signal,
            candidate,
          );
          const timing = await send(transport, url);
          assert.equal(timing?.warmOriginOutcome, "miss_no_entry");
          assert.equal(timing.warmCandidateState, "expired");
          assert.equal(peer.ports.length, 2);
          assert.deepEqual(peer.bodyPorts, [peer.ports[1]]);
          assert.deepEqual(peer.requestPaths, [
            new globalThis.URL(url).pathname,
          ]);
        },
        expiringPool,
      );
    } finally {
      await expiringPool.destroy();
    }

    const peerCloseLifetimeMs = 4323;
    const peerClosePool = createRunnerDispatchPool({
      warmSocketLifetimeMs: peerCloseLifetimeMs,
    });
    try {
      await withPeer(
        t.signal,
        async (peer) => {
          const { transport } = peer;
          const candidate = await warmUntilReady(t, peer, peerCloseLifetimeMs);

          peer.closeFirstSocket();
          await peer.firstClosed;
          const url = reserveObserved(
            peer,
            "after-peer-close",
            t.signal,
            candidate,
          );
          const timing = await send(transport, url);
          assert.equal(timing?.warmOriginOutcome, "miss_no_entry");
          assert.equal(timing.warmCandidateState, "peer_closed");
          assert.equal(peer.ports.length, 2);
          assert.deepEqual(peer.bodyPorts, [peer.ports[1]]);
          assert.deepEqual(peer.requestPaths, [
            new globalThis.URL(url).pathname,
          ]);
        },
        peerClosePool,
      );
    } finally {
      await peerClosePool.destroy();
    }
  },
);

test(
  "attributes a cold POST when dispatch selects a different origin",
  { timeout: 5000 },
  async (t) => {
    const warmSocketLifetimeMs = 4325;
    const pool = createRunnerDispatchPool({ warmSocketLifetimeMs });
    try {
      await withPeer(
        t.signal,
        async (ranked) => {
          const candidate = await warmUntilReady(
            t,
            ranked,
            warmSocketLifetimeMs,
          );
          await withPeer(
            t.signal,
            async (target) => {
              target.releaseHandshake();
              const url = reserveObserved(
                target,
                "different-origin",
                t.signal,
                candidate,
              );
              const timing = await send(target.transport, url);
              assert.equal(timing?.warmOriginOutcome, "miss_no_entry");
              assert.equal(timing.warmCandidateState, "origin_mismatch");
              assert.deepEqual(target.bodies, [dispatchBody]);
              assert.deepEqual(ranked.requestPaths, []);
            },
            pool,
          );
        },
        pool,
      );
    } finally {
      await pool.destroy();
    }
  },
);

test(
  "caps concurrent warm origins and destroys in-flight and ready warm sockets on pool.destroy",
  { timeout: 5000 },
  async (t) => {
    const pool = createRunnerDispatchPool();
    const servers = [];
    const sockets = new Set();
    const connectionCounts = [];
    const handshakes = [];
    const closed = [];
    try {
      for (let i = 0; i < 5; i++) {
        const hs = Promise.withResolvers();
        const cl = Promise.withResolvers();
        connectionCounts.push(0);
        const server = createServer({ key, cert }, (_req, res) => {
          res.end();
        });
        server.on("connection", (socket) => {
          connectionCounts[i] += 1;
          sockets.add(socket);
          socket.once("close", () => {
            sockets.delete(socket);
            cl.resolve();
          });
        });
        server.once("secureConnection", () => {
          hs.resolve();
        });
        server.listen(0, "127.0.0.1");
        await once(server, "listening", { signal: t.signal });
        const address = server.address();
        assert.ok(address && typeof address !== "string");
        servers.push({
          server,
          origin: `https://localhost:${address.port}`,
        });
        handshakes.push(hs.promise);
        closed.push(cl.promise);
      }

      // Invalid, credentialed, and non-HTTPS origins are ignored without consuming capacity.
      pool.warmOrigin("not-a-url");
      pool.warmOrigin("http://localhost:80");
      pool.warmOrigin("https://user:secret@localhost:443");

      for (const { origin } of servers) {
        pool.warmOrigin(origin);
      }
      await Promise.all(handshakes.slice(0, 4));
      await pool.destroy();
      await Promise.all(closed.slice(0, 4));
      assert.deepEqual(connectionCounts, [1, 1, 1, 1, 0]);
    } finally {
      for (const { server } of servers) {
        const done = once(server, "close");
        server.close();
        for (const socket of sockets) {
          socket.destroy();
        }
        await done;
      }
    }

    // Also verify destroy() tears down an in-flight blocked handshake cleanly.
    const inFlightPool = createRunnerDispatchPool();
    try {
      await withPeer(
        t.signal,
        async (peer) => {
          peer.transport.warmOrigin(peer.origin);
          await peer.firstHandshake;
          await inFlightPool.destroy();
          await peer.firstClosed;
        },
        inFlightPool,
      );
    } finally {
      await inFlightPool.destroy();
    }
  },
);

test(
  "warms and adopts bracketed IPv6 HTTPS origins",
  { timeout: 5000 },
  async (t) => {
    const ipv6LifetimeMs = 4324;
    const ipv6Pool = createRunnerDispatchPool({
      warmSocketLifetimeMs: ipv6LifetimeMs,
    });
    const ipv6Transport = createRunnerDispatchTransport({
      ...ipv6Pool,
      observe() {},
    });
    const ipv6Ports = [];
    const ipv6BodyPorts = [];
    const ipv6Sockets = new Set();
    const ipv6Secure = Promise.withResolvers();
    const ipv6Server = createServer({ key, cert }, (req, res) => {
      req.resume();
      req.once("end", () => {
        ipv6BodyPorts.push(req.socket.remotePort ?? 0);
        res.end(JSON.stringify({ disposition: "accepted" }));
      });
    });
    ipv6Server.on("connection", (socket) => {
      ipv6Sockets.add(socket);
      socket.once("close", () => {
        ipv6Sockets.delete(socket);
      });
      ipv6Ports.push(socket.remotePort ?? 0);
    });
    ipv6Server.once("secureConnection", ipv6Secure.resolve);
    try {
      ipv6Server.listen(0, "::1");
      await once(ipv6Server, "listening", { signal: t.signal });
      const address = ipv6Server.address();
      assert.ok(address && typeof address !== "string");
      const ipv6Origin = `https://[::1]:${address.port}`;
      const ipv6WarmReady = Promise.withResolvers();
      const originalTimeout = globalThis.AbortSignal.timeout;
      const timeoutObserver = t.mock.method(
        globalThis.AbortSignal,
        "timeout",
        (milliseconds) => {
          const signal = originalTimeout.call(
            globalThis.AbortSignal,
            milliseconds,
          );
          if (milliseconds === ipv6LifetimeMs) {
            ipv6WarmReady.resolve();
          }
          return signal;
        },
      );
      try {
        ipv6Transport.warmOrigin(ipv6Origin);
        await Promise.all([ipv6Secure.promise, ipv6WarmReady.promise]);
      } finally {
        timeoutObserver.mock.restore();
      }
      await send(ipv6Transport, `${ipv6Origin}/ipv6`);
      assert.equal(ipv6Ports.length, 1);
      assert.deepEqual(ipv6BodyPorts, [ipv6Ports[0]]);
    } finally {
      await ipv6Pool.destroy();
      if (ipv6Server.listening) {
        const closedIpv6 = once(ipv6Server, "close");
        ipv6Server.close();
        for (const socket of ipv6Sockets) {
          socket.destroy();
        }
        await closedIpv6;
      }
    }
  },
);
