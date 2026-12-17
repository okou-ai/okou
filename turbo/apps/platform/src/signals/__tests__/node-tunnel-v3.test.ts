import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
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
  setPureBrowserIrohDialer$,
} from "../node-tunnel-transport.ts";
import { pairBrowserStream$ } from "../pair-browser-stream.ts";
import { createDeferredPromise } from "../utils.ts";
import { testContext } from "./test-helpers.ts";

const context = testContext();

const HOST_ID = "11111111-1111-4111-8111-111111111111";
const PAIR_ID = "22222222-2222-4222-8222-222222222222";
const ENDPOINT_ID = "b".repeat(64);

function makeV3DirectoryDevice(hostId: string) {
  return {
    id: hostId,
    displayName: "Okou V3 Mac",
    ownerAccess: true,
    serviceSessions: true,
    supportsTunnelV3: true,
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [
      {
        id: hostId,
        kind: "desktop" as const,
        displayName: "Okou V3 Mac",
        supportsRemoteDesktop: true,
        supportsTerminal: true,
        lastSeenAt: null,
        sshDependencyIds: [],
      },
    ],
  };
}

function createFakeNativeLink(
  options: {
    readonly nodeId: string;
    readonly endpointId: string;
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
      return Promise.resolve({
        readControl: next,
        readHeader: next,
        sendHeader(value) {
          const record = value as Record<string, unknown>;
          if (controlStream && record.type === "hello") {
            push({
              type: "welcome",
              version: 2,
              nodeId: options.nodeId,
              kind: "desktop",
              nodeVersion: "1.27.0",
              services: ["svc:control"],
              limits: { maxStreams: 128 },
              sessionId: "v3-control-session",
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
            readable: new ReadableStream<Uint8Array>(),
            writable: new WritableStream<Uint8Array>(),
            reset() {
              streams = Math.max(0, streams - 1);
            },
          };
        },
        abort() {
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
    "fails closed without V2 fallback when connectV3 returns %s (%s)",
    async (status, code) => {
      const v2Calls: string[] = [];
      context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
        return respond(200, { devices: [makeV3DirectoryDevice(HOST_ID)] });
      });
      context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
        return respond(status, {
          error: { code, message: "V3 connect refused" },
        });
      });
      context.mocks.api(nodeTunnelContract.createTicket, ({ respond }) => {
        v2Calls.push("createTicket");
        return respond(500, {
          error: { code: "UNEXPECTED", message: "V2 called" },
        });
      });
      context.mocks.api(nodeTunnelContract.createPipe, ({ respond }) => {
        v2Calls.push("createPipe");
        return respond(500, {
          error: { code: "UNEXPECTED", message: "V2 called" },
        });
      });
      await setupPage({ context, path: "/" });

      await expect(
        context.store.set(acquireControl$, HOST_ID, undefined, context.signal),
      ).rejects.toMatchObject({ code });

      expect(v2Calls).toStrictEqual([]);
    },
  );

  it("dials pure-browser iroh-wasm when localBridges is empty and pairs desktop/terminal over V3 with zero V2 calls", async () => {
    const v2Calls: string[] = [];
    const openedStreams: Record<string, unknown>[] = [];
    const ticketExp = Math.floor(now() / 1000) + 300;

    context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
      return respond(200, { devices: [makeV3DirectoryDevice(HOST_ID)] });
    });
    context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
      return respond(200, {
        service: "control",
        ticket: "v3-control-ticket",
        ticketExp,
        target: {
          nodeId: HOST_ID,
          endpointId: ENDPOINT_ID,
          relayUrls: ["https://wnam.relay.okou.site"],
          relayToken: "okr1.browser-payload.sig",
          directAddrs: [],
        },
        localBridges: [],
      });
    });
    context.mocks.api(nodeTunnelContract.pairStream, ({ respond }) => {
      return respond(200, {
        pairId: PAIR_ID,
        pairingKey: "K".repeat(43),
      });
    });
    context.mocks.api(nodeTunnelContract.createTicket, ({ respond }) => {
      v2Calls.push("createTicket");
      return respond(500, {
        error: { code: "UNEXPECTED", message: "V2 called" },
      });
    });
    context.mocks.api(nodeTunnelContract.openDesktop, ({ respond }) => {
      v2Calls.push("openDesktop");
      return respond(500, {
        error: { code: "UNEXPECTED", message: "V2 called" },
      });
    });
    context.mocks.api(nodeTunnelContract.openTerminal, ({ respond }) => {
      v2Calls.push("openTerminal");
      return respond(500, {
        error: { code: "UNEXPECTED", message: "V2 called" },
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
      pairBrowserStream$,
      HOST_ID,
      "terminal",
      context.signal,
    );
    expect(pairedTerminal?.status).toBe(200);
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
      pairBrowserStream$,
      HOST_ID,
      "desktop",
      context.signal,
    );
    expect(pairedDesktop?.status).toBe(200);
    expect(openedStreams).toContainEqual(
      expect.objectContaining({
        target: "svc:control",
        operation: "desktop",
        pairId: PAIR_ID,
      }),
    );
    expect(v2Calls).toStrictEqual([]);
  });

  it("fails closed with zero V2 fallback when pure-browser iroh-wasm dialer fails", async () => {
    const v2Calls: string[] = [];
    context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
      return respond(200, { devices: [makeV3DirectoryDevice(HOST_ID)] });
    });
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
        localBridges: [],
      });
    });
    context.mocks.api(nodeTunnelContract.createTicket, ({ respond }) => {
      v2Calls.push("createTicket");
      return respond(500, {
        error: { code: "UNEXPECTED", message: "V2 called" },
      });
    });
    await setupPage({ context, path: "/" });

    const failingDialer = vi
      .fn<PureBrowserIrohDialer>()
      .mockRejectedValue(new Error("iroh-wasm relay unreachable"));
    context.store.set(setPureBrowserIrohDialer$, failingDialer);

    await expect(
      context.store.set(acquireControl$, HOST_ID, undefined, context.signal),
    ).rejects.toThrow("iroh-wasm relay unreachable");
    expect(failingDialer).toHaveBeenCalledTimes(1);
    expect(v2Calls).toStrictEqual([]);
  });
});
