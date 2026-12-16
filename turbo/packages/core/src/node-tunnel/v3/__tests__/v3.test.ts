import { generateKeyPairSync, randomBytes, sign } from "node:crypto";
import { describe, expect, it } from "vitest";
import { openWebSocketBridgeLink, type WebSocketLike } from "../bridge-ws";
import {
  openWebTransportBridgeLink,
  type WebTransportLike,
} from "../bridge-wt";
import {
  PREFERRED_BRIDGE_STORAGE_KEY,
  connectNodeTunnelV3,
  isSafariBrowser,
} from "../client";
import {
  BRIDGE_DESCRIPTOR_DOMAIN,
  WS_CHALLENGE_DOMAIN,
  verifyBridgeDescriptor,
  verifyWsChallengeProof,
} from "../crypto";
import {
  ByteStreamChannel,
  MuxFrameType,
  decodeMuxFrame,
  encodeMuxFrame,
} from "../mux";
import { NodeTunnelError } from "../../session";

const encoder = new TextEncoder();

function makeEd25519Key() {
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  const spki = publicKey.export({ format: "der", type: "spki" });
  const endpointId = spki.subarray(spki.length - 32).toString("hex");
  return {
    endpointId,
    sign(message: string): string {
      return sign(null, Buffer.from(message, "utf8"), privateKey).toString(
        "base64url",
      );
    },
  };
}

function frameJson(value: unknown): Uint8Array {
  const body = encoder.encode(JSON.stringify(value));
  const out = new Uint8Array(4 + body.byteLength);
  new DataView(out.buffer).setUint32(0, body.byteLength, false);
  out.set(body, 4);
  return out;
}

class MemoryStorage {
  private readonly map = new Map<string, string>();
  getItem(key: string): string | null {
    return this.map.get(key) ?? null;
  }
  setItem(key: string, value: string): void {
    this.map.set(key, value);
  }
  removeItem(key: string): void {
    this.map.delete(key);
  }
}

describe("Tunnel v3 binary mux", () => {
  it("round-trips OPEN, DATA, FIN, RESET, WINDOW, and DGRAM frames", () => {
    const frames = [
      { type: MuxFrameType.OPEN, streamId: 1 } as const,
      {
        type: MuxFrameType.DATA,
        streamId: 7,
        payload: encoder.encode("hello-v3"),
      } as const,
      { type: MuxFrameType.FIN, streamId: 7 } as const,
      {
        type: MuxFrameType.RESET,
        streamId: 9,
        reason: "policy_denied",
      } as const,
      { type: MuxFrameType.WINDOW, streamId: 7, credit: 262_144 } as const,
      {
        type: MuxFrameType.DGRAM,
        payload: new Uint8Array([1, 2, 3, 4]),
      } as const,
    ];

    for (const frame of frames) {
      const encoded = encodeMuxFrame(frame);
      const decoded = decodeMuxFrame(encoded);
      expect(decoded).toEqual(frame);
    }
  });

  it("rejects truncated and invalid mux frames", () => {
    expect(() => {
      decodeMuxFrame(new Uint8Array(8));
    }).toThrow(/Truncated/u);
    expect(() => {
      decodeMuxFrame(new Uint8Array([1, 0, 0, 0, 0, 0, 0, 0, 0]));
    }).toThrow(/Invalid OPEN/u);
    expect(() => {
      decodeMuxFrame(new Uint8Array([99, 0, 0, 0, 1, 0, 0, 0, 0]));
    }).toThrow(/Unknown mux frame/u);
  });
});

describe("Tunnel v3 Ed25519 crypto verification", () => {
  it("verifies signed bridge descriptors and WS challenge proofs with WebCrypto", async () => {
    const key = makeEd25519Key();
    const wtCertSha256 = randomBytes(32).toString("base64url");
    const wtCertExp = Math.floor(Date.now() / 1000) + 86_400;
    const bridgeSig = key.sign(
      `${BRIDGE_DESCRIPTOR_DOMAIN}\n${key.endpointId}\n44301\n44302\n${wtCertSha256}\n${wtCertExp}`,
    );

    expect(
      await verifyBridgeDescriptor({
        localEndpointId: key.endpointId,
        wtPort: 44301,
        wsPort: 44302,
        wtCertSha256,
        wtCertExp,
        bridgeSig,
      }),
    ).toBe(true);

    // Tampered port fails verification
    expect(
      await verifyBridgeDescriptor({
        localEndpointId: key.endpointId,
        wtPort: 44399,
        wsPort: 44302,
        wtCertSha256,
        wtCertExp,
        bridgeSig,
      }),
    ).toBe(false);

    const nonce = randomBytes(32).toString("base64url");
    const origin = "https://app.okou.ai";
    const proof = key.sign(
      `${WS_CHALLENGE_DOMAIN}\n${key.endpointId}\n44302\n${origin}\n${nonce}`,
    );
    expect(
      await verifyWsChallengeProof({
        localEndpointId: key.endpointId,
        wsPort: 44302,
        origin,
        nonce,
        signature: proof,
      }),
    ).toBe(true);
    expect(
      await verifyWsChallengeProof({
        localEndpointId: key.endpointId,
        wsPort: 44302,
        origin: "https://evil.okou.app",
        nonce,
        signature: proof,
      }),
    ).toBe(false);
  });
});

describe("Tunnel v3 WebSocket bridge client security", () => {
  it("aborts BEFORE sending bridgeToken when the Ed25519 challenge proof is tampered", async () => {
    const localKey = makeEd25519Key();
    const attackerKey = makeEd25519Key();
    const targetKey = makeEd25519Key();
    const sentMessages: (string | Uint8Array)[] = [];

    class FakeTamperedWs implements WebSocketLike {
      binaryType = "arraybuffer";
      readyState = 1;
      private readonly listeners = new Map<
        string,
        ((event: { data?: unknown; reason?: string }) => void)[]
      >();

      constructor(_url: string) {
        queueMicrotask(() => {
          this.emit("open", {});
        });
      }

      addEventListener(
        type: "open" | "close" | "error" | "message",
        listener: (event: { data?: unknown; reason?: string }) => void,
      ) {
        const list = this.listeners.get(type) ?? [];
        list.push(listener);
        this.listeners.set(type, list);
      }

      emit(type: string, event: { data?: unknown; reason?: string }) {
        for (const fn of this.listeners.get(type) ?? []) fn(event);
      }

      send(data: string | Uint8Array<ArrayBuffer>) {
        sentMessages.push(data);
        if (typeof data === "string") {
          const parsed = JSON.parse(data) as { type: string; nonce?: string };
          if (parsed.type === "challenge" && parsed.nonce) {
            // Attacker signs with wrong key while claiming localKey.endpointId
            const badSig = attackerKey.sign(
              `${WS_CHALLENGE_DOMAIN}\n${localKey.endpointId}\n51234\nhttps://app.okou.ai\n${parsed.nonce}`,
            );
            queueMicrotask(() => {
              this.emit("message", {
                data: JSON.stringify({
                  type: "proof",
                  endpointId: localKey.endpointId,
                  signature: badSig,
                }),
              });
            });
          }
        }
      }

      close(_code?: number, reason?: string) {
        this.readyState = 3;
        this.emit("close", { reason });
      }
    }

    await expect(
      openWebSocketBridgeLink({
        wsPort: 51234,
        localEndpointId: localKey.endpointId,
        bridgeToken: "SECRET_BRIDGE_TOKEN_MUST_NOT_LEAK",
        expectedTargetEndpointId: targetKey.endpointId,
        origin: "https://app.okou.ai",
        signal: AbortSignal.timeout(5000),
        WebSocketImpl: FakeTamperedWs,
      }),
    ).rejects.toMatchObject({ code: "bridge_identity_invalid" });

    // Only the initial challenge was sent; bridgeToken was NEVER transmitted.
    expect(sentMessages).toHaveLength(1);
    expect(JSON.stringify(sentMessages)).not.toContain(
      "SECRET_BRIDGE_TOKEN_MUST_NOT_LEAK",
    );
  });
});

describe("Tunnel v3 WebTransport bridge & 2-path connector", () => {
  it("detects Safari vs Chrome user agents accurately", () => {
    expect(
      isSafariBrowser(
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.4 Safari/605.1.15",
      ),
    ).toBe(true);
    expect(
      isSafariBrowser(
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
      ),
    ).toBe(false);
  });

  it("connects via pinned WebTransport bridge, verifies auth stream, and completes Tunnel Hello/Welcome", async () => {
    const localKey = makeEd25519Key();
    const targetKey = makeEd25519Key();
    const nodeId = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
    const wtCertSha256 = randomBytes(32).toString("base64url");
    const wtCertExp = Math.floor(Date.now() / 1000) + 86_400;
    const bridgeSig = localKey.sign(
      `${BRIDGE_DESCRIPTOR_DOMAIN}\n${localKey.endpointId}\n54321\n54322\n${wtCertSha256}\n${wtCertExp}`,
    );

    let capturedCertHashLen = 0;
    let streamIndex = 0;

    class FakeWebTransport implements WebTransportLike {
      readonly ready = Promise.resolve();
      readonly closed = new Promise<void>(() => {});

      constructor(
        _url: string,
        opts?: {
          readonly serverCertificateHashes?: readonly {
            readonly algorithm: "sha-256";
            readonly value: BufferSource;
          }[];
        },
      ) {
        const hash = opts?.serverCertificateHashes?.[0]?.value;
        capturedCertHashLen =
          hash && "byteLength" in hash ? hash.byteLength : 0;
      }

      createBidirectionalStream() {
        const current = streamIndex;
        streamIndex += 1;
        let controller!: ReadableStreamDefaultController<Uint8Array>;
        const readable = new ReadableStream<Uint8Array>({
          start(c) {
            controller = c;
          },
        });
        const chunks: Uint8Array[] = [];
        const writable = new WritableStream<Uint8Array>({
          write(chunk) {
            chunks.push(chunk);
            if (current === 1) {
              // Control stream: respond to Hello with Welcome carrying endpointId
              controller.enqueue(
                frameJson({
                  type: "welcome",
                  version: 2,
                  nodeId,
                  kind: "standalone",
                  nodeVersion: "1.27.0",
                  services: ["svc:meta", "svc:fs"],
                  limits: { maxStreams: 128 },
                  sessionId: "sess-wt-1",
                  ticketExp: Math.floor(Date.now() / 1000) + 300,
                  endpointId: targetKey.endpointId,
                  transportPath: "direct",
                }),
              );
            }
          },
          close() {
            if (current === 0) {
              // Auth stream reply
              controller.enqueue(
                frameJson({
                  ok: true,
                  targetEndpointId: targetKey.endpointId,
                  path: "direct",
                  remoteAddr: "127.0.0.1:40000",
                  rttMs: 1,
                }),
              );
              controller.close();
            }
          },
        });
        return Promise.resolve({ readable, writable });
      }

      close() {}
    }

    const storage = new MemoryStorage();
    const result = await connectNodeTunnelV3({
      connect: {
        ticket: "signed-node-ticket",
        ticketExp: Math.floor(Date.now() / 1000) + 300,
        target: {
          nodeId,
          endpointId: targetKey.endpointId,
          relayUrls: [],
          directAddrs: ["127.0.0.1:40000"],
        },
        localBridges: [
          // Tampered candidate MUST be ignored
          {
            hostId: "11111111-1111-4111-8111-111111111111",
            hostName: "Tampered",
            localEndpointId: localKey.endpointId,
            wtPort: 59999,
            wsPort: 59998,
            wtCertSha256,
            wtCertExp,
            bridgeSig: "invalid-signature",
            bridgeToken: "tok-bad",
          },
          {
            hostId: "22222222-2222-4222-8222-222222222222",
            hostName: "My Mac",
            localEndpointId: localKey.endpointId,
            wtPort: 54321,
            wsPort: 54322,
            wtCertSha256,
            wtCertExp,
            bridgeSig,
            bridgeToken: "tok-good",
          },
        ],
      },
      client: { kind: "web", version: "test" },
      signal: AbortSignal.timeout(5000),
      preferWebTransport: true,
      storage,
      WebTransportImpl: FakeWebTransport,
    });

    expect(capturedCertHashLen).toBe(32);
    expect(result.transport).toBe("local-bridge-wt");
    expect(result.bridgeHostId).toBe("22222222-2222-4222-8222-222222222222");
    expect(result.bridgeInfo?.path).toBe("direct");
    expect(result.session.welcome.endpointId).toBe(targetKey.endpointId);
    expect(storage.getItem(PREFERRED_BRIDGE_STORAGE_KEY)).toBe(
      "22222222-2222-4222-8222-222222222222",
    );
    result.session.close("done");
  });

  it("uses Path 2 pureBrowserDialer when no local bridge is available, and errors cleanly otherwise", async () => {
    const targetKey = makeEd25519Key();
    const nodeId = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
    const connect = {
      ticket: "signed-node-ticket",
      ticketExp: Math.floor(Date.now() / 1000) + 300,
      target: {
        nodeId,
        endpointId: targetKey.endpointId,
        relayUrls: ["https://relay.okou.ai"],
        directAddrs: [],
      },
      localBridges: [],
    };

    await expect(
      connectNodeTunnelV3({
        connect,
        client: { kind: "web", version: "test" },
        signal: AbortSignal.timeout(5000),
        storage: null,
      }),
    ).rejects.toBeInstanceOf(NodeTunnelError);

    const result = await connectNodeTunnelV3({
      connect,
      client: { kind: "web", version: "test" },
      signal: AbortSignal.timeout(5000),
      storage: null,
      pureBrowserDialer: () => {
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
                write() {
                  controller.enqueue(
                    frameJson({
                      type: "welcome",
                      version: 2,
                      nodeId,
                      kind: "standalone",
                      nodeVersion: "1.27.0",
                      services: ["svc:meta"],
                      limits: { maxStreams: 128 },
                      sessionId: "sess-wasm-1",
                      ticketExp: Math.floor(Date.now() / 1000) + 300,
                      endpointId: targetKey.endpointId,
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
      },
    });

    expect(result.transport).toBe("pure-browser-iroh");
    expect(result.bridgeHostId).toBeNull();
    expect(result.session.welcome.endpointId).toBe(targetKey.endpointId);
    result.session.close("done");
  });

  it("rejects WebTransport bridge if targetEndpointId does not match expected", async () => {
    const expectedKey = makeEd25519Key();
    const wrongKey = makeEd25519Key();
    const wtCertSha256 = randomBytes(32).toString("base64url");

    class WrongTargetWt implements WebTransportLike {
      readonly ready = Promise.resolve();
      readonly closed = new Promise<void>(() => {});
      createBidirectionalStream() {
        let controller!: ReadableStreamDefaultController<Uint8Array>;
        const readable = new ReadableStream<Uint8Array>({
          start(c) {
            controller = c;
          },
        });
        const writable = new WritableStream<Uint8Array>({
          close() {
            controller.enqueue(
              frameJson({
                ok: true,
                targetEndpointId: wrongKey.endpointId,
                path: "direct",
                remoteAddr: null,
                rttMs: 1,
              }),
            );
            controller.close();
          },
        });
        return Promise.resolve({ readable, writable });
      }
      close() {}
    }

    await expect(
      openWebTransportBridgeLink({
        wtPort: 54321,
        wtCertSha256,
        bridgeToken: "tok",
        expectedTargetEndpointId: expectedKey.endpointId,
        signal: AbortSignal.timeout(5000),
        WebTransportImpl: WrongTargetWt,
      }),
    ).rejects.toMatchObject({ code: "endpoint_mismatch" });
  });
});
