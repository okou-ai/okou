import {
  createHmac,
  generateKeyPairSync,
  randomBytes,
  sign,
} from "node:crypto";
import { ReadableStream } from "node:stream/web";
import { describe, expect, it, type TestContext } from "vitest";

import { blake3DeriveKey, blake3Hash } from "../iroh/blake3";
import {
  bytesToHex,
  canonicalizeRelayUrl,
  challengeMessageToSign,
  decodeClientAuth,
  decodeClientFrame,
  encodeEndpointGone,
  encodeHealth,
  encodePing,
  encodePong,
  encodeRelayToClientDatagrams,
  encodeRestarting,
  encodeServerChallenge,
  encodeServerConfirmsAuth,
  encodeServerDeniesAuth,
  encodeStatus,
  FrameType,
  hexToBytes,
  IROH_PROTOCOL_V1,
  IROH_PROTOCOL_V2,
  IROH_PROTOCOL_V3,
  IrohStatus,
  MAX_PACKET_SIZE,
  NO_CONTENT_CHALLENGE_HEADER,
  NO_CONTENT_RESPONSE_HEADER,
  offeredProtocolVersions,
  selectProtocolVersion,
  type IrohProtocolVersion,
} from "../iroh/protocol";
import { useRelay } from "./relay";

const UTF8_ENCODER = new TextEncoder();
const UTF8_DECODER = new TextDecoder();

function stripHex(hex: string): string {
  return hex.replaceAll(/\s+/gu, "").toLowerCase();
}

function makeEd25519Identity() {
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  const spki = publicKey.export({ format: "der", type: "spki" });
  const rawPub = new Uint8Array(spki.subarray(spki.length - 32));
  return {
    publicKey: rawPub,
    endpointIdHex: bytesToHex(rawPub),
    signBytes(message: Uint8Array): Uint8Array {
      return new Uint8Array(sign(null, message, privateKey));
    },
  };
}

function encodeClientAuthFrame(
  publicKey: Uint8Array,
  signature: Uint8Array,
): Uint8Array {
  const frame = new Uint8Array(1 + 32 + 1 + 64);
  frame[0] = FrameType.ClientAuth;
  frame.set(publicKey, 1);
  frame[33] = 64;
  frame.set(signature, 34);
  return frame;
}

function encodeClientDatagramFrame(
  dstEndpointId: Uint8Array,
  ecnByte: number,
  segmentSize: number | null,
  contents: Uint8Array,
): Uint8Array {
  const isBatch = segmentSize !== null;
  const headerLen = 1 + 32 + 1 + (isBatch ? 2 : 0);
  const frame = new Uint8Array(headerLen + contents.byteLength);
  frame[0] = isBatch
    ? FrameType.ClientToRelayDatagramBatch
    : FrameType.ClientToRelayDatagram;
  frame.set(dstEndpointId, 1);
  frame[33] = ecnByte;
  if (isBatch) {
    frame[34] = (segmentSize >>> 8) & 0xff;
    frame[35] = segmentSize & 0xff;
  }
  frame.set(contents, headerLen);
  return frame;
}

function signedControlUrl(
  origin: URL,
  pathname: "/v1/iroh/admit" | "/v1/iroh/revoke",
  body: string,
  secretHex: string,
  expOffsetSeconds = 60,
): string {
  const exp = String(Math.floor(Date.now() / 1000) + expOffsetSeconds);
  const sig = createHmac("sha256", Buffer.from(secretHex, "hex"))
    .update(`iroh-admit-v1:${pathname}:${exp}:${body}`)
    .digest("base64url");
  const url = new URL(pathname, origin);
  url.search = new URLSearchParams({ exp, sig }).toString();
  return url.href;
}

async function admitEndpoints(
  origin: URL,
  secretHex: string,
  endpointIds: readonly string[],
  ttlSeconds = 3600,
): Promise<Response> {
  const exp = Math.floor(Date.now() / 1000) + ttlSeconds;
  const body = JSON.stringify({ endpointIds, exp });
  return fetch(signedControlUrl(origin, "/v1/iroh/admit", body, secretHex), {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body,
  });
}

async function revokeEndpoint(
  origin: URL,
  secretHex: string,
  endpointId: string,
): Promise<Response> {
  const body = JSON.stringify({ endpointId });
  return fetch(signedControlUrl(origin, "/v1/iroh/revoke", body, secretHex), {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body,
  });
}

interface ObservedSocket {
  readonly ws: WebSocket;
  readonly protocol: string;
  nextBytes(timeoutMs?: number): Promise<Uint8Array>;
  expectNoMessage(waitMs?: number): Promise<void>;
  readonly closed: Promise<{ code: number; reason: string }>;
}

async function openRelaySocket(
  context: TestContext,
  origin: URL,
  protocols: string | string[],
): Promise<ObservedSocket> {
  const endpoint = new URL("/relay", origin);
  endpoint.protocol = endpoint.protocol === "https:" ? "wss:" : "ws:";
  const ws = new WebSocket(endpoint.href, protocols);
  ws.binaryType = "arraybuffer";
  context.onTestFinished(() => {
    if (
      ws.readyState === WebSocket.OPEN ||
      ws.readyState === WebSocket.CONNECTING
    ) {
      ws.close();
    }
  });
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      ws.addEventListener("message", (event: MessageEvent) => {
        if (event.data instanceof ArrayBuffer) {
          controller.enqueue(new Uint8Array(event.data));
        }
      });
      const closeStream = () => {
        try {
          controller.close();
        } catch {
          // Stream already closed.
        }
      };
      ws.addEventListener("close", closeStream);
      ws.addEventListener("error", closeStream);
    },
  });
  const reader = stream.getReader();
  const closed = new Promise<{ code: number; reason: string }>((resolve) => {
    ws.addEventListener("close", ({ code, reason }) => {
      resolve({ code, reason });
    });
  });

  await new Promise<void>((resolve, reject) => {
    ws.addEventListener(
      "open",
      () => {
        resolve();
      },
      { once: true },
    );
    ws.addEventListener(
      "error",
      () => {
        reject(new Error("Relay WebSocket upgrade failed"));
      },
      { once: true },
    );
  });

  let pendingRead: ReturnType<typeof reader.read> | null = null;
  async function nextBytes(timeoutMs = 3000): Promise<Uint8Array> {
    const read = pendingRead ?? reader.read();
    pendingRead = null;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const timeout = new Promise<never>((_resolve, reject) => {
      timer = setTimeout(() => {
        reject(new Error(`Timed out waiting for relay frame (${timeoutMs}ms)`));
      }, timeoutMs);
    });
    try {
      const result = await Promise.race([read, timeout]);
      if (result.done) {
        throw new Error("Relay WebSocket closed before expected frame");
      }
      return result.value;
    } finally {
      if (timer !== undefined) {
        clearTimeout(timer);
      }
    }
  }

  async function expectNoMessage(waitMs = 150): Promise<void> {
    const read = pendingRead ?? reader.read();
    pendingRead = read;
    const marker = Symbol("timeout");
    const outcome = await Promise.race([
      read,
      new Promise<typeof marker>((resolve) => {
        setTimeout(() => {
          resolve(marker);
        }, waitMs);
      }),
    ]);
    if (outcome !== marker) {
      pendingRead = null;
      if (!outcome.done) {
        throw new Error(
          `Expected no message, but received ${outcome.value.byteLength} bytes (tag 0x${(outcome.value[0] ?? 0).toString(16)})`,
        );
      }
    }
  }

  return {
    ws,
    protocol: ws.protocol ?? "",
    nextBytes,
    expectNoMessage,
    closed,
  };
}

async function authenticateClient(
  context: TestContext,
  origin: URL,
  identity: ReturnType<typeof makeEd25519Identity>,
  options: {
    protocols?: string | string[];
    canonicalUrlForV3?: string | null;
    expectSuccess?: boolean;
  } = {},
) {
  const protocols = options.protocols ?? [
    IROH_PROTOCOL_V3,
    IROH_PROTOCOL_V2,
    IROH_PROTOCOL_V1,
  ];
  const client = await openRelaySocket(context, origin, protocols);
  const challengeFrame = await client.nextBytes();
  expect(challengeFrame[0]).toBe(FrameType.ServerChallenge);
  expect(challengeFrame.byteLength).toBe(17);
  const challenge = challengeFrame.subarray(1, 17);

  const isV3 = client.protocol === IROH_PROTOCOL_V3;
  const canonicalUrl = isV3
    ? (options.canonicalUrlForV3 ?? canonicalizeRelayUrl(origin.href))
    : null;
  const toSign = challengeMessageToSign(challenge, canonicalUrl);
  const signature = identity.signBytes(toSign);
  client.ws.send(encodeClientAuthFrame(identity.publicKey, signature));

  const reply = await client.nextBytes();
  if (options.expectSuccess !== false) {
    expect(reply).toEqual(encodeServerConfirmsAuth());
  }
  return { client, reply };
}

describe("BLAKE3 derive_key and hash", () => {
  it("matches official BLAKE3 test vectors across single-block, multi-block, and multi-chunk inputs", () => {
    expect(bytesToHex(blake3Hash(new Uint8Array(0)))).toBe(
      "af1349b9f5f9a1a6a0404dea36dcc9499bcb25c9adc112b7cc9a93cae41f3262",
    );
    expect(bytesToHex(blake3Hash(UTF8_ENCODER.encode("abc")))).toBe(
      "6437b3ac38465133ffb63b75273a8db548c558465d79db03fd359c6cd5bd9d85",
    );

    const paint = (len: number) => {
      const buf = new Uint8Array(len);
      for (let i = 0; i < len; i += 1) {
        buf[i] = i % 251;
      }
      return buf;
    };
    // Ground-truth vectors verified directly against Rust `blake3 1.8.9`:
    expect(bytesToHex(blake3Hash(paint(64)))).toBe(
      "4eed7141ea4a5cd4b788606bd23f46e212af9cacebacdc7d1f4c6dc7f2511b98",
    );
    expect(bytesToHex(blake3Hash(paint(65)))).toBe(
      "de1e5fa0be70df6d2be8fffd0e99ceaa8eb6e8c93a63f2d8d1c30ecb6b263dee",
    );
    expect(bytesToHex(blake3Hash(paint(1024)))).toBe(
      "42214739f095a406f3fc83deb889744ac00df831c10daa55189b5d121c855af7",
    );
    expect(bytesToHex(blake3Hash(paint(1025)))).toBe(
      "d00278ae47eb27b34faecf67b4fe263f82d5412916c1ffd97c8cb7fb814b8444",
    );
    expect(bytesToHex(blake3Hash(paint(2048)))).toBe(
      "e776b6028c7cd22a4d0ba182a8bf62205d2ef576467e838ed6f2529b85fba24a",
    );
    expect(bytesToHex(blake3Hash(paint(2049)))).toBe(
      "5f4d72f40d7a5f82b15ca2b2e44b1de3c2ef86c426c95c1af0b6879522563030",
    );
    expect(bytesToHex(blake3Hash(paint(3073)))).toBe(
      "7124b49501012f81cc7f11ca069ec9226cecb8a2c850cfe644e327d22d3e1cd3",
    );

    expect(
      bytesToHex(
        blake3DeriveKey(
          "BLAKE3 2019-12-27 16:29:52 test vectors context",
          paint(0),
        ),
      ),
    ).toBe("2cc39783c223154fea8dfb7c1b1660f2ac2dcbd1c1de8277b0b0dd39b7e50d7d");
    expect(
      bytesToHex(
        blake3DeriveKey(
          "BLAKE3 2019-12-27 16:29:52 test vectors context",
          paint(1025),
        ),
      ),
    ).toBe("effaa245f065fbf82ac186839a249707c3bddf6d3fdda22d1b95a3c970379bcb");
    expect(
      bytesToHex(
        blake3DeriveKey(
          "BLAKE3 2019-12-27 16:29:52 test vectors context",
          paint(2048),
        ),
      ),
    ).toBe("7b2945cb4fef70885cc5d78a87bf6f6207dd901ff239201351ffac04e1088a23");
    expect(
      bytesToHex(
        blake3DeriveKey(
          "BLAKE3 2019-12-27 16:29:52 test vectors context",
          paint(3073),
        ),
      ),
    ).toBe("72613c9ec9ff7e40f8f5c173784c532ad852e827dba2bf85b2ab4b76f7079081");

    // Exact iroh-relay v3 URL-bound challenge digest verified against Rust `blake3 1.8.9`:
    expect(
      bytesToHex(
        challengeMessageToSign(
          new Uint8Array(16).fill(0x11),
          "https://okou-pipe-preview-pr-57192.vm0.workers.dev/",
        ),
      ),
    ).toBe("4af85ceab6484211f7633d0b98d8eebeee514d013756ea390dc7101db7a22a04");
  });
});

describe("iroh-relay 1.7.0 protocol wire format snapshots", () => {
  it("canonicalizes relay URLs identically to iroh_base::RelayUrl::signature_canonical", () => {
    const cases: readonly (readonly [string, string])[] = [
      ["https://relay.example.com", "https://relay.example.com/"],
      ["wss://Relay.Example.COM.:443/", "https://relay.example.com/"],
      [`${"ws"}://relay.example.com:80`, "http://relay.example.com/"],
      [
        "https://user:pw@relay.example.com/a?q=1#f",
        "https://relay.example.com/a/",
      ],
      [
        "https://relay.example.com:8443/a/",
        "https://relay.example.com:8443/a/",
      ],
      ["https://Bücher.example/", "https://xn--bcher-kva.example/"],
      ["http://[0:0::1]:3340/", "http://[::1]:3340/"],
    ];
    for (const [input, expected] of cases) {
      expect(canonicalizeRelayUrl(input), input).toBe(expected);
    }
    for (const invalid of [
      "https://./",
      "https://relay.example.com../",
      "foo://relay.example.com/",
      "not-a-url",
    ]) {
      expect(canonicalizeRelayUrl(invalid), invalid).toBeNull();
    }
  });

  it("matches upstream iroh-relay-1.7.0/src/protos/relay.rs byte-for-byte frame snapshots", () => {
    // Public key corresponding to SecretKey::from_bytes(&[42u8; 32]) in iroh-relay tests.
    const clientPub = hexToBytes(
      "197f6b23e16c8532c6abc838facd5ea789be0c76b2920334039bfa8b3d368d61",
    );
    expect(clientPub).not.toBeNull();
    if (!clientPub) return;
    const hello = UTF8_ENCODER.encode("Hello World!");
    const pingData = new Uint8Array(8).fill(42);

    expect(bytesToHex(encodeHealth("Hello? Yes this is dog."))).toBe(
      stripHex(
        "0b 48 65 6c 6c 6f 3f 20 59 65 73 20 74 68 69 73 20 69 73 20 64 6f 67 2e",
      ),
    );
    expect(bytesToHex(encodeEndpointGone(clientPub))).toBe(
      stripHex(
        "08 19 7f 6b 23 e1 6c 85 32 c6 ab c8 38 fa cd 5e a7 89 be 0c 76 b2 92 03 34 03 9b fa 8b 3d 36 8d 61",
      ),
    );
    expect(bytesToHex(encodePing(pingData))).toBe(
      stripHex("09 2a 2a 2a 2a 2a 2a 2a 2a"),
    );
    expect(bytesToHex(encodePong(pingData))).toBe(
      stripHex("0a 2a 2a 2a 2a 2a 2a 2a 2a"),
    );
    expect(
      bytesToHex(encodeRelayToClientDatagrams(clientPub, 3, 6, hello)),
    ).toBe(
      stripHex(
        "07 19 7f 6b 23 e1 6c 85 32 c6 ab c8 38 fa cd 5e a7 89 be 0c 76 b2 92 03 34 03 9b fa 8b 3d 36 8d 61 03 00 06 48 65 6c 6c 6f 20 57 6f 72 6c 64 21",
      ),
    );
    expect(
      bytesToHex(encodeRelayToClientDatagrams(clientPub, 3, null, hello)),
    ).toBe(
      stripHex(
        "06 19 7f 6b 23 e1 6c 85 32 c6 ab c8 38 fa cd 5e a7 89 be 0c 76 b2 92 03 34 03 9b fa 8b 3d 36 8d 61 03 48 65 6c 6c 6f 20 57 6f 72 6c 64 21",
      ),
    );
    expect(bytesToHex(encodeRestarting(10, 20))).toBe(
      stripHex("0c 00 00 00 0a 00 00 00 14"),
    );
    expect(bytesToHex(encodeStatus(IrohStatus.SameEndpointIdConnected))).toBe(
      stripHex("0d 01"),
    );
    expect(bytesToHex(encodeStatus(IrohStatus.RateLimited))).toBe(
      stripHex("0d 02"),
    );

    const decodedBatch = decodeClientFrame(
      hexToBytes(
        stripHex(
          "05 19 7f 6b 23 e1 6c 85 32 c6 ab c8 38 fa cd 5e a7 89 be 0c 76 b2 92 03 34 03 9b fa 8b 3d 36 8d 61 03 00 06 48 65 6c 6c 6f 20 57 6f 72 6c 64 21",
        ),
      )!,
    );
    expect(decodedBatch.ok).toBe(true);
    if (decodedBatch.ok && decodedBatch.frame.kind === "datagrams") {
      expect(bytesToHex(decodedBatch.frame.dstEndpointId)).toBe(
        bytesToHex(clientPub),
      );
      expect(decodedBatch.frame.ecnByte).toBe(3);
      expect(decodedBatch.frame.segmentSize).toBe(6);
      expect(UTF8_DECODER.decode(decodedBatch.frame.contents)).toBe(
        "Hello World!",
      );
    }

    const decodedSingle = decodeClientFrame(
      hexToBytes(
        stripHex(
          "04 19 7f 6b 23 e1 6c 85 32 c6 ab c8 38 fa cd 5e a7 89 be 0c 76 b2 92 03 34 03 9b fa 8b 3d 36 8d 61 03 48 65 6c 6c 6f 20 57 6f 72 6c 64 21",
        ),
      )!,
    );
    expect(decodedSingle.ok).toBe(true);
    if (decodedSingle.ok && decodedSingle.frame.kind === "datagrams") {
      expect(decodedSingle.frame.segmentSize).toBeNull();
      expect(decodedSingle.frame.ecnByte).toBe(3);
    }

    // Handshake frames
    const challenge = new Uint8Array(16).fill(0xab);
    expect(encodeServerChallenge(challenge).byteLength).toBe(17);
    expect(encodeServerConfirmsAuth()).toEqual(new Uint8Array([0x02]));
    const denied = encodeServerDeniesAuth("signature invalid");
    expect(denied[0]).toBe(0x03);
    expect(denied[1]).toBe("signature invalid".length);
    expect(UTF8_DECODER.decode(denied.subarray(2))).toBe("signature invalid");

    const sig = new Uint8Array(64).fill(0xcd);
    const decodedAuth = decodeClientAuth(encodeClientAuthFrame(clientPub, sig));
    expect(decodedAuth).not.toBeNull();
    expect(bytesToHex(decodedAuth!.publicKey)).toBe(bytesToHex(clientPub));
    expect(bytesToHex(decodedAuth!.signature)).toBe(bytesToHex(sig));

    expect(offeredProtocolVersions([])).toEqual([
      IROH_PROTOCOL_V2,
      IROH_PROTOCOL_V1,
    ]);
    expect(offeredProtocolVersions(["https://relay.example/"])).toEqual([
      IROH_PROTOCOL_V3,
      IROH_PROTOCOL_V2,
      IROH_PROTOCOL_V1,
    ]);
    expect(
      selectProtocolVersion(
        ["iroh-relay-v1", "iroh-relay-v3"],
        offeredProtocolVersions(["https://relay.example/"]),
      ),
    ).toBe(IROH_PROTOCOL_V3);
  });
});

describe("production isolation (disabled by default)", () => {
  const prodRelay = useRelay();

  it("returns 404 for all iroh-relay routes while keeping V2 healthz and pipes intact", async (context) => {
    const { origin, pair } = prodRelay.session(context);
    for (const [method, path] of [
      ["GET", "/ping"],
      ["GET", "/generate_204"],
      ["GET", "/relay"],
      ["POST", "/v1/iroh/admit"],
      ["POST", "/v1/iroh/revoke"],
    ] as const) {
      const res = await fetch(new URL(path, origin), { method });
      expect(res.status, `${method} ${path}`).toBe(404);
    }
    const health = await fetch(new URL("/healthz", origin));
    expect(health.status).toBe(200);
    expect(await health.text()).toBe("ok");
    await pair();
  });
});

describe("preview iroh-relay endpoints, handshake, routing, and access control", () => {
  const CANONICAL_V3_URL = "https://preview-relay.okou.test/";
  const v3Relay = useRelay({
    irohRelay: {
      enabled: true,
      canonicalUrls: CANONICAL_V3_URL,
    },
  });

  it("serves /ping and /generate_204 with CORS and challenge echo", async (context) => {
    const { origin } = v3Relay.session(context);

    const pingGet = await fetch(new URL("/ping", origin));
    expect(pingGet.status).toBe(200);
    expect(pingGet.headers.get("Access-Control-Allow-Origin")).toBe("*");
    expect(await pingGet.text()).toBe("");

    const pingHead = await fetch(new URL("/ping", origin), { method: "HEAD" });
    expect(pingHead.status).toBe(200);

    const noChal = await fetch(new URL("/generate_204", origin));
    expect(noChal.status).toBe(204);
    expect(noChal.headers.get("Access-Control-Allow-Origin")).toBe("*");
    expect(noChal.headers.get(NO_CONTENT_RESPONSE_HEADER)).toBeNull();

    const validChal = await fetch(new URL("/generate_204", origin), {
      headers: { [NO_CONTENT_CHALLENGE_HEADER]: "okou_test-1.2" },
    });
    expect(validChal.status).toBe(204);
    expect(validChal.headers.get(NO_CONTENT_RESPONSE_HEADER)).toBe(
      "response okou_test-1.2",
    );

    const invalidChal = await fetch(new URL("/generate_204", origin), {
      headers: { [NO_CONTENT_CHALLENGE_HEADER]: "bad space!" },
    });
    expect(invalidChal.status).toBe(204);
    expect(invalidChal.headers.get(NO_CONTENT_RESPONSE_HEADER)).toBeNull();
  });

  it("enforces WebSocket upgrade and protocol negotiation headers on /relay", async (context) => {
    const { runtime } = v3Relay.session(context);

    const noUpgrade = await runtime.dispatchFetch("https://relay.test/relay");
    expect(noUpgrade.status).toBe(426);

    const missingProto = await runtime.dispatchFetch(
      "https://relay.test/relay",
      { headers: { Upgrade: "websocket" } },
    );
    expect(missingProto.status).toBe(400);

    const badProto = await runtime.dispatchFetch("https://relay.test/relay", {
      headers: {
        Upgrade: "websocket",
        "Sec-WebSocket-Protocol": "iroh-relay-v99",
      },
    });
    expect(badProto.status).toBe(426);
    expect(badProto.headers.get("Sec-WebSocket-Protocol")).toBe(
      "iroh-relay-v3, iroh-relay-v2, iroh-relay-v1",
    );
  });

  it("fails closed when zero endpoints are admitted and rejects forged /v1/iroh/admit calls", async (context) => {
    const { origin, signingSecret } = v3Relay.session(context);
    const id = makeEd25519Identity();

    const unsigned = await fetch(new URL("/v1/iroh/admit", origin), {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        endpointIds: [id.endpointIdHex],
        exp: Math.floor(Date.now() / 1000) + 300,
      }),
    });
    expect(unsigned.status).toBe(401);

    const wrongKey = await admitEndpoints(
      origin,
      Buffer.from(randomBytes(32)).toString("hex"),
      [id.endpointIdHex],
    );
    expect(wrongKey.status).toBe(401);

    const expiredBody = JSON.stringify({
      endpointIds: [id.endpointIdHex],
      exp: Math.floor(Date.now() / 1000) + 300,
    });
    const expired = await fetch(
      signedControlUrl(
        origin,
        "/v1/iroh/admit",
        expiredBody,
        signingSecret,
        -5,
      ),
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: expiredBody,
      },
    );
    expect(expired.status).toBe(401);

    // Zero admitted endpoints -> even valid Ed25519 challenge signature is denied!
    const { client, reply } = await authenticateClient(context, origin, id, {
      canonicalUrlForV3: CANONICAL_V3_URL,
      expectSuccess: false,
    });
    expect(reply[0]).toBe(FrameType.ServerDeniesAuth);
    expect(UTF8_DECODER.decode(reply.subarray(2))).toBe("not authorized");
    expect((await client.closed).code).toBe(1008);
  });

  it("verifies v3 URL-bound, v2, and v1 handshakes and rejects invalid or wrong-URL signatures", async (context) => {
    const { origin, signingSecret } = v3Relay.session(context);
    const host = makeEd25519Identity();
    expect(
      (await admitEndpoints(origin, signingSecret, [host.endpointIdHex]))
        .status,
    ).toBe(204);

    // Wrong URL on v3 -> denied!
    const wrongUrl = await authenticateClient(context, origin, host, {
      protocols: [IROH_PROTOCOL_V3],
      canonicalUrlForV3: "https://evil-relay.example/",
      expectSuccess: false,
    });
    expect(wrongUrl.reply[0]).toBe(FrameType.ServerDeniesAuth);
    expect(UTF8_DECODER.decode(wrongUrl.reply.subarray(2))).toBe(
      "signature invalid",
    );
    expect((await wrongUrl.client.closed).code).toBe(1008);

    // Valid v3, v2, and v1 handshakes all succeed
    for (const proto of [
      IROH_PROTOCOL_V3,
      IROH_PROTOCOL_V2,
      IROH_PROTOCOL_V1,
    ] as readonly IrohProtocolVersion[]) {
      const ok = await authenticateClient(context, origin, host, {
        protocols: [proto],
        canonicalUrlForV3: CANONICAL_V3_URL,
      });
      expect(ok.client.protocol).toBe(proto);
      ok.client.ws.close(1000, "done");
      await ok.client.closed;
    }
  });

  it("relays single and batch datagrams between admitted host and ephemeral dialer, blocks unauthorized pairs, and handles revocation/EndpointGone/Ping/duplicate", async (context) => {
    const { origin, signingSecret } = v3Relay.session(context);
    const host = makeEd25519Identity();
    const dialer = makeEd25519Identity();
    const strangerA = makeEd25519Identity();
    const strangerB = makeEd25519Identity();

    expect(
      (await admitEndpoints(origin, signingSecret, [host.endpointIdHex]))
        .status,
    ).toBe(204);

    const { client: hostWs } = await authenticateClient(context, origin, host, {
      canonicalUrlForV3: CANONICAL_V3_URL,
    });
    const { client: dialerWs } = await authenticateClient(
      context,
      origin,
      dialer,
      { canonicalUrlForV3: CANONICAL_V3_URL },
    );

    // Ping -> Pong
    const pingPayload = new Uint8Array([1, 2, 3, 4, 5, 6, 7, 8]);
    dialerWs.ws.send(encodePing(pingPayload));
    expect(await dialerWs.nextBytes()).toEqual(encodePong(pingPayload));

    // Single datagram: dialer -> host
    const payload1 = UTF8_ENCODER.encode("hello-v3-host");
    dialerWs.ws.send(
      encodeClientDatagramFrame(host.publicKey, 2, null, payload1),
    );
    expect(await hostWs.nextBytes()).toEqual(
      encodeRelayToClientDatagrams(dialer.publicKey, 2, null, payload1),
    );

    // Batch datagram: host -> dialer
    const payload2 = UTF8_ENCODER.encode("batch-datagram-payload");
    hostWs.ws.send(
      encodeClientDatagramFrame(dialer.publicKey, 3, 11, payload2),
    );
    expect(await dialerWs.nextBytes()).toEqual(
      encodeRelayToClientDatagrams(host.publicKey, 3, 11, payload2),
    );

    // Asymmetric routing gate: non-admitted strangerA -> non-admitted strangerB MUST be blocked!
    const { client: sA } = await authenticateClient(
      context,
      origin,
      strangerA,
      { canonicalUrlForV3: CANONICAL_V3_URL },
    );
    const { client: sB } = await authenticateClient(
      context,
      origin,
      strangerB,
      { canonicalUrlForV3: CANONICAL_V3_URL },
    );
    for (let attempt = 0; attempt < 5; attempt += 1) {
      sA.ws.send(
        encodeClientDatagramFrame(
          strangerB.publicKey,
          0,
          null,
          UTF8_ENCODER.encode("smuggled"),
        ),
      );
    }
    expect((await sA.closed).code).toBe(1008);
    await sB.expectNoMessage(150);
    sB.ws.close(1000, "done");
    await sB.closed;

    // Duplicate EndpointId: new host connection demotes old (SameEndpointIdConnected);
    // closing new host promotes old back (Healthy).
    const { client: hostWs2 } = await authenticateClient(
      context,
      origin,
      host,
      { canonicalUrlForV3: CANONICAL_V3_URL },
    );
    expect(await hostWs.nextBytes()).toEqual(
      encodeStatus(IrohStatus.SameEndpointIdConnected),
    );
    hostWs2.ws.close(1000, "replaced");
    await hostWs2.closed;
    expect(await hostWs.nextBytes()).toEqual(encodeStatus(IrohStatus.Healthy));

    // Oversized frame (> 65536 bytes) closes sender with 1009 without killing recipient.
    const oversized = new Uint8Array(MAX_PACKET_SIZE + 1);
    oversized[0] = FrameType.ClientToRelayDatagram;
    oversized.set(host.publicKey, 1);
    const { client: badSender } = await authenticateClient(
      context,
      origin,
      makeEd25519Identity(),
      { canonicalUrlForV3: CANONICAL_V3_URL },
    );
    badSender.ws.send(oversized);
    expect((await badSender.closed).code).toBe(1009);

    // Revocation disconnects host and sends EndpointGone to dialer!
    expect(
      (await revokeEndpoint(origin, signingSecret, host.endpointIdHex)).status,
    ).toBe(204);
    expect((await hostWs.closed).code).toBe(1008);
    expect(await dialerWs.nextBytes()).toEqual(
      encodeEndpointGone(host.publicKey),
    );
  });

  it("forwards large 60 KiB batches in-place, normalizes degenerate 0-segment batches, and invalidates peer cache on reconnect", async (context) => {
    const { origin, signingSecret } = v3Relay.session(context);
    const host = makeEd25519Identity();
    const dialer = makeEd25519Identity();

    expect(
      (await admitEndpoints(origin, signingSecret, [host.endpointIdHex]))
        .status,
    ).toBe(204);

    const { client: hostWs1 } = await authenticateClient(
      context,
      origin,
      host,
      { canonicalUrlForV3: CANONICAL_V3_URL },
    );
    const { client: dialerWs } = await authenticateClient(
      context,
      origin,
      dialer,
      { canonicalUrlForV3: CANONICAL_V3_URL },
    );

    // 42 * 1452 B = 60,984 B multi-segment batch with unmasked upper ECN bits (0xf2 -> 0x02).
    const segSize = 1452;
    const bulkPayload = new Uint8Array(42 * segSize);
    for (let i = 0; i < bulkPayload.length; i += 1) {
      bulkPayload[i] = (i * 31 + 7) & 0xff;
    }
    // Send twice so the 2nd frame exercises the hot-path 1-entry peer cache.
    for (let round = 0; round < 2; round += 1) {
      dialerWs.ws.send(
        encodeClientDatagramFrame(host.publicKey, 0xf2, segSize, bulkPayload),
      );
      const received = await hostWs1.nextBytes();
      expect(received[0]).toBe(FrameType.RelayToClientDatagramBatch);
      expect(received.byteLength).toBe(36 + bulkPayload.byteLength);
      expect(received.subarray(1, 33)).toEqual(dialer.publicKey);
      expect(received[33]).toBe(0x02);
      expect(((received[34] ?? 0) << 8) | (received[35] ?? 0)).toBe(segSize);
      expect(received.subarray(36)).toEqual(bulkPayload);
    }

    // Degenerate segmentSize=0 batch (0x05) normalizes cleanly to single datagram (0x06).
    const smallPayload = UTF8_ENCODER.encode("zero-seg-fallback");
    dialerWs.ws.send(
      encodeClientDatagramFrame(host.publicKey, 0x01, 0, smallPayload),
    );
    expect(await hostWs1.nextBytes()).toEqual(
      encodeRelayToClientDatagrams(dialer.publicKey, 0x01, null, smallPayload),
    );

    // Host reconnects with a new WebSocket -> dialer's cached peer MUST invalidate and route to hostWs2!
    const { client: hostWs2 } = await authenticateClient(
      context,
      origin,
      host,
      { canonicalUrlForV3: CANONICAL_V3_URL },
    );
    expect(await hostWs1.nextBytes()).toEqual(
      encodeStatus(IrohStatus.SameEndpointIdConnected),
    );

    const afterReconnect = UTF8_ENCODER.encode("routed-to-new-host");
    dialerWs.ws.send(
      encodeClientDatagramFrame(host.publicKey, 0, null, afterReconnect),
    );
    expect(await hostWs2.nextBytes()).toEqual(
      encodeRelayToClientDatagrams(dialer.publicKey, 0, null, afterReconnect),
    );
    await hostWs1.expectNoMessage(150);
  });
});

describe("protocol fallback without canonical URLs and rate limiting", () => {
  const v2OnlyRelay = useRelay({
    irohRelay: {
      enabled: true,
      rateLimitBps: 500,
      rateLimitBurst: 200,
      maxConnPerIp: 4,
    },
  });

  it("offers only v2/v1 when IROH_RELAY_CANONICAL_URLS is unset, sends Status::RateLimited on flood, and enforces per-IP connection cap", async (context) => {
    const { origin, signingSecret } = v2OnlyRelay.session(context);
    const host = makeEd25519Identity();
    const dialer = makeEd25519Identity();
    expect(
      (await admitEndpoints(origin, signingSecret, [host.endpointIdHex]))
        .status,
    ).toBe(204);

    // Client offers v3 + v2, server must negotiate v2 (never v3 without explicit canonical URL)
    const { client: hostWs } = await authenticateClient(context, origin, host, {
      protocols: [IROH_PROTOCOL_V3, IROH_PROTOCOL_V2, IROH_PROTOCOL_V1],
    });
    expect(hostWs.protocol).toBe(IROH_PROTOCOL_V2);

    const { client: dialerWs } = await authenticateClient(
      context,
      origin,
      dialer,
      { protocols: [IROH_PROTOCOL_V3, IROH_PROTOCOL_V2] },
    );
    expect(dialerWs.protocol).toBe(IROH_PROTOCOL_V2);

    // Trigger byte rate limit (> 200B burst) -> receive Status::RateLimited (0x0d 0x02)
    const bigChunk = new Uint8Array(120).fill(0x5a);
    dialerWs.ws.send(
      encodeClientDatagramFrame(host.publicKey, 0, null, bigChunk),
    );
    dialerWs.ws.send(
      encodeClientDatagramFrame(host.publicKey, 0, null, bigChunk),
    );
    expect(await dialerWs.nextBytes()).toEqual(
      encodeStatus(IrohStatus.RateLimited),
    );

    // Verify v1 duplicate Health frame works too (uses connection 3 and 4 of maxConnPerIp=4)
    const v1Host = makeEd25519Identity();
    expect(
      (await admitEndpoints(origin, signingSecret, [v1Host.endpointIdHex]))
        .status,
    ).toBe(204);
    const { client: v1First } = await authenticateClient(
      context,
      origin,
      v1Host,
      { protocols: [IROH_PROTOCOL_V1] },
    );
    expect(v1First.protocol).toBe(IROH_PROTOCOL_V1);
    const { client: v1Second } = await authenticateClient(
      context,
      origin,
      v1Host,
      { protocols: [IROH_PROTOCOL_V1] },
    );
    const healthFrame = await v1First.nextBytes();
    expect(healthFrame[0]).toBe(FrameType.Health);
    expect(UTF8_DECODER.decode(healthFrame.subarray(1))).toContain(
      "Another endpoint connected with the same endpoint id",
    );
    v1Second.ws.close(1000, "done");
    await v1Second.closed;

    // 5th upgrade from the same IP within 60s hits per-IP connection rate limit (429)
    const { runtime } = v2OnlyRelay.session(context);
    const limited = await runtime.dispatchFetch("https://relay.test/relay", {
      headers: {
        Upgrade: "websocket",
        "Sec-WebSocket-Protocol": IROH_PROTOCOL_V2,
      },
    });
    expect(limited.status).toBe(429);
  });
});
