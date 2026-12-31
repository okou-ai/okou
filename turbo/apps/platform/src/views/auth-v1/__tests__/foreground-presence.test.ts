import { act, screen, waitFor, within } from "@testing-library/react";
import { SESSION_TOKEN_EXPIRED_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import { sessionOutputChannelName } from "@okouai/api-contracts/validators/realtime";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { setupSentryLogger } from "../../../lib/sentry.ts";
import {
  createTestRuntime,
  type TestContext,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";
import {
  findLink,
  promptEvent,
  RUN_PATH,
  RUN_THREAD_ID,
} from "../../okou-page/__tests__/chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "../../okou-page/__tests__/chat-test-helpers.ts";
import {
  billingStatus,
  installQueuePageFixture,
  queueResponse,
} from "../../queue-page/__tests__/queue-page-test-helpers.ts";

const context = testContext();
const presenceEnter = 2;
const {
  attach,
  presence,
  closed,
  server,
  channelAttach,
  channelDetach,
  shortTimeouts,
  mode,
  authorized,
  foreground,
  org,
  denied,
  action,
  deniedChannels,
} = vi.hoisted(() => {
  const foreground = "user-org-foreground:test-user-123:org_default";
  const org = "org:org_default";
  return {
    foreground,
    org,
    deniedChannels: [
      org,
      foreground,
      "user:test-user-123",
      "user-org:test-user-123:org_default",
    ],
    denied: { code: 40_160, statusCode: 401, message: "Capability denied" },
    // Ably protocol actions.
    action: {
      ack: 1,
      connected: 4,
      close: 7,
      closed: 8,
      error: 9,
      attach: 10,
      attached: 11,
      detach: 12,
      detached: 13,
      presence: 14,
      message: 15,
      auth: 17,
    },
    mode: { presence: 1 << 16, subscribe: 1 << 18 },
    shortTimeouts: vi.fn<() => boolean>(),
    attach: vi.fn<() => "timeout" | "deny" | undefined>(),
    presence:
      vi.fn<(action: number, visibility: DocumentVisibilityState) => void>(),
    closed: vi.fn<() => void>(),
    server: vi.fn<(frame: object) => void>(),
    channelAttach: vi.fn<(name: string) => void>(),
    channelDetach: vi.fn<(name: string) => void>(),
    authorized: vi.fn<(token: string) => void>(),
  };
});

// Ably captures WebSocket at import time. Simulate only the server so the real
// SDK owns channel timers, reattachment and the presence queue.
vi.mock("ably/modular", async (importOriginal) => {
  const mocks = await importOriginal<typeof import("../../../mocks/ably.ts")>();

  class Socket {
    onopen?: () => void;
    onmessage?: (event: MessageEvent) => void;

    private token: string | null;

    constructor(url: string) {
      this.token = new URL(url).searchParams.get("access_token");
      server.mockImplementation((frame) => {
        this.receive(frame);
      });
      queueMicrotask(() => {
        this.onopen?.();
        this.connected();
      });
    }

    private connected() {
      this.receive({
        action: action.connected,
        connectionId: "test-connection",
        connectionDetails: {
          clientId: "test-user-123",
          connectionKey: "key",
        },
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
        auth: { accessToken: string };
      } = JSON.parse(data);
      const { channel } = frame;
      if (frame.action === action.auth) {
        this.token = frame.auth.accessToken;
        authorized(this.token);
        this.connected();
      } else if (frame.action === action.attach) {
        channelAttach(channel);
        // Chat tests control when the server acknowledges a run attachment.
        if (channel.startsWith("run-output:")) {
          return;
        }
        const response = channel === foreground ? attach() : undefined;
        if (response === "timeout") {
          return;
        }
        if (
          response === "deny" ||
          (this.token === "limited" && deniedChannels.includes(channel))
        ) {
          this.receive({
            action: action.error,
            channel,
            error: denied,
          });
          return;
        }
        this.receive({
          action: action.attached,
          channel,
          flags: channel === foreground ? mode.presence : mode.subscribe,
        });
        // The first resumed message can immediately follow ATTACHED.
        if (this.token === "restored" && channel === org) {
          this.receive({
            action: action.message,
            channel,
            messages: [{ name: "runQueueChanged", data: null }],
          });
        }
      } else if (frame.action === action.detach) {
        channelDetach(channel);
        this.receive({ action: action.detached, channel });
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
        const transport = shortTimeouts()
          ? { realtimeRequestTimeout: 200, channelRetryTimeout: 50 }
          : {};
        super({ ...options, ...transport, transports: ["web_socket"] });
      }
    },
  };
});

async function openChatDuringAttach() {
  const { reports } = context.mocks.sentry();
  setupSentryLogger();
  const runId = crypto.randomUUID();
  const channel = sessionOutputChannelName(
    "test-user-123",
    "org_default",
    runId,
  );
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    activeRunIds: [runId],
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        seqId: 1,
        runId,
        text: "Review invoices",
      }),
    ],
  });
  await setupPage({ context, path: RUN_PATH });
  await screen.findByText("Review invoices");
  await waitFor(() => {
    expect(channelAttach).toHaveBeenCalledWith(channel);
  });
  return { channel, runId, reports };
}

test("Leaving a chat during attach releases the idle run channel after confirmation", async () => {
  const { channel, reports } = await openChatDuringAttach();
  click(await findLink("Workflows"));
  await screen.findByRole("heading", { name: "Workflows" });
  expect(channelDetach).not.toHaveBeenCalledWith(channel);
  server({ action: action.attached, channel, flags: mode.subscribe });
  await waitFor(() => {
    expect(channelDetach).toHaveBeenCalledWith(channel);
  });
  expect(reports).toStrictEqual([]);
});

test("Returning to a chat before attach completes streams the first reply without a subscription error", async () => {
  const { channel, runId, reports } = await openChatDuringAttach();
  click(await findLink("Workflows"));
  await screen.findByRole("heading", { name: "Workflows" });
  window.history.back();
  await screen.findByText("Review invoices");

  server({ action: action.attached, channel, flags: mode.subscribe });
  server({
    action: action.message,
    channel,
    messages: [
      {
        name: runId,
        data: {
          threadId: RUN_THREAD_ID,
          runId,
          eventId: crypto.randomUUID(),
          runEventId: "invoices",
          createdAt: "2026-12-30T10:00:00.000Z",
          chunkIndex: 0,
          delta: "Three invoices are overdue.",
        },
      },
    ],
  });
  await screen.findByText("Three invoices are overdue.");
  expect(reports).toStrictEqual([]);
  expect(channelDetach).not.toHaveBeenCalledWith(channel);
});

test.each([
  denied,
  { code: 90_000, statusCode: 500, message: "Unable to attach" },
])(
  "An active run still reports Ably attachment failure $code",
  async (error) => {
    const { channel, reports } = await openChatDuringAttach();
    server({ action: action.error, channel, error });
    await waitFor(() => {
      expect(reports).toMatchObject([{ type: "exception", error }]);
    });
  },
);

async function showUntilAttach(runtime: TestContext) {
  const tab = runtime.mocks.browser.visibilityState("hidden");
  shortTimeouts.mockReturnValueOnce(true);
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
  shortTimeouts.mockReturnValueOnce(true);
  attach.mockReturnValueOnce("timeout");
  await setupPage({ context, path: "/workflows" });
  await screen.findByRole("heading", { name: "Workflows" });
  await waitFor(() => {
    expect(presence.mock.calls).toStrictEqual([[presenceEnter, "visible"]]);
  });
  expect(attach).toHaveBeenCalledTimes(2);
});

async function expireSessionDuringAttach() {
  const { reports } = context.mocks.sentry();
  setupSentryLogger();
  const warnings = vi.spyOn(console, "warn");
  const expired = context.mocks.deferred<void>();
  let token: string | null = "initial";
  context.mocks.http.get("*" + platformRealtimeTokenContract.get.path, () => {
    if (token !== null) {
      return HttpResponse.json({ token });
    }
    expired.resolve();
    return HttpResponse.json(
      { error: { code: "UNAUTHORIZED", message: "Not authenticated" } },
      { status: 401, headers: { [SESSION_TOKEN_EXPIRED_HEADER]: "1" } },
    );
  });

  await showUntilAttach(context);
  token = null;
  server({ action: action.auth });
  await expired.promise;
  expect(attach).toHaveBeenCalledTimes(1);

  return {
    async renew(grant: string) {
      token = grant;
      server({ action: action.auth });
      await waitFor(() => {
        expect(authorized).toHaveBeenCalledWith(grant);
      });
    },
    async expectRecovery(...codes: number[]) {
      await waitFor(() => {
        expect(presence.mock.calls).toStrictEqual([[presenceEnter, "visible"]]);
      });
      const failures = warnings.mock.calls.filter(([, message]) => {
        return (
          message === "realtime channel attach failed" ||
          message === "foreground presence update failed"
        );
      });
      expect(failures).toMatchObject(
        codes.map((code) => {
          return [
            expect.any(String),
            "realtime channel attach failed",
            { error: { code } },
          ];
        }),
      );
      expect(reports).toMatchObject([
        { type: "exception", error: { code: 90_007 } },
      ]);
    },
  };
}

test("An authorized channel recovers after session expiry and a foreground attach timeout", async () => {
  const session = await expireSessionDuringAttach();
  await session.expectRecovery();

  await session.renew("restored");
  expect(presence).toHaveBeenCalledTimes(1);
});

test("A denied foreground retry after session expiry waits for a new grant", async () => {
  const session = await expireSessionDuringAttach();
  attach.mockReturnValueOnce("deny");
  await screen.findByText("Live updates paused");

  await session.renew("initial");
  expect(attach).toHaveBeenCalledTimes(2);
  expect(presence).not.toHaveBeenCalled();

  await session.renew("restored");
  await session.expectRecovery(denied.code);
  await waitFor(() => {
    expect(screen.queryByText("Live updates paused")).toBeNull();
  });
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

test("Denied channels at startup pause live updates until the user refreshes", async () => {
  const reload = vi.spyOn(window.location, "reload");
  const { reports } = context.mocks.sentry();
  setupSentryLogger();
  context.mocks.browser.visibilityState("visible");
  context.mocks.api(platformRealtimeTokenContract.get, ({ respond }) => {
    return respond(200, { token: "limited" });
  });
  await setupPage({ context, path: "/workflows" });
  const paused = await screen.findByText("Live updates paused");
  const notice = paused.closest<HTMLElement>('[role="alert"]')!;
  expect(presence).not.toHaveBeenCalled();
  click(within(notice).getByText("Refresh"));
  expect(reload).toHaveBeenCalledTimes(1);
  expect(reports).toHaveLength(1);
});

test("Channels denied during delivery resume queue updates and presence only with a new grant", async () => {
  context.mocks.browser.visibilityState("visible");
  const warnings = vi.spyOn(console, "warn");
  const { reports } = context.mocks.sentry();
  setupSentryLogger();
  let token = "initial";
  context.mocks.api(platformRealtimeTokenContract.get, ({ respond }) => {
    return respond(200, { token });
  });
  const queue = (active: number) => {
    return queueResponse({
      tier: "team",
      limit: 7,
      active,
      available: 7 - active,
      memberUsage: [],
    });
  };
  const api = installQueuePageFixture(context, {
    billing: billingStatus({ concurrencyLimit: 7 }),
    queue: queue(6),
    role: "member",
  });
  await setupPage({
    context,
    path: "/?pnl_type=queue",
  });
  await screen.findByText("6 of 7 in use");
  await waitFor(() => {
    expect(presence).toHaveBeenCalledTimes(1);
  });
  for (const channel of deniedChannels) {
    server({ action: action.error, channel, error: denied });
  }
  const paused = await screen.findByText("Live updates paused");
  const notice = paused.closest<HTMLElement>("[data-sonner-toast]")!;
  expect(within(notice).getByText("Refresh")).toBeEnabled();
  server({ action: action.auth });
  await waitFor(() => {
    expect(authorized).toHaveBeenCalledWith(token);
  });
  // An unaffected member channel still drives updates during the denial.
  api.setQueueResponse(queue(5));
  server({
    action: action.message,
    channel: "user-org:test-user-123:org_default:member",
    messages: [{ name: "billing:changed", data: null }],
  });
  await screen.findByText("5 of 7 in use");
  expect(attach).toHaveBeenCalledTimes(1);
  api.setQueueResponse(queue(4));
  token = "restored";
  server({ action: action.auth });
  await waitFor(() => {
    expect(presence).toHaveBeenCalledTimes(2);
  });
  expect(
    warnings.mock.calls.filter(([, message]) => {
      return message === "realtime channel attach failed";
    }),
  ).toHaveLength(1);
  for (const channel of deniedChannels) {
    expect(
      channelAttach.mock.calls.filter(([name]) => {
        return name === channel;
      }),
    ).toHaveLength(2);
  }
  expect(reports).toStrictEqual([]);
  await screen.findByText("4 of 7 in use");
  await waitFor(() => {
    expect(screen.queryByText("Live updates paused")).toBeNull();
  });
});

test("Switching workspaces closes the previous realtime connection during renewal", async () => {
  const renewing = context.mocks.deferred<AbortSignal>();
  let renew = false;
  context.mocks.api(
    platformRealtimeTokenContract.get,
    ({ respond, never, request }) => {
      if (renew) {
        renewing.resolve(request.signal);
        return never();
      }
      return respond(200, { token: "current" });
    },
  );
  context.mocks.browser.visibilityState("visible");
  await setupPage({ context, path: "/workflows" });
  await screen.findByRole("heading", { name: "Workflows" });
  await waitFor(() => {
    expect(presence).toHaveBeenCalledWith(presenceEnter, "visible");
  });
  server({ action: action.error, channel: org, error: denied });
  await screen.findByText("Live updates paused");
  renew = true;
  server({ action: action.auth });
  const pending = await renewing.promise;
  act(() => {
    context.mocks.clerk().organization({
      activeOrg: { id: "org_second", name: "Second workspace" },
      memberships: [{ id: "org_second" }],
    });
    context.mocks.clerk().stateChanged();
  });
  await waitFor(() => {
    expect(closed).toHaveBeenCalledTimes(1);
    expect(screen.queryByText("Live updates paused")).toBeNull();
  });
  expect(pending.aborted).toBeTruthy();
});
