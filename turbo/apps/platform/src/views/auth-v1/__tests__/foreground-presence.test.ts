import { screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  type TestContext,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";

const context = testContext();
const presenceEnter = 2;
const { attach, presence, closed } = vi.hoisted(() => {
  return {
    attach: vi.fn<() => "timeout" | "deny" | undefined>(),
    presence:
      vi.fn<(action: number, visibility: DocumentVisibilityState) => void>(),
    closed: vi.fn<() => void>(),
  };
});

// Ably captures WebSocket at import time. Simulate only the server so the real
// SDK owns channel timers, reattachment and the presence queue.
vi.mock("ably/modular", async (importOriginal) => {
  const mocks = await importOriginal<typeof import("../../../mocks/ably.ts")>();
  const foreground = "user-org-foreground:test-user-123:org_default";
  // Ably protocol actions and channel mode flags.
  const action = {
    ack: 1,
    connected: 4,
    close: 7,
    closed: 8,
    error: 9,
    attach: 10,
    attached: 11,
    presence: 14,
  };
  const mode = { presence: 1 << 16, subscribe: 1 << 18 };

  class Socket {
    onopen?: () => void;
    onmessage?: (event: MessageEvent) => void;

    constructor() {
      queueMicrotask(() => {
        this.onopen?.();
        this.receive({
          action: action.connected,
          connectionId: "test-connection",
          connectionDetails: {
            clientId: "test-user-123",
            connectionKey: "key",
          },
        });
      });
    }

    private receive(frame: object) {
      queueMicrotask(() => {
        this.onmessage?.(
          new MessageEvent("message", { data: JSON.stringify(frame) }),
        );
      });
    }

    send(data: string) {
      const frame: {
        action: number;
        channel: string;
        presence: { action: number }[];
        msgSerial: number;
      } = JSON.parse(data);
      const { channel } = frame;
      if (frame.action === action.attach) {
        if (channel === foreground) {
          const response = attach();
          if (response === "timeout") {
            return;
          }
          if (response === "deny") {
            this.receive({
              action: action.error,
              channel,
              error: {
                code: 40_160,
                statusCode: 401,
                message: "Capability denied",
              },
            });
            return;
          }
        }
        this.receive({
          action: action.attached,
          channel,
          flags: channel === foreground ? mode.presence : mode.subscribe,
        });
      } else if (frame.action === action.presence) {
        for (const entry of frame.presence) {
          presence(entry.action, document.visibilityState);
        }
        this.receive({
          action: action.ack,
          msgSerial: frame.msgSerial,
          count: 1,
        });
      } else if (frame.action === action.close) {
        this.receive({ action: action.closed });
      }
    }

    close() {
      closed();
    }
  }

  vi.stubGlobal("WebSocket", Socket);
  const sdk = await vi.importActual<typeof import("ably/modular")>(
    import.meta.resolve("ably/modular"),
  );
  return {
    ...mocks,
    ...sdk,
    BaseRealtime: class extends sdk.BaseRealtime {
      constructor(options: ConstructorParameters<typeof sdk.BaseRealtime>[0]) {
        const transport = {
          realtimeRequestTimeout: 200,
          channelRetryTimeout: 50,
        };
        super({ ...options, ...transport, transports: ["web_socket"] });
      }
    },
  };
});

async function showUntilAttach(runtime: TestContext) {
  const tab = runtime.mocks.browser.visibilityState("hidden");
  const pending = runtime.mocks.deferred<void>();
  attach.mockImplementationOnce(() => {
    pending.resolve();
    return "timeout";
  });
  await setupPage({ context: runtime, path: "/workflows" });
  await screen.findByRole("heading", { name: "Workflows" });
  tab.changeTo("visible");
  await pending.promise;
  return tab;
}

test("A visible workspace enters presence when Ably recovers a timed-out attach", async () => {
  context.mocks.browser.visibilityState("visible");
  attach.mockReturnValueOnce("timeout");
  await setupPage({ context, path: "/workflows" });
  await screen.findByRole("heading", { name: "Workflows" });
  await waitFor(() => {
    expect(presence.mock.calls).toStrictEqual([[presenceEnter, "visible"]]);
  });
  expect(attach).toHaveBeenCalledTimes(2);
});

test("Hiding a workspace during attach defers entry until the next visible tab", async () => {
  const tab = await showUntilAttach(context);
  tab.changeTo("hidden");
  await waitFor(() => {
    expect(attach).toHaveBeenCalledTimes(2);
  });

  tab.changeTo("visible");
  await waitFor(() => {
    expect(presence.mock.calls).toStrictEqual([[presenceEnter, "visible"]]);
  });
});

test("Closing the workspace during foreground attach cancels its pending entry", async () => {
  const runtime = createTestRuntime(context);
  installPlatformLifecycle(runtime.signal);
  await showUntilAttach(runtime);
  runtime.dispose();
  await waitFor(() => {
    expect(closed).toHaveBeenCalledTimes(1);
  });
  expect(presence).not.toHaveBeenCalled();
});

test("A foreground capability denial keeps its original error and fails the channel", async () => {
  const warnings = vi.spyOn(console, "warn");
  context.mocks.browser.visibilityState("visible");
  attach.mockReturnValueOnce("deny");
  await setupPage({ context, path: "/workflows" });
  await screen.findByRole("heading", { name: "Workflows" });
  await waitFor(() => {
    expect(warnings).toHaveBeenCalledWith(
      expect.any(String),
      "realtime channel attach failed",
      expect.objectContaining({
        channelState: "failed",
        error: expect.objectContaining({ code: 40_160, statusCode: 401 }),
      }),
    );
  });
  expect(attach).toHaveBeenCalledTimes(1);
  expect(presence).not.toHaveBeenCalled();
});
