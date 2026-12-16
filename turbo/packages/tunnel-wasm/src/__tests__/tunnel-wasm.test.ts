import { describe, expect, it, vi } from "vitest";
import { NodeTunnelError } from "@okouai/core/node-tunnel/session";
import {
  createIrohWasmDialer,
  validateBrowserIrohRelayUrl,
  type WasmBiStreamLike,
  type WasmConnectionLike,
} from "../index";

const ENDPOINT_ID = "a".repeat(64);
const CLIENT = { kind: "web", version: "1.0.0" } as const;

function makeMockBiStream(inboundChunks: Uint8Array[]): {
  readonly stream: WasmBiStreamLike;
  readonly written: Uint8Array[];
  readonly finished: { value: boolean };
  readonly resetCodes: number[];
} {
  let readIdx = 0;
  const written: Uint8Array[] = [];
  const finished = { value: false };
  const resetCodes: number[] = [];
  return {
    written,
    finished,
    resetCodes,
    stream: {
      readChunk() {
        const next = inboundChunks[readIdx++];
        return Promise.resolve(next);
      },
      writeBytes(chunk) {
        written.push(new Uint8Array(chunk));
        return Promise.resolve();
      },
      finishWrite() {
        finished.value = true;
        return Promise.resolve();
      },
      reset(code) {
        resetCodes.push(code);
        return Promise.resolve();
      },
    },
  };
}

function frameJson(value: unknown): Uint8Array {
  const payload = new TextEncoder().encode(JSON.stringify(value));
  const out = new Uint8Array(4 + payload.byteLength);
  new DataView(out.buffer).setUint32(0, payload.byteLength, false);
  out.set(payload, 4);
  return out;
}

describe("validateBrowserIrohRelayUrl", () => {
  it("accepts Okou and explicitly allowed enterprise HTTPS relay origins and rejects n0 / unlisted / plaintext URLs", () => {
    expect(validateBrowserIrohRelayUrl("https://relay.okou.ai/")).toBe(
      "https://relay.okou.ai",
    );
    expect(validateBrowserIrohRelayUrl("https://us-west.relay.okou.ai")).toBe(
      "https://us-west.relay.okou.ai",
    );
    expect(validateBrowserIrohRelayUrl("https://relay.okou.site/")).toBe(
      "https://relay.okou.site",
    );
    // Unlisted third-party origin is rejected by default, accepted when explicitly allowlisted.
    expect(() => {
      validateBrowserIrohRelayUrl("https://relay.enterprise.example");
    }).toThrow(NodeTunnelError);
    expect(
      validateBrowserIrohRelayUrl("https://relay.enterprise.example/", {
        allowedRelayOrigins: ["https://relay.enterprise.example"],
      }),
    ).toBe("https://relay.enterprise.example");
    // Public n0 relays are rejected unconditionally, even if listed in allowedRelayOrigins.
    expect(() => {
      validateBrowserIrohRelayUrl(
        "https://use1-1.relay.n0.iroh-canary.iroh.link",
        {
          allowedRelayOrigins: [
            "https://use1-1.relay.n0.iroh-canary.iroh.link",
          ],
        },
      );
    }).toThrow(NodeTunnelError);
    expect(() => {
      validateBrowserIrohRelayUrl("https://relay.n0.computer", {
        allowedRelayOrigins: ["https://relay.n0.computer"],
      });
    }).toThrow(NodeTunnelError);
    expect(() => {
      validateBrowserIrohRelayUrl("https://relay.n0.network", {
        allowedRelayOrigins: ["https://relay.n0.network"],
      });
    }).toThrow(NodeTunnelError);
    expect(() => {
      validateBrowserIrohRelayUrl("http://127.0.0.1:3340");
    }).toThrow(NodeTunnelError);
    expect(
      validateBrowserIrohRelayUrl("http://127.0.0.1:3340/", {
        allowLoopbackHttp: true,
      }),
    ).toBe("http://127.0.0.1:3340");
    expect(() => {
      validateBrowserIrohRelayUrl("http://192.168.1.10:3340", {
        allowLoopbackHttp: true,
      });
    }).toThrow(NodeTunnelError);
    expect(() => {
      validateBrowserIrohRelayUrl("https://user:pass@relay.okou.ai");
    }).toThrow(NodeTunnelError);
    expect(() => {
      validateBrowserIrohRelayUrl("https://relay.okou.ai/custom-path");
    }).toThrow(NodeTunnelError);
    expect(() => {
      validateBrowserIrohRelayUrl("https://relay.okou.ai/?a=1");
    }).toThrow(NodeTunnelError);
  });
});

describe("createIrohWasmDialer", () => {
  it("fails closed when target has no relay URLs without loading WASM", async () => {
    const loadWasm = vi.fn(() => {
      return Promise.resolve();
    });
    const connectFn = vi.fn();
    const dialer = createIrohWasmDialer({ loadWasm, connectFn });

    await expect(
      dialer({
        target: {
          nodeId: "node-1",
          endpointId: ENDPOINT_ID,
          relayUrls: [],
          directAddrs: [],
        },
        ticket: "ticket-1",
        client: CLIENT,
        signal: new AbortController().signal,
      }),
    ).rejects.toMatchObject({ code: "no_relay_url" });
    expect(loadWasm).not.toHaveBeenCalled();
    expect(connectFn).not.toHaveBeenCalled();
  });

  it("wraps WASM QUIC bidirectional streams as framed StreamChannels and verifies remoteEndpointId", async () => {
    const mockBi = makeMockBiStream([
      frameJson({ type: "welcome", version: 2 }),
      new TextEncoder().encode("hello-quic"),
    ]);
    let resolveClosed!: (reason: string) => void;
    const closedPromise = new Promise<string>((resolve) => {
      resolveClosed = resolve;
    });
    const sendDatagram = vi.fn();
    const closeConn = vi.fn(() => {
      resolveClosed("done");
      return Promise.resolve();
    });
    const mockConn: WasmConnectionLike = {
      remoteEndpointId: () => {
        return ENDPOINT_ID;
      },
      openBiStream: () => {
        return Promise.resolve(mockBi.stream);
      },
      sendDatagram,
      waitClosed: () => {
        return closedPromise;
      },
      close: closeConn,
    };

    const connectFn = vi.fn(() => {
      return Promise.resolve(mockConn);
    });
    const dialer = createIrohWasmDialer({
      loadWasm: () => {
        return Promise.resolve();
      },
      connectFn,
    });

    const result = await dialer({
      target: {
        nodeId: "node-1",
        endpointId: ENDPOINT_ID,
        relayUrls: ["https://relay.okou.ai/"],
        directAddrs: [],
      },
      ticket: "ticket-1",
      client: CLIENT,
      signal: new AbortController().signal,
    });

    expect(connectFn).toHaveBeenCalledWith(
      ENDPOINT_ID,
      ["https://relay.okou.ai"],
      [],
      false,
    );

    const channel = await result.link.open();
    expect(result.link.streamCount).toBe(1);
    await channel.sendHeader({ type: "hello" });
    expect(mockBi.written.length).toBe(1);

    const header = await channel.readHeader();
    expect(header).toStrictEqual({ type: "welcome", version: 2 });

    const body = channel.body();
    const reader = body.readable.getReader();
    const first = await reader.read();
    expect(new TextDecoder().decode(first.value)).toBe("hello-quic");
    const eof = await reader.read();
    expect(eof.done).toBe(true);
    expect(result.link.streamCount).toBe(0);

    const dgram = new Uint8Array([1, 2, 3]);
    await result.sendDatagram?.(dgram);
    expect(sendDatagram).toHaveBeenCalledWith(dgram);

    result.link.close("bye");
    expect(closeConn).toHaveBeenCalledWith("bye");
    expect(await result.link.closed).toBe("done");
  });

  it("rejects and closes connection when remoteEndpointId does not match target", async () => {
    const closeConn = vi.fn(() => {
      return Promise.resolve();
    });
    const dialer = createIrohWasmDialer({
      loadWasm: () => {
        return Promise.resolve();
      },
      connectFn: () => {
        return Promise.resolve({
          remoteEndpointId: () => {
            return "b".repeat(64);
          },
          openBiStream: () => {
            return Promise.reject(new Error("unused"));
          },
          sendDatagram: vi.fn(),
          waitClosed: () => {
            return Promise.resolve("closed");
          },
          close: closeConn,
        });
      },
    });

    await expect(
      dialer({
        target: {
          nodeId: "node-1",
          endpointId: ENDPOINT_ID,
          relayUrls: ["https://relay.okou.ai"],
          directAddrs: [],
        },
        ticket: "ticket-1",
        client: CLIENT,
        signal: new AbortController().signal,
      }),
    ).rejects.toMatchObject({ code: "endpoint_mismatch" });
    expect(closeConn).toHaveBeenCalledWith("endpoint_mismatch");
  });

  it("forwards API-issued enterprise allowedRelayOrigins into WASM validation and dial", async () => {
    const closeConn = vi.fn(() => {
      return Promise.resolve();
    });
    const connectFn = vi.fn(() => {
      return Promise.resolve({
        remoteEndpointId: () => {
          return ENDPOINT_ID;
        },
        openBiStream: () => {
          return Promise.reject(new Error("unused"));
        },
        sendDatagram: vi.fn(),
        waitClosed: () => {
          return Promise.resolve("closed");
        },
        close: closeConn,
      });
    });
    const dialer = createIrohWasmDialer({
      loadWasm: () => {
        return Promise.resolve();
      },
      connectFn,
    });

    const result = await dialer({
      target: {
        nodeId: "node-1",
        endpointId: ENDPOINT_ID,
        relayUrls: ["https://relay.enterprise.example/"],
        directAddrs: [],
      },
      allowedRelayOrigins: ["https://relay.enterprise.example"],
      ticket: "ticket-1",
      client: CLIENT,
      signal: new AbortController().signal,
    });

    expect(connectFn).toHaveBeenCalledWith(
      ENDPOINT_ID,
      ["https://relay.enterprise.example"],
      ["https://relay.enterprise.example"],
      false,
    );
    result.link.close("done");
  });
});
