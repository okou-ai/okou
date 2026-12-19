import { generateKeyPairSync } from "node:crypto";
import { describe, expect, it } from "vitest";
import { connectNodeTunnelV3 } from "../client";
import { ByteStreamChannel } from "../mux";
import { startTunnelSession } from "../../session";
import { nodeTunnelFetch } from "../../http";

const encoder = new TextEncoder();

function makeEd25519EndpointId(): string {
  const { publicKey } = generateKeyPairSync("ed25519");
  const spki = publicKey.export({ format: "der", type: "spki" });
  return spki.subarray(spki.length - 32).toString("hex");
}

function frameJson(value: unknown): Uint8Array {
  const body = encoder.encode(JSON.stringify(value));
  const out = new Uint8Array(4 + body.byteLength);
  new DataView(out.buffer).setUint32(0, body.byteLength, false);
  out.set(body, 4);
  return out;
}

it("only accepts a clean FIN between complete control records", async () => {
  const frame = frameJson({ type: "opened" });
  for (const count of [0, 1, 4, frame.length - 1]) {
    const channel = new ByteStreamChannel({
      readable: new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(frame);
          controller.enqueue(frame.subarray(0, count));
          controller.close();
        },
      }),
      writable: new WritableStream<Uint8Array>(),
      abort() {},
      onClose() {},
    });
    await expect(channel.readControl()).resolves.toEqual({ type: "opened" });
    if (count === 0) await expect(channel.readControl()).resolves.toBeNull();
    else
      await expect(channel.readControl()).rejects.toMatchObject({
        code: "ERR_UNDER_READ",
      });
  }
});

describe("Tunnel v3 browser connector", () => {
  it("validates the endpoint and never redials after a bridge refusal", async () => {
    const endpointId = makeEd25519EndpointId();
    const wrongEndpointId = makeEd25519EndpointId();
    const nodeId = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
    const connect = {
      ticket: "signed-node-ticket",
      ticketExp: Math.floor(Date.now() / 1000) + 300,
      target: {
        nodeId,
        endpointId,
        relayUrls: ["https://wnam.relay.okou.site"],
        relayToken: "okr1.test.sig",
        directAddrs: [],
      },
    };

    await expect(
      connectNodeTunnelV3({
        connect,
        client: { kind: "web", version: "test" },
        signal: AbortSignal.timeout(5000),
      }),
    ).rejects.toMatchObject({
      name: "NodeTunnelError",
      code: "no_v3_transport",
    });

    const dialWithWelcomeEndpoint = (
      welcomeEndpointId: string | undefined,
      revision = 3,
    ) => {
      return () => {
        return Promise.resolve({
          link: {
            closed: new Promise<string>(() => {}),
            streamCount: 0,
            close() {},
            open() {
              let controller!: ReadableStreamDefaultController<Uint8Array>;
              const readable = new ReadableStream<Uint8Array>({
                start(c) {
                  controller = c;
                },
              });
              const writable = new WritableStream<Uint8Array>({
                write(frame) {
                  expect(
                    JSON.parse(new TextDecoder().decode(frame.subarray(4))),
                  ).toMatchObject({ type: "hello", versions: [3, 3] });
                  controller.enqueue(
                    frameJson({
                      type: "welcome",
                      version: revision,
                      nodeId,
                      kind: "standalone",
                      nodeVersion: "1.27.0",
                      services: ["svc:meta"],
                      limits: { maxStreams: 128 },
                      sessionId: "sess-wasm-1",
                      ticketExp: Math.floor(Date.now() / 1000) + 300,
                      endpointId: welcomeEndpointId,
                      transportPath: "relay",
                    }),
                  );
                },
              });
              return Promise.resolve(
                new ByteStreamChannel({
                  readable,
                  writable,
                  abort() {},
                  onClose() {},
                }),
              );
            },
          },
        });
      };
    };

    for (const [eid, revision, code] of [
      [endpointId, 2, "protocol_error"],
      [undefined, 3, "endpoint_mismatch"],
    ] as const) {
      await expect(
        connectNodeTunnelV3({
          connect,
          client: { kind: "web", version: "test" },
          signal: AbortSignal.timeout(5000),
          pureBrowserDialer: dialWithWelcomeEndpoint(eid, revision),
        }),
      ).rejects.toMatchObject({ code });
    }
    const result = await connectNodeTunnelV3({
      connect,
      client: { kind: "web", version: "test" },
      signal: AbortSignal.timeout(5000),
      pureBrowserDialer: dialWithWelcomeEndpoint(endpointId),
    });

    expect(result.transport).toBe("pure-browser-iroh");
    expect(result.session.welcome.endpointId).toBe(endpointId);
    result.session.close("done");

    const refusal = new Error("Local listener changed");
    await expect(
      connectNodeTunnelV3({
        connect,
        client: { kind: "web", version: "test" },
        signal: AbortSignal.timeout(5000),
        loopback: {
          dial: () => {
            return Promise.reject(refusal);
          },
        },
        pureBrowserDialer: dialWithWelcomeEndpoint(endpointId),
      }),
    ).rejects.toBe(refusal);

    await expect(
      connectNodeTunnelV3({
        connect,
        client: { kind: "web", version: "test" },
        signal: AbortSignal.timeout(5000),
        pureBrowserDialer: dialWithWelcomeEndpoint(wrongEndpointId),
      }),
    ).rejects.toMatchObject({
      name: "NodeTunnelError",
      code: "endpoint_mismatch",
    });
  });
});

describe("Tunnel v3 1-RTT pipelined stream open", () => {
  function makePipelinedSession(
    onDataStream: (opts: {
      received: Uint8Array[];
      enqueue: (chunk: Uint8Array) => void;
      close: () => void;
      error: (err: Error) => void;
    }) => void,
  ) {
    const nodeId = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
    const endpointId = makeEd25519EndpointId();
    let streamIdx = 0;

    return startTunnelSession(
      {
        closed: new Promise<string>(() => {}),
        streamCount: 0,
        close() {},
        open() {
          const idx = streamIdx;
          streamIdx += 1;
          let controller!: ReadableStreamDefaultController<Uint8Array>;
          const readable = new ReadableStream<Uint8Array>({
            start(c) {
              controller = c;
            },
          });
          const received: Uint8Array[] = [];
          const writable = new WritableStream<Uint8Array>({
            write(chunk) {
              received.push(chunk);
              if (idx === 0) {
                controller.enqueue(
                  frameJson({
                    type: "welcome",
                    version: 3,
                    nodeId,
                    kind: "standalone",
                    nodeVersion: "1.27.0",
                    services: ["svc:meta", "svc:fs"],
                    limits: { maxStreams: 128 },
                    sessionId: "sess-1rtt",
                    ticketExp: Math.floor(Date.now() / 1000) + 300,
                    endpointId,
                    transportPath: "direct",
                  }),
                );
              }
            },
            close() {
              if (idx > 0) {
                onDataStream({
                  received,
                  enqueue: (chunk) => {
                    controller.enqueue(chunk);
                  },
                  close: () => {
                    controller.close();
                  },
                  error: (err) => {
                    controller.error(err);
                  },
                });
              }
            },
          });
          return Promise.resolve(
            new ByteStreamChannel({
              readable,
              writable,
              abort() {},
              onClose() {},
            }),
          );
        },
      },
      {
        ticket: "signed-ticket",
        expectedEndpointId: endpointId,
        client: { kind: "web", version: "test" },
        expectedNodeId: nodeId,
        signal: AbortSignal.timeout(5000),
      },
    );
  }

  it("writes HTTP request bytes BEFORE the server sends Control::Opened (1-RTT)", async () => {
    let sawRequestBytesBeforeReply = false;
    const session = await makePipelinedSession(
      ({ received, enqueue, close }) => {
        // Server receives BOTH OpenPayload and HTTP/1.1 request bytes before
        // emitting a single byte back on the stream (proving true 1-RTT!).
        const all = Buffer.concat(received);
        const headerLen = all.readUInt32BE(0);
        const openPayload = JSON.parse(
          all.subarray(4, 4 + headerLen).toString("utf8"),
        ) as { target: string };
        const httpReq = all.subarray(4 + headerLen).toString("utf8");
        sawRequestBytesBeforeReply =
          openPayload.target === "svc:meta" &&
          httpReq.startsWith("GET /v1/meta HTTP/1.1\r\n");

        const body = JSON.stringify({ ok: true });
        enqueue(frameJson({ type: "opened" }));
        enqueue(
          encoder.encode(
            `HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n${body}`,
          ),
        );
        close();
      },
    );

    const response = await nodeTunnelFetch(session, "svc:meta", {
      method: "GET",
      path: "/v1/meta",
      ticket: "signed-ticket",
    });
    expect(sawRequestBytesBeforeReply).toBe(true);
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual({ ok: true });
    session.close("done");
  });

  it("keeps body bytes across split frame prefixes, coalesced OPEN and fragmented HTTP headers", async () => {
    const session = await makePipelinedSession(({ enqueue, close }) => {
      const opened = frameJson({ type: "opened" });
      enqueue(opened.subarray(0, 1));
      enqueue(
        Buffer.concat([
          opened.subarray(1),
          encoder.encode("HTTP/1.1 200 OK\r\nTransfer-En"),
        ]),
      );
      enqueue(
        encoder.encode("coding: chunked\r\nX-Empty:\r\nX-Name: okou\r\n\r"),
      );
      // Split chunk metadata and delimiters into reads with no body bytes.
      for (const byte of encoder.encode("\n3;id=1\r\nabc\r\n0\r\n\r\n")) {
        enqueue(Uint8Array.of(byte));
      }
      close();
    });
    const response = await nodeTunnelFetch(session, "svc:meta", {
      method: "GET",
      path: "/v1/meta",
      ticket: "ticket",
    });
    expect(response.headers.get("x-empty")).toBe("");
    expect(response.headers.get("x-name")).toBe("okou");
    await expect(response.text()).resolves.toBe("abc");
    session.close();
  });

  it.each([
    "Content-Length: 4\r\n\r\nabc",
    "Transfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n",
  ])("rejects incomplete HTTP bodies (%s)", async (partial) => {
    const session = await makePipelinedSession(({ enqueue, close }) => {
      enqueue(frameJson({ type: "opened" }));
      enqueue(encoder.encode("HTTP/1.1 200 OK\r\n" + partial));
      close();
    });
    const response = await nodeTunnelFetch(session, "svc:meta", {
      method: "GET",
      path: "/v1/meta",
      ticket: "ticket",
    });
    await expect(response.text()).rejects.toMatchObject({
      code: "protocol_error",
    });
    session.close();
  });

  it("preserves exact NodeTunnelError codes when pipelined open is rejected", async () => {
    const errorCodes = [
      "policy_denied",
      "ticket_invalid",
      "refused",
      "draining",
      "unauthorized",
    ] as const;

    for (const code of errorCodes) {
      const session = await makePipelinedSession(({ enqueue, close }) => {
        enqueue(
          frameJson({
            type: "error",
            code,
            message: `rejected with ${code}`,
          }),
        );
        close();
      });

      await expect(
        nodeTunnelFetch(session, "svc:meta", {
          method: "GET",
          path: "/v1/meta",
          ticket: "signed-ticket",
        }),
      ).rejects.toMatchObject({
        name: "NodeTunnelError",
        code,
        message: `rejected with ${code}`,
      });
      session.close("done");
    }
  });
});
