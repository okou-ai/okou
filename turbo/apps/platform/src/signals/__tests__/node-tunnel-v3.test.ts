import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import type {
  NativeTunnelLink,
  StreamChannel,
} from "@okouai/core/node-tunnel/session";
import type { PureBrowserIrohDialer } from "@okouai/core/node-tunnel/v3/client";
import { describe, expect, it, vi } from "vitest";
import { setupPage } from "../../__tests__/page-helper.ts";
import { now } from "../../lib/time.ts";
import {
  acquireControl$,
  browseNodeDirectories$,
  setPureBrowserIrohDialer$,
} from "../node-tunnel-transport.ts";
import { openBrowserStream$ } from "../open-browser-stream.ts";
import { createDeferredPromise } from "../utils.ts";
import { testContext } from "./test-helpers.ts";

const context = testContext();

const HOST_ID = "11111111-1111-4111-8111-111111111111";
const PAIR_ID = "22222222-2222-4222-8222-222222222222";
const ENDPOINT_ID = "b".repeat(64);

function createFakeNativeLink(
  options: {
    readonly nodeId: string;
    readonly endpointId: string;
    readonly streamGrants?: boolean;
    readonly partialResponse?: string;
    readonly onOpenStream?: (header: Record<string, unknown>) => void;
  },
  signal: AbortSignal,
): NativeTunnelLink {
  const closedDeferred = createDeferredPromise<string>(signal);
  let isControl = true;
  let streams = 0;

  return {
    closed: closedDeferred.promise,
    close(reason = "closed") {
      closedDeferred.resolve(reason);
    },
    get streamCount() {
      return streams;
    },
    open(): Promise<StreamChannel> {
      const controlStream = isControl;
      isControl = false;
      streams += 1;
      const incoming: Record<string, unknown>[] = [];
      let waiting: ReturnType<
        typeof createDeferredPromise<Record<string, unknown>>
      > | null = null;
      const push = (msg: Record<string, unknown>) => {
        if (waiting) {
          const deferred = waiting;
          waiting = null;
          deferred.resolve(msg);
        } else {
          incoming.push(msg);
        }
      };
      const next = () => {
        const existing = incoming.shift();
        if (existing) {
          return Promise.resolve(existing);
        }
        waiting = createDeferredPromise<Record<string, unknown>>(signal);
        return waiting.promise;
      };
      const closeCallbacks: (() => void)[] = [];
      let response: ReadableStreamDefaultController<Uint8Array> | undefined;
      return Promise.resolve({
        readControl: next,
        readHeader: next,
        sendHeader(value) {
          const record = value as Record<string, unknown>;
          if (controlStream && record.type === "hello") {
            push({
              type: "welcome",
              version: 3,
              nodeId: options.nodeId,
              kind: "desktop",
              nodeVersion: "1.27.0",
              services: ["svc:control"],
              limits: { maxStreams: 128 },
              sessionId: "33333333-3333-4333-8333-333333333333",
              streamGrants: options.streamGrants,
              ticketExp: Math.floor(now() / 1000) + 300,
              endpointId: options.endpointId,
              transportPath: "relay",
            });
          } else {
            options.onOpenStream?.(record);
            push({ type: "opened" });
          }
          return Promise.resolve();
        },
        body() {
          return {
            readable: new ReadableStream<Uint8Array>({
              start(controller) {
                response = controller;
                if (options.partialResponse) {
                  controller.enqueue(
                    new TextEncoder().encode(options.partialResponse),
                  );
                }
              },
            }),
            writable: new WritableStream<Uint8Array>(),
            reset() {
              streams = Math.max(0, streams - 1);
            },
          };
        },
        abort(error) {
          response?.error(error);
          streams = Math.max(0, streams - 1);
          for (const cb of closeCallbacks) {
            cb();
          }
        },
        onClose(cb) {
          closeCallbacks.push(cb);
        },
      });
    },
  };
}

function allowControl() {
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
    return respond(200, {
      service: "control",
      ticket: "v3-control-ticket",
      ticketExp: Math.floor(now() / 1000) + 300,
      target: {
        nodeId: HOST_ID,
        endpointId: ENDPOINT_ID,
        relayUrls: ["https://wnam.relay.okou.site"],
        relayToken: "okr1.browser-payload.sig",
        directAddrs: [],
      },
    });
  });
}

describe("browser Tunnel v3 fail-closed and iroh-wasm path", () => {
  it.each([
    [400, "BAD_REQUEST"],
    [403, "FORBIDDEN"],
    [404, "NOT_FOUND"],
    [409, "HOST_OFFLINE"],
    [503, "IROH_TRANSPORT_UNAVAILABLE"],
    [503, "IROH_RELAY_UNAVAILABLE"],
    [503, "SERVICE_UNAVAILABLE"],
  ] as const)(
    "reports authorization failures when connectV3 returns %s (%s)",
    async (status, code) => {
      context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
        return respond(status, {
          error: { code, message: "V3 connect refused" },
        });
      });
      await setupPage({ context, path: "/" });

      await expect(
        context.store.set(acquireControl$, HOST_ID, context.signal),
      ).rejects.toMatchObject({ code });
    },
  );

  it.each(["terminal", "desktop"] as const)(
    "returns a reverification request before opening a %s stream on an authorized Control connection",
    async (operation) => {
      allowControl();
      context.mocks.api(nodeTunnelContract.authorizeStream, ({ respond }) => {
        return respond(403, {
          error: { code: "REVERIFICATION_REQUIRED", message: "Reverify" },
        });
      });
      await setupPage({ context, path: "/" });
      const onOpenStream = vi.fn<(header: Record<string, unknown>) => void>();
      const link = createFakeNativeLink(
        {
          nodeId: HOST_ID,
          endpointId: ENDPOINT_ID,
          streamGrants: true,
          onOpenStream,
        },
        context.signal,
      );
      context.store.set(setPureBrowserIrohDialer$, () => {
        return Promise.resolve({ link });
      });
      const response = await context.store.set(
        openBrowserStream$,
        HOST_ID,
        operation,
        context.signal,
      );
      expect(response).toMatchObject({
        status: 403,
        body: { error: { code: "REVERIFICATION_REQUIRED" } },
      });
      expect(onOpenStream).not.toHaveBeenCalled();
    },
  );

  it("cancels a stalled file response without closing the shared control session", async () => {
    allowControl();
    await setupPage({ context, path: "/" });
    const link = createFakeNativeLink(
      {
        nodeId: HOST_ID,
        endpointId: ENDPOINT_ID,
        partialResponse: "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{",
      },
      context.signal,
    );
    context.store.set(setPureBrowserIrohDialer$, () => {
      return Promise.resolve({ link });
    });
    const lease = await context.store.set(
      acquireControl$,
      HOST_ID,
      context.signal,
    );
    const result = await context.store.set(
      browseNodeDirectories$,
      HOST_ID,
      null,
      context.signal,
    );
    expect(result).toStrictEqual({ kind: "timeout" });
    expect(link.streamCount).toBe(1);
    const next = await lease.session.openStream("svc:meta", {
      signal: context.signal,
    });
    next.reset("cancelled", "Done");
    lease.release();
  });

  it("dials pure-browser iroh-wasm and pairs desktop/terminal over V3", async () => {
    const openedStreams: Record<string, unknown>[] = [];
    allowControl();
    context.mocks.api(nodeTunnelContract.pairStream, ({ respond }) => {
      return respond(200, {
        pairId: PAIR_ID,
        pairingKey: "K".repeat(43),
      });
    });
    await setupPage({ context, path: "/" });

    const dialer = vi.fn<PureBrowserIrohDialer>().mockResolvedValue({
      link: createFakeNativeLink(
        {
          nodeId: HOST_ID,
          endpointId: ENDPOINT_ID,
          onOpenStream(header) {
            openedStreams.push(header);
          },
        },
        context.signal,
      ),
    });
    context.store.set(setPureBrowserIrohDialer$, dialer);

    const pairedTerminal = await context.store.set(
      openBrowserStream$,
      HOST_ID,
      "terminal",
      context.signal,
    );
    expect(pairedTerminal.status).toBe(200);
    expect(dialer).toHaveBeenCalledTimes(1);
    expect(dialer).toHaveBeenCalledWith(
      expect.objectContaining({
        target: expect.objectContaining({
          endpointId: ENDPOINT_ID,
          relayUrls: ["https://wnam.relay.okou.site"],
          relayToken: "okr1.browser-payload.sig",
        }),
      }),
    );
    expect(openedStreams).toContainEqual(
      expect.objectContaining({
        target: "svc:control",
        operation: "terminal",
        pairId: PAIR_ID,
      }),
    );

    const pairedDesktop = await context.store.set(
      openBrowserStream$,
      HOST_ID,
      "desktop",
      context.signal,
    );
    expect(pairedDesktop.status).toBe(200);
    expect(openedStreams).toContainEqual(
      expect.objectContaining({
        target: "svc:control",
        operation: "desktop",
        pairId: PAIR_ID,
      }),
    );
  });

  it("surfaces the transport error when pure-browser iroh-wasm dialer fails", async () => {
    allowControl();
    await setupPage({ context, path: "/" });

    const failingDialer = vi
      .fn<PureBrowserIrohDialer>()
      .mockRejectedValue(new Error("iroh-wasm relay unreachable"));
    context.store.set(setPureBrowserIrohDialer$, failingDialer);

    await expect(
      context.store.set(acquireControl$, HOST_ID, context.signal),
    ).rejects.toThrow("iroh-wasm relay unreachable");
    expect(failingDialer).toHaveBeenCalledTimes(1);
  });
});
