import assert from "node:assert/strict";
import { Buffer } from "node:buffer";
import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { channel } from "node:diagnostics_channel";
import { on, once } from "node:events";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { createServer } from "node:https";
import { registerHooks } from "node:module";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { gunzipSync } from "node:zlib";
import {
  createSecureContext,
  getCACertificates,
  setDefaultCACertificates,
} from "node:tls";

const axiomIngestHook = Symbol.for(
  "okou.test.runnerDispatchTransport.axiomIngest",
);
const axiomIngestListeners = new Set();
globalThis[axiomIngestHook] = (events) => {
  for (const listener of axiomIngestListeners) {
    listener(events);
  }
};
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (specifier === "@axiomhq/js") {
      const stub = [
        `const notify = globalThis[Symbol.for(${JSON.stringify(axiomIngestHook.description)})];`,
        "export class Axiom {",
        "  ingest(_dataset, events) { notify(Array.isArray(events) ? events : [events]); }",
        "  flush() { return Promise.resolve(); }",
        "}",
        "export class AxiomWithoutBatching extends Axiom {}",
      ].join("\n");
      return {
        shortCircuit: true,
        url: `data:text/javascript,${encodeURIComponent(stub)}`,
      };
    }
    return nextResolve(specifier, context);
  },
});

const dispatcherKeys = [
  Symbol.for("undici.globalDispatcher.1"),
  Symbol.for("undici.globalDispatcher.2"),
];
void globalThis.Request;
const nativeDispatchers = dispatcherKeys.map((key) => {
  return globalThis[key];
});
await import("../src/__tests__/global-setup-env.ts");
const {
  runnerDispatchHeaderTimings,
  runnerDispatchPath,
  withRunnerDispatchTransport,
} = await import("../src/signals/external/runner-dispatch-transport.ts");
const { gzipRunnerDispatchBody, postRunnerDispatch, runnerDispatchEncoding } =
  await import("../src/signals/external/runner-ingress.ts");
const { awaitWithSignal } = await import("../src/signals/utils.ts");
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
const dispatchPathPattern =
  /^\/runners\/([^/]+)\/control\/runs\/([^/]+)\/dispatch$/;

async function withPeer(signal, run, pool, reply) {
  const handshake = Promise.withResolvers();
  const secure = Promise.withResolvers();
  const firstClosed = Promise.withResolvers();
  const context = createSecureContext({ key, cert });
  const transport = pool ?? { request: globalThis.fetch };
  const sockets = new Set();
  const ports = [];
  const bodyPorts = [];
  const bodies = [];
  const requestPaths = [];
  const requestHeaders = [];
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
      requestHeaders.push({
        contentLength: request.headers["content-length"],
        transferEncoding: request.headers["transfer-encoding"],
        contentEncoding: request.headers["content-encoding"],
      });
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
        const match = dispatchPathPattern.exec(request.url ?? "");
        const accept = () => {
          response.end(
            JSON.stringify(
              match
                ? {
                    runnerId: match[1],
                    heartbeatGeneration: 1,
                    runId: match[2],
                    disposition: "accepted",
                  }
                : { disposition: "accepted" },
            ),
          );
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
        requestHeaders,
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

function captureDispatchEvents(t) {
  const events = [];
  const listener = (batch) => {
    for (const event of batch) {
      if (event.op_type === "api_dispatch_runner_post") {
        events.push(event);
      }
    }
  };
  axiomIngestListeners.add(listener);
  t.after(() => {
    axiomIngestListeners.delete(listener);
  });
  return events;
}

async function postObserved(
  peer,
  signal,
  { body = dispatchBody, bodyBytes, warmCandidate } = {},
) {
  const runnerId = randomUUID();
  const runId = randomUUID();
  const hostname = new globalThis.URL(peer.origin).host;
  const resolvedBodyBytes =
    bodyBytes ??
    (typeof body === "string"
      ? Buffer.byteLength(body, "utf8")
      : body.byteLength);
  const observation = await withRunnerDispatchTransport(peer.transport, () => {
    return postRunnerDispatch(
      {
        target: {
          runnerId,
          heartbeatGeneration: 1,
          hostname,
          reuse: { kind: "noPreference", reason: "firstRun" },
        },
        homeWaitUntil: undefined,
        runId,
        body,
        bodyBytes: resolvedBodyBytes,
        gzipEncodeMs: undefined,
        serviceToken: "vm0_official_test-secret",
        timeoutMs: 3000,
        firstRankedTarget: true,
        preparationTiming: undefined,
        warmCandidate,
        resolveFirstPostHandoff: undefined,
      },
      signal,
    );
  });
  assert.equal(observation, "accepted");
  return runnerDispatchPath(runnerId, runId);
}

async function send(transport, url) {
  const signal = globalThis.AbortSignal.timeout(3000);
  const response = await transport.request(url, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: dispatchBody,
    signal,
  });
  assert.deepEqual(await response.json(), { disposition: "accepted" });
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

test("measures header emission from the dispatch boundary", () => {
  const dispatchStartedAt = 25;
  assert.deepEqual(
    runnerDispatchHeaderTimings(
      { sentHeadersAt: 20, sendCount: 1 },
      dispatchStartedAt,
    ),
    {},
  );
  assert.deepEqual(
    runnerDispatchHeaderTimings(
      { sentHeadersAt: 30, sendCount: 1 },
      dispatchStartedAt,
    ),
    { api_send_headers_ms: 5 },
  );
  assert.deepEqual(
    runnerDispatchHeaderTimings(
      { sentHeadersAt: 30, sendCount: 2 },
      dispatchStartedAt,
    ),
    {},
  );
});

test("selects gzip encoding starting at 16 KiB", () => {
  assert.equal(runnerDispatchEncoding(16 * 1024 - 1), "identity");
  assert.equal(runnerDispatchEncoding(16 * 1024), "gzip");
});

test(
  "sends fixed Content-Length without chunked transfer encoding for identity and gzip dispatches",
  { timeout: 5000 },
  async (t) => {
    const events = captureDispatchEvents(t);
    const pool = createRunnerDispatchPool();
    try {
      await withPeer(
        t.signal,
        async (peer) => {
          peer.releaseHandshake();
          const plainBytes = Buffer.byteLength(dispatchBody, "utf8");
          await postObserved(peer, t.signal, {
            body: dispatchBody,
            bodyBytes: plainBytes,
          });

          const largeBody = JSON.stringify({
            prompt: "Repeated dispatch payload. ".repeat(1000),
          });
          const largeBytes = Buffer.byteLength(largeBody, "utf8");
          assert.equal(runnerDispatchEncoding(largeBytes), "gzip");
          const compressed = await gzipRunnerDispatchBody(
            largeBody,
            largeBytes,
          );
          assert.ok(compressed.bytes);
          await postObserved(peer, t.signal, {
            body: compressed.bytes,
            bodyBytes: largeBytes,
          });

          assert.deepEqual(peer.bodies, [dispatchBody, largeBody]);
          assert.deepEqual(peer.requestHeaders, [
            {
              contentLength: String(plainBytes),
              transferEncoding: undefined,
              contentEncoding: undefined,
            },
            {
              contentLength: String(compressed.bytes.byteLength),
              transferEncoding: undefined,
              contentEncoding: "gzip",
            },
          ]);
          assert.equal(events.length, 2);
          assert.equal(events[0]?.body_encoding, "identity");
          assert.equal(events[0]?.body_wire_bytes, plainBytes);
          assert.equal(events[1]?.body_encoding, "gzip");
          assert.equal(events[1]?.body_bytes, largeBytes);
          assert.equal(events[1]?.body_wire_bytes, compressed.bytes.byteLength);
        },
        pool,
      );
    } finally {
      await pool.destroy();
    }
  },
);

test(
  "retains and reuses HTTP/1.1 sockets with a 240-second idle timeout",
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
          let firstPost;
          try {
            firstPost = send(transport, origin);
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
            await Promise.all([firstPost, reusable]);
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
    const events = captureDispatchEvents(t);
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
          let firstPost;
          try {
            firstPost = postObserved(peer, t.signal, {
              warmCandidate: candidate,
            });
            // Let fetch dispatch through Agent synchronously before restoring.
            await Promise.resolve();
          } finally {
            dispatchObserver.mock.restore();
          }
          const dispatcher = dispatchObserver.mock.calls[0]?.this;
          assert.ok(dispatcher, "Expected Fetch to use the Runner Agent");
          const reusable = waitForClientDrain(dispatcher, origin, t.signal);
          const [firstPath] = await Promise.all([firstPost, reusable]);
          assert.equal(events[0]?.api_socket_use, "first_use");
          assert.equal(events[0]?.api_warm_origin_outcome, "ready_hit");
          assert.equal(typeof events[0]?.api_send_headers_ms, "number");
          assert.equal(peer.ports.length, 1);
          assert.deepEqual(peer.bodyPorts, [peer.ports[0]]);

          // Calling warmOrigin while a free keep-alive socket exists is a no-op.
          assert.equal(transport.poolStats(origin).free, 1);
          const skipped = transport.warmOrigin(origin);
          assert.equal(skipped?.state, "skipped_free");
          const secondPath = await postObserved(peer, t.signal, {
            warmCandidate: skipped,
          });
          assert.equal(events[1]?.api_socket_use, "reused");
          assert.equal(events[1]?.api_warm_origin_outcome, undefined);
          assert.equal(events[1]?.api_warm_candidate_state, undefined);
          assert.equal(peer.ports.length, 1);
          assert.deepEqual(peer.bodyPorts, [peer.ports[0], peer.ports[0]]);
          assert.deepEqual(peer.requestPaths, [firstPath, secondPath]);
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
    const events = captureDispatchEvents(t);
    const pool = createRunnerDispatchPool();
    try {
      await withPeer(
        t.signal,
        async (peer) => {
          const { transport, origin } = peer;
          const candidate = transport.warmOrigin(origin);
          await peer.firstHandshake;
          // Duplicate warmOrigin for the same origin while connecting is a no-op.
          assert.equal(transport.warmOrigin(origin), candidate);

          const post = postObserved(peer, t.signal, {
            warmCandidate: candidate,
          });
          peer.releaseHandshake();
          await post;

          assert.equal(events[0]?.api_warm_origin_outcome, "connecting_hit");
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
    const events = captureDispatchEvents(t);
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

          const path = await postObserved(peer, t.signal, {
            warmCandidate: candidate,
          });
          assert.equal(events[0]?.api_warm_origin_outcome, "miss_no_entry");
          assert.equal(events[0]?.api_warm_candidate_state, "expired");
          assert.equal(peer.ports.length, 2);
          assert.deepEqual(peer.bodyPorts, [peer.ports[1]]);
          assert.deepEqual(peer.requestPaths, [path]);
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
          const candidate = await warmUntilReady(t, peer, peerCloseLifetimeMs);

          peer.closeFirstSocket();
          await peer.firstClosed;
          const path = await postObserved(peer, t.signal, {
            warmCandidate: candidate,
          });
          assert.equal(events[1]?.api_warm_origin_outcome, "miss_no_entry");
          assert.equal(events[1]?.api_warm_candidate_state, "peer_closed");
          assert.equal(peer.ports.length, 2);
          assert.deepEqual(peer.bodyPorts, [peer.ports[1]]);
          assert.deepEqual(peer.requestPaths, [path]);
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
    const events = captureDispatchEvents(t);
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
              await postObserved(target, t.signal, {
                warmCandidate: candidate,
              });
              assert.equal(events[0]?.api_warm_origin_outcome, "miss_no_entry");
              assert.equal(
                events[0]?.api_warm_candidate_state,
                "origin_mismatch",
              );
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
        ipv6Pool.warmOrigin(ipv6Origin);
        await Promise.all([ipv6Secure.promise, ipv6WarmReady.promise]);
      } finally {
        timeoutObserver.mock.restore();
      }
      await send(ipv6Pool, `${ipv6Origin}/ipv6`);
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
