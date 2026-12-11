import { describe, expect, it, vi } from "vitest";
import {
  buildDirectoryPipeClientUrl,
  DirectoryPipeSession,
  type DirectoryPipeGrant,
} from "../pipe-directories.ts";
import { now } from "../time.ts";

const FRAME_HEADER_BYTES = 9;
const FRAME = {
  OPEN: 0x01,
  OPEN_OK: 0x02,
  DATA: 0x03,
  END: 0x05,
  RST: 0x06,
  ACK: 0x07,
  RESUME: 0x08,
} as const;

function encodeUtf8(value: string): Uint8Array {
  return new TextEncoder().encode(value);
}

function decodeUtf8(bytes: Uint8Array): string {
  return new TextDecoder().decode(bytes);
}

function encodeServerFrame(
  type: number,
  streamId: number,
  seq: number,
  payload: Uint8Array = new Uint8Array(0),
): ArrayBuffer {
  const frame = new Uint8Array(FRAME_HEADER_BYTES + payload.byteLength);
  const view = new DataView(frame.buffer);
  view.setUint8(0, type);
  view.setUint32(1, streamId >>> 0, false);
  view.setUint32(5, seq >>> 0, false);
  frame.set(payload, FRAME_HEADER_BYTES);
  return frame.buffer;
}

function decodeClientFrame(raw: ArrayBuffer | Uint8Array): {
  readonly type: number;
  readonly streamId: number;
  readonly seq: number;
  readonly payload: Uint8Array;
} {
  const bytes = raw instanceof Uint8Array ? raw : new Uint8Array(raw);
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  return {
    type: view.getUint8(0),
    streamId: view.getUint32(1, false),
    seq: view.getUint32(5, false),
    payload: bytes.subarray(FRAME_HEADER_BYTES),
  };
}

class FakePipeWebSocket extends EventTarget {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSING = 2;
  static readonly CLOSED = 3;

  readonly url: string;
  binaryType: BinaryType = "blob";
  readyState: number = FakePipeWebSocket.OPEN;
  readonly sent: (string | Uint8Array)[] = [];
  closeCount = 0;
  private onFrameCallback:
    ((frame: ReturnType<typeof decodeClientFrame>) => void) | null = null;

  constructor(url: string) {
    super();
    this.url = url;
  }

  onClientFrame(
    callback: (frame: ReturnType<typeof decodeClientFrame>) => void,
  ): void {
    this.onFrameCallback = callback;
  }

  send(data: string | ArrayBufferView | ArrayBuffer): void {
    if (typeof data === "string") {
      this.sent.push(data);
      return;
    }
    const bytes =
      data instanceof ArrayBuffer
        ? new Uint8Array(data)
        : new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
    this.sent.push(bytes);
    this.onFrameCallback?.(decodeClientFrame(bytes));
  }

  close(): void {
    if (this.readyState === FakePipeWebSocket.CLOSED) {
      return;
    }
    this.closeCount += 1;
    this.readyState = FakePipeWebSocket.CLOSED;
    this.dispatchEvent(new Event("close"));
  }

  receiveText(text: string): void {
    this.dispatchEvent(new MessageEvent("message", { data: text }));
  }

  receiveBinary(buffer: ArrayBuffer): void {
    this.dispatchEvent(new MessageEvent("message", { data: buffer }));
  }
}

function makeGrant(
  overrides: Partial<DirectoryPipeGrant> = {},
): DirectoryPipeGrant {
  return {
    pipeId: "pipe-id-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    sub: "org_test:user_test",
    port: 1,
    exp: Math.floor(now() / 1000) + 600,
    clientSig: "client-sig-value",
    relayUrl: "wss://pipe.okou.site",
    ...overrides,
  };
}

describe("directoryPipeSession", () => {
  it("builds client relay URLs without leaking host secrets and serves multiple directory listings over one paired session", async () => {
    const grant = makeGrant();
    expect(buildDirectoryPipeClientUrl(grant)).toBe(
      `wss://pipe.okou.site/v1/pipes/${grant.pipeId}?role=client&sub=org_test%3Auser_test&port=1&exp=${grant.exp}&sig=client-sig-value`,
    );

    const sockets: FakePipeWebSocket[] = [];
    let hostSeq = 0;
    let expectedClientSeq = 0;
    const resumeFrames: { streamId: number; seq: number; count: number }[] = [];
    const ackFrames: { streamId: number; seq: number; count: number }[] = [];
    const clientSeqs: number[] = [];
    const session = new DirectoryPipeSession("host-1", grant, {
      socketFactory: (url) => {
        const socket = new FakePipeWebSocket(url);
        sockets.push(socket);
        return socket as unknown as WebSocket;
      },
      wakeRetryDelaysMs: [],
    });

    const socket = sockets[0];
    expect(socket).toBeDefined();
    if (!socket) {
      throw new Error("Expected socket creation");
    }

    const openRequests: { v: number; port: number; service: string }[] = [];
    const requestData = new Map<number, string>();
    socket.onClientFrame((frame) => {
      if (frame.type === FRAME.RESUME) {
        const view = new DataView(
          frame.payload.buffer,
          frame.payload.byteOffset,
          frame.payload.byteLength,
        );
        resumeFrames.push({
          streamId: frame.streamId,
          seq: frame.seq,
          count: view.getUint32(0, false),
        });
        return;
      }
      if (frame.type === FRAME.ACK) {
        const view = new DataView(
          frame.payload.buffer,
          frame.payload.byteOffset,
          frame.payload.byteLength,
        );
        ackFrames.push({
          streamId: frame.streamId,
          seq: frame.seq,
          count: view.getUint32(0, false),
        });
        return;
      }
      clientSeqs.push(frame.seq);
      // Match okou-gateway pipe_host.rs: drop out-of-order or 1-indexed frames.
      if (frame.seq !== expectedClientSeq) {
        return;
      }
      expectedClientSeq += 1;

      if (frame.type === FRAME.OPEN) {
        const openReq = JSON.parse(decodeUtf8(frame.payload)) as {
          v: number;
          port: number;
          service: string;
        };
        openRequests.push(openReq);
        const openOkSeq = hostSeq;
        hostSeq += 1;
        socket.receiveBinary(
          encodeServerFrame(FRAME.OPEN_OK, frame.streamId, openOkSeq),
        );
      } else if (frame.type === FRAME.DATA) {
        requestData.set(
          frame.streamId,
          (requestData.get(frame.streamId) ?? "") + decodeUtf8(frame.payload),
        );
      } else if (frame.type === FRAME.END) {
        const req = JSON.parse(
          (requestData.get(frame.streamId) ?? "{}").trim(),
        ) as {
          path?: string;
        };
        const response =
          req.path === "/forbidden"
            ? {
                ok: false,
                error: {
                  code: "permission_denied",
                  message: "Outside home directory",
                },
              }
            : {
                ok: true,
                listing: {
                  path: req.path ?? "/Users/okou",
                  parentPath: "/Users",
                  homePath: "/Users/okou",
                  directories: [{ name: "code", path: "/Users/okou/code" }],
                  truncated: false,
                },
              };
        const dataSeq = hostSeq;
        hostSeq += 1;
        socket.receiveBinary(
          encodeServerFrame(
            FRAME.DATA,
            frame.streamId,
            dataSeq,
            encodeUtf8(`${JSON.stringify(response)}\n`),
          ),
        );
        const endSeq = hostSeq;
        hostSeq += 1;
        socket.receiveBinary(
          encodeServerFrame(FRAME.END, frame.streamId, endSeq),
        );
      }
    });

    const signal = AbortSignal.timeout(5000);
    const firstPromise = session.list(null, signal);
    socket.receiveText(JSON.stringify({ type: "waiting" }));
    socket.receiveText(JSON.stringify({ type: "ping" }));
    expect(socket.sent).toContain(JSON.stringify({ type: "pong" }));
    socket.receiveText(JSON.stringify({ type: "paired" }));

    const first = await firstPromise;
    expect(openRequests).toStrictEqual([
      { v: 1, port: 1, service: "directories" },
    ]);
    expect(first).toStrictEqual({
      ok: true,
      listing: {
        path: "/Users/okou",
        parentPath: "/Users",
        homePath: "/Users/okou",
        directories: [{ name: "code", path: "/Users/okou/code" }],
        truncated: false,
      },
    });

    const second = await session.list("/forbidden", signal);
    expect(second).toStrictEqual({
      ok: false,
      code: "permission-denied",
    });

    expect(resumeFrames).toStrictEqual([{ streamId: 0, seq: 0, count: 0 }]);
    expect(clientSeqs).toStrictEqual([0, 1, 2, 3, 4, 5]);
    expect(ackFrames).toStrictEqual([
      { streamId: 0, seq: 0, count: 3 },
      { streamId: 0, seq: 0, count: 6 },
    ]);
    expect(session.isReusable()).toBeTruthy();
    session.close();
    expect(socket.sent).toContain(
      JSON.stringify({ type: "close", reason: "Directory browser closed" }),
    );
    expect(session.isReusable()).toBeFalsy();
    expect(socket.closeCount).toBe(1);
  });

  it("terminates cleanly when the relay sends a closed control message", async () => {
    const grant = makeGrant();
    const sockets: FakePipeWebSocket[] = [];
    const session = new DirectoryPipeSession("host-3", grant, {
      socketFactory: (url) => {
        const socket = new FakePipeWebSocket(url);
        sockets.push(socket);
        return socket as unknown as WebSocket;
      },
      wakeRetryDelaysMs: [],
    });

    const socket = sockets[0];
    expect(socket).toBeDefined();
    if (!socket) {
      throw new Error("Expected socket creation");
    }

    const promise = session.list(null, AbortSignal.timeout(5000));
    socket.receiveText(
      JSON.stringify({ type: "closed", reason: "Peer closed" }),
    );
    const outcome = await promise;
    expect(outcome).toStrictEqual({
      ok: false,
      code: "failed",
      transportFailed: true,
    });
    expect(session.isReusable()).toBeFalsy();
  });

  it("retries wake when unpaired and marks transportFailed on peer disconnect", async () => {
    const grant = makeGrant();
    let socket: FakePipeWebSocket | null = null;
    const session = new DirectoryPipeSession("host-2", grant, {
      socketFactory: (url) => {
        socket = new FakePipeWebSocket(url);
        return socket as unknown as WebSocket;
      },
      wakeRetryDelaysMs: [0],
    });

    const retryWake = vi.fn<(retrySignal: AbortSignal) => Promise<void>>(() => {
      socket?.receiveText(JSON.stringify({ type: "peer_left" }));
      return Promise.resolve();
    });
    const outcome = await session.list(
      null,
      AbortSignal.timeout(5000),
      retryWake,
    );
    expect(retryWake).toHaveBeenCalledTimes(1);
    expect(outcome).toStrictEqual({
      ok: false,
      code: "failed",
      transportFailed: true,
    });
    expect(session.isReusable()).toBeFalsy();
  });
});
