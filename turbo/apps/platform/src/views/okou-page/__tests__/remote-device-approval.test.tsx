// @vitest-environment-options {"url":"https://app.okou.ai"}
import {
  chatEventsContract,
  type ChatEventSendBody,
} from "@okouai/api-contracts/contracts/chat-event-send";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import cardStyles from "./remote-device-approval-fixture.css?inline";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { ClerkRuntimeError } from "@clerk/shared/error";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { verifySession } from "../../../test/mocks/clerk-react.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import { promptEvent, publishRunUpdate } from "./chat-run-test-fixtures.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  remoteDevicesContract,
  type RemoteDeviceWireItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { mockNow, now } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";
import {
  createMessageExperienceHelpers,
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  createRemoteDeviceApprovalHelpers,
  deviceId,
  runId,
} from "./remote-device-approval-test-helpers.ts";

const context = testContext();
const { installMessageExperienceChat } =
  createMessageExperienceHelpers(context);
const { authorizationLink, mockResourceHost } =
  createRemoteDeviceApprovalHelpers(context);

test("the reply carries only missing device requests and keeps each one actionable", async () => {
  const device = {
    id: deviceId,
    displayName: "Build Mac",
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [],
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [device] });
  });
  const first = authorizationLink("a0000000-0000-4000-8000-000000000002");
  const second = authorizationLink(
    "a0000000-0000-4000-8000-000000000003",
    "Check the desktop.",
  );
  const callback = `${second}&threadId=${context.resourceId}&callbackPrompt=`;
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      `Checking the device.\n\n${first}`,
      `${first}\n\n${callback}Resum`,
      `Waiting for approval.\n\n${callback}Resume`,
    ].map((content, index) => {
      return {
        id: `request-${index}`,
        role: "assistant" as const,
        content,
        runId,
        seqId: index + 1,
        createdAt: `2026-11-26T06:00:0${index}Z`,
      };
    }),
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  await screen.findByText("Waiting for approval.");
  await screen.findByText("Read the build log.");
  const cards = screen.getAllByTestId("remote-device-approval-card");
  expect(cards).toHaveLength(2);
  expect(within(cards[0]!).getByText("Check the desktop.")).toBeVisible();
  expect(within(cards[1]!).getByText("Read the build log.")).toBeVisible();
  const group = await within(cards[1]!).findByRole("group", {
    name: "Review permissions",
  });
  click(await findFastControl("button", "Cancel", group));
  expect(within(cards[1]!).getByText("Cancelled")).toBeVisible();
  expect(within(cards[1]!).getByText("Read the build log.")).toBeVisible();
  expect(group).not.toBeInTheDocument();
  await expect(
    findFastControl("button", "Cancel", cards[0]!),
  ).resolves.toBeEnabled();
});

test("a device request keeps its scope visible and opens the full multiline reason from its second line", async () => {
  const user = userEvent.setup();
  const reason =
    "Read the build log and check the failed steps in the release directory.\nLeave the build settings unchanged.";
  const link = new URL(authorizationLink(crypto.randomUUID(), reason));
  link.searchParams.set("remoteService", "exec");
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
          batchAccess: true,
          services: [{ service: "exec", action: "ask", expiresAt: null }],
        },
      ],
    });
  });
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "request",
        role: "assistant",
        content: link.href,
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  const title = "Allow Okou to access Build Mac?";
  await within(card).findByText(title);
  const css = document.createElement("style");
  css.textContent = cardStyles;
  document.head.append(css);
  context.signal.addEventListener(
    "abort",
    () => {
      css.remove();
    },
    { once: true },
  );
  const summary = within(card).getByText(/Read the build log/).parentElement!;
  expect(getComputedStyle(summary).whiteSpace).toBe("nowrap");
  expect(getComputedStyle(summary).textOverflow).toBe("ellipsis");
  await user.click(within(card).getByLabelText("View permission details"));
  const preview = await screen.findByRole("dialog");
  expect(within(card).getByText("Run commands")).toBeVisible();
  expect(preview).toHaveTextContent("Run commands");
  expect(preview.textContent).toContain(reason);
  await user.keyboard("{Escape}");
  expect(preview).not.toBeInTheDocument();
  await expect(
    findFastControl("button", "Allow for 1 hour", card),
  ).resolves.toBeEnabled();
});

test("cancelling one device request leaves its policy alone and a later card approves the exact device", async () => {
  const device = {
    id: deviceId,
    displayName: "Build Mac",
    accessAllowed: false,
    accessExpiresAt: null as string | null,
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [{ ...device, connections: [] }] });
  });
  const approvals: unknown[] = [];
  context.mocks.api(
    remoteDevicesContract.approveConnection,
    ({ params, body, respond }) => {
      approvals.push({ threadId: params.threadId, body });
      device.accessAllowed = true;
      device.accessExpiresAt = new Date(now() + 3_600_000).toISOString();
      return respond(200, { ...device });
    },
  );
  const first = authorizationLink("a0000000-0000-4000-8000-000000000002");
  const actionId = "a0000000-0000-4000-8000-000000000003";
  const second = authorizationLink(
    actionId,
    "Check the deployment.",
    "Resume + report",
  );
  const continuations: unknown[] = [];
  installMessageExperienceChat({
    threadId: context.resourceId,
    onSendRequest(body) {
      continuations.push(body);
    },
    chatEvents: [
      {
        id: "approval-message",
        role: "assistant",
        content: `${first}\n\n${second}`,
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const cards = await screen.findAllByTestId("remote-device-approval-card");
  const [firstCard, secondCard] = cards;
  expect(cards).toHaveLength(2);
  await within(firstCard!).findByText("Allow Okou to access Build Mac?");
  click(await findFastControl("button", "Cancel", firstCard!));
  expect(within(firstCard!).getByText("Cancelled")).toBeVisible();
  expect(approvals).toStrictEqual([]);
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  const challenge = createDeferredPromise<void>(context.signal);
  verifySession.mockImplementationOnce(() => {
    return challenge.promise;
  });
  click(await findFastControl("button", "Allow for 1 hour", secondCard!));
  await waitFor(() => {
    expect(verifySession).toHaveBeenCalledTimes(1);
  });
  expect(approvals).toStrictEqual([]);
  challenge.resolve(undefined);
  await within(secondCard!).findByText("Allowed");
  expect(within(firstCard!).getByText("Cancelled")).toBeVisible();
  await waitFor(() => {
    expect(continuations).toMatchObject([
      {
        threadId: context.resourceId,
        prompt: "Resume + report",
        clientEventId: actionId,
      },
    ]);
  });
  expect(approvals).toStrictEqual([
    { threadId: context.resourceId, body: { deviceId } },
  ]);
});

test("dismissing identity verification keeps the device request open without an error", async () => {
  const device = {
    id: deviceId,
    displayName: "Build Mac",
    accessAllowed: false,
    accessExpiresAt: null as string | null,
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [{ ...device, connections: [] }] });
  });
  const approvals: unknown[] = [];
  context.mocks.api(
    remoteDevicesContract.approveConnection,
    ({ params, body, respond }) => {
      approvals.push({ threadId: params.threadId, body });
      device.accessAllowed = true;
      device.accessExpiresAt = new Date(now() + 3_600_000).toISOString();
      return respond(200, { ...device });
    },
  );
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "approval-message",
        role: "assistant",
        content: authorizationLink("a0000000-0000-4000-8000-000000000004"),
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  verifySession.mockRejectedValueOnce(
    new ClerkRuntimeError("User cancelled attempted verification", {
      code: "reverification_cancelled",
    }),
  );
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  click(await findFastControl("button", "Allow for 1 hour", card));
  await waitFor(() => {
    expect(verifySession).toHaveBeenCalledTimes(1);
  });
  await waitFor(() => {
    expect(
      queryFastControl("button", "Allow for 1 hour", card),
    ).not.toBeDisabled();
  });
  expect(
    within(card).queryByText("Could not save the device change."),
  ).not.toBeInTheDocument();
  expect(approvals).toStrictEqual([]);

  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Allowed");
  expect(approvals).toStrictEqual([
    { threadId: context.resourceId, body: { deviceId } },
  ]);
});

test.each(["remoteService", "remoteConnectionApproval"])(
  "rejects an ambiguous computer link with repeated %s",
  async (name) => {
    installMessageExperienceChat({
      threadId: context.resourceId,
      chatEvents: [],
    });
    const url = new URL(authorizationLink(crypto.randomUUID()));
    url.searchParams.set("remoteService", "control");
    url.searchParams.append(
      name,
      name === "remoteService" ? "network" : crypto.randomUUID(),
    );
    await setupPage({ context, path: url.pathname + url.search });
    const dialog = await screen.findByRole("dialog");
    await within(dialog).findByText(
      "This permission link is invalid or unavailable.",
    );
    expect(queryFastControl("button", "Allow for 1 hour", dialog)).toBeNull();
  },
);

test("a remote callback cannot target another chat or use ambiguous thread claims", async () => {
  const otherThread = crypto.randomUUID();
  const link = authorizationLink(crypto.randomUUID(), "Read logs.", "Resume");
  const invalid = [
    link.replace(context.resourceId, otherThread),
    `${link}&threadId=${otherThread}`,
    `${link}&threadId=${context.resourceId}&threadId=${otherThread}`,
    authorizationLink(crypto.randomUUID(), "Read logs.", " "),
  ];
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "invalid-requests",
        role: "assistant",
        content: invalid.join("\n\n"),
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  await expect(
    screen.findAllByText("Action unavailable"),
  ).resolves.toHaveLength(invalid.length);
  expect(screen.queryByTestId("remote-device-approval-card")).toBeNull();
});

test("the exact approval link opens an owner confirmation without a transcript card", async () => {
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
        },
      ],
    });
  });
  const url = new URL(
    authorizationLink(
      "a0000000-0000-4000-8000-000000000004",
      "Read the build log.",
      "Resume after approval",
    ),
  );
  await setupPage({ context, path: `${url.pathname}${url.search}` });
  const dialog = await screen.findByRole("dialog", {
    name: "Allow Okou to access Build Mac?",
  });
  expect(within(dialog).getByText("Read the build log.")).toBeInTheDocument();
  await expect(
    findFastControl("button", "Allow for 1 hour", dialog),
  ).resolves.toBeEnabled();
  click(await findFastControl("button", "Cancel", dialog));
  expect(dialog).not.toBeInTheDocument();
  expect(window.location.search).toBe("");
});

test("opening an approved computer in Chat handles a lost grant and reconnects only on request", async () => {
  const connectionId = "d0000000-0000-4000-8000-000000000001";
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: true,
          accessExpiresAt: null,
          connections: [
            {
              id: connectionId,
              kind: "desktop",
              supportsRemoteDesktop: true,
              displayName: "Desktop",
              lastSeenAt: null,
            },
          ],
        },
      ],
    });
  });
  const attempts: string[] = [];
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond, body }) => {
    attempts.push(body.connectionId);
    if (attempts.length === 3) {
      return respond(503, {
        error: { code: "IROH_RELAY_UNAVAILABLE", message: "Relay unavailable" },
      });
    }
    return attempts.length === 1
      ? respond(403, {
          error: {
            code: "REMOTE_DEVICE_ACCESS_REQUIRED",
            message: "Approval required",
          },
        })
      : respond(409, { error: { code: "HOST_OFFLINE", message: "Offline" } });
  });
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  click(await findFastControl("button", "Remote devices"));
  click(await findFastControl("button", "Desktop"));
  const panel = await screen.findByRole("region", { name: "Build Mac" });
  await expect(
    within(panel).findByText(/Allow access in Remote Devices/),
  ).resolves.toBeInTheDocument();
  const popout = await findFastControl("link", "Open in a new window", panel);
  expect(popout).toHaveAttribute(
    "href",
    `/connectors?scope=remote-control&desktop=${connectionId}`,
  );
  click(await findFastControl("button", "Reconnect", panel));
  await expect(
    within(panel).findByText(/Device unavailable/),
  ).resolves.toBeInTheDocument();
  click(await findFastControl("button", "Reconnect", panel));
  await expect(
    within(panel).findByText(/Could not connect to the desktop/),
  ).resolves.toBeInTheDocument();
  click(await findFastControl("button", "Disconnect", panel));
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
  expect(attempts).toStrictEqual([connectionId, connectionId, connectionId]);
});

test("the open chat device panel updates a temporary grant when it expires", async () => {
  const start = Date.parse("2026-11-27T02:00:00Z");
  const expiresAt = start + 100;
  mockNow(start, context.signal);
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: true,
          accessExpiresAt: new Date(expiresAt).toISOString(),
          connections: [],
        },
      ],
    });
  });
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  click(await findFastControl("button", "Remote devices"));
  click(await findFastControl("button", "Build Mac"));
  await screen.findByRole("combobox", { name: /Build Mac access, Allow/ });

  mockNow(expiresAt, context.signal);
  await expect(
    screen.findByRole("combobox", { name: /Build Mac access, Deny/ }),
  ).resolves.toBeVisible();
});

test("approval card reflects live device access on load and reloads on remoteDevicesChanged", async () => {
  const start = Date.parse("2026-12-08T10:00:00Z");
  mockNow(start, context.signal);
  let device = {
    id: deviceId,
    displayName: "Ethan's Mac Mini",
    accessAllowed: true,
    accessExpiresAt: new Date(start + 3_600_000).toISOString() as string | null,
    connections: [],
  };
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, { devices: [device] });
  });
  const link = authorizationLink("a0000000-0000-4000-8000-000000000009");
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "approval-message",
        role: "assistant",
        content: link,
        runId,
        seqId: 1,
        createdAt: "2026-12-08T09:59:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  await within(card).findByText("Allowed");
  expect(queryFastControl("button", "Allow for 1 hour", card)).toBeNull();
  expect(queryFastControl("button", "Cancel", card)).toBeNull();

  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("remoteDevicesChanged"),
    ).toBeTruthy();
  });

  // Revoking access elsewhere pushes remoteDevicesChanged and restores Allow.
  device = { ...device, accessAllowed: false, accessExpiresAt: null };
  context.mocks.ably.trigger("remoteDevicesChanged");
  await expect(
    findFastControl("button", "Allow for 1 hour", card),
  ).resolves.toBeEnabled();
  expect(within(card).queryByText("Allowed")).toBeNull();

  // The replacement grant has an earlier deadline than the original.
  const replacementExpiry = start + 100;
  device = {
    ...device,
    accessAllowed: true,
    accessExpiresAt: new Date(replacementExpiry).toISOString(),
  };
  context.mocks.ably.trigger("remoteDevicesChanged");
  await within(card).findByText("Allowed");
  expect(queryFastControl("button", "Allow for 1 hour", card)).toBeNull();
  mockNow(replacementExpiry, context.signal);
  await expect(
    findFastControl("button", "Allow for 1 hour", card),
  ).resolves.toBeEnabled();
  expect(within(card).queryByText("Allowed")).toBeNull();
});

test("approval card allows re-approving when an earlier temporary grant has expired on load", async () => {
  const start = Date.parse("2026-12-08T10:00:00Z");
  mockNow(start, context.signal);
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Ethan's Mac Mini",
          accessAllowed: true,
          accessExpiresAt: new Date(start - 1000).toISOString(),
          connections: [],
        },
      ],
    });
  });
  const link = authorizationLink("a0000000-0000-4000-8000-000000000010");
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "approval-message",
        role: "assistant",
        content: link,
        runId,
        seqId: 1,
        createdAt: "2026-12-08T08:59:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  await expect(
    findFastControl("button", "Allow for 1 hour", card),
  ).resolves.toBeEnabled();
  expect(within(card).queryByText("Allowed")).toBeNull();
});

test("a malformed device approval URL explains why access cannot be granted", async () => {
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [],
  });
  const url = new URL(authorizationLink("bad-id"));
  await setupPage({ context, path: url.pathname + url.search });
  const dialog = await screen.findByRole("dialog");
  expect(
    within(dialog).getByText("This permission link is invalid or unavailable."),
  ).toBeInTheDocument();
});

function installControlApproval(
  prompt?: string,
  connections: RemoteDeviceWireItem["connections"] = [],
) {
  const actionId = crypto.randomUUID();
  const link = new URL(authorizationLink(actionId, "Run the build.", prompt));
  link.searchParams.set("remoteService", "control");
  let granted = false;
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections,
          services: [
            {
              service: "exec",
              expiresAt: null,
              action: granted ? "allow" : "ask",
            },
          ],
        },
      ],
    });
  });
  const chatEvents: MockChatEventInput[] = [
    {
      id: "approval-message",
      role: "assistant",
      content: link.href,
      runId,
      seqId: 1,
      createdAt: "2026-11-26T06:00:00Z",
    },
  ];
  const sends: unknown[] = [];
  installMessageExperienceChat({
    threadId: context.resourceId,
    onSendRequest(body) {
      sends.push(body);
    },
    chatEvents,
  });
  return {
    actionId,
    chatEvents,
    link,
    sends,
    setGranted(value: boolean) {
      granted = value;
    },
  };
}

test("an open chat approval stops offering access when the computer goes offline", async () => {
  const { link } = installControlApproval(undefined, [
    {
      id: deviceId,
      kind: "desktop",
      displayName: "Build Mac",
      lastSeenAt: null,
    },
  ]);
  const disconnect = mockResourceHost();
  await setupPage({ context, path: link.pathname });
  const card = await screen.findByTestId("remote-device-approval-card");
  await expect(
    findFastControl("button", "Allow for 1 hour", card),
  ).resolves.toBeEnabled();

  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("computerUseHostsChanged"),
    ).toBeTruthy();
  });
  disconnect();
  await within(card).findByText("This device is unavailable.");
  expect(queryFastControl("button", "Allow for 1 hour", card)).toBeNull();
});

async function loseApprovalResponse(prompt?: string) {
  const { actionId, setGranted, sends } = installControlApproval(prompt);
  context.mocks.http.put(
    `*/api/remote-devices/${deviceId}/service-access`,
    () => {
      setGranted(true);
      return HttpResponse.error();
    },
  );
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText("Could not save the device change.");
  context.mocks.ably.trigger("remoteDevicesChanged");
  await within(card).findByText("Allowed");
  expect(within(card).queryByRole("alert")).toBeNull();
  return { card, actionId, sends, setGranted };
}

test.each(["inline", "dialog"])(
  "an already granted %s request offers only the outstanding follow-up and tracks its chat receipt",
  async (presentation) => {
    const prompt = "Resume the build";
    const { actionId, link, setGranted, sends, chatEvents } =
      installControlApproval(prompt);
    setGranted(true);
    if (presentation === "dialog") {
      chatEvents.length = 0;
    }
    await setupPage({
      context,
      path:
        presentation === "dialog" ? link.pathname + link.search : link.pathname,
    });
    const card =
      presentation === "dialog"
        ? await screen.findByRole("dialog")
        : await screen.findByTestId("remote-device-approval-card");
    await within(card).findByText("Allowed");
    await expect(
      findFastControl("button", "Continue task", card),
    ).resolves.toBeEnabled();
    chatEvents.push(
      promptEvent({
        id: actionId,
        seqId: presentation === "dialog" ? 1 : 3,
        text: prompt,
        createdAt: "2026-11-26T06:00:03Z",
      }),
    );
    publishRunUpdate(context.resourceId);
    await screen.findByText(prompt);
    await waitFor(() => {
      expect(queryFastControl("button", "Continue task", card)).toBeNull();
    });
    expect(within(card).getByText("Allowed")).toBeInTheDocument();
    expect(sends).toStrictEqual([]);
  },
);

test.each(["on load", "on click"])(
  "a server receipt found %s prevents a duplicate follow-up before history catches up",
  async (timing) => {
    const { actionId, setGranted, sends } =
      installControlApproval("Resume the build");
    setGranted(true);
    const lookup = context.mocks.deferred<void>();
    const requested = context.mocks.deferred<void>();
    let recorded = timing === "on load";
    context.mocks.api(
      chatInputStatusContract.get,
      async ({ params, respond }) => {
        expect(params).toMatchObject({
          threadId: context.resourceId,
          eventId: actionId,
        });
        if (!recorded) {
          return respond(200, {
            threadId: params.threadId,
            eventId: params.eventId,
            status: "unavailable",
            input: null,
            replacement: null,
            runId: null,
            terminal: null,
          });
        }
        requested.resolve();
        await lookup.promise;
        return respond(200, {
          threadId: params.threadId,
          eventId: params.eventId,
          status: "queued",
          input: {
            eventId: actionId,
            seqId: 3,
            createdAt: "2026-11-26T06:00:03Z",
          },
          replacement: null,
          runId: null,
          terminal: null,
        });
      },
    );
    await setupPage({ context, path: `/chats/${context.resourceId}` });
    const card = await screen.findByTestId("remote-device-approval-card");
    await within(card).findByText("Allowed");
    if (timing === "on click") {
      const resume = await findFastControl("button", "Continue task", card);
      recorded = true;
      click(resume);
    }
    await requested.promise;
    const busy = card.querySelector("[aria-busy]");
    expect(busy).toHaveAttribute("aria-busy", "true");
    expect(queryFastControl("button", "Continue task", card)).toBeNull();
    lookup.resolve();
    await waitFor(() => {
      expect(busy).toHaveAttribute("aria-busy", "false");
    });
    expect(queryFastControl("button", "Continue task", card)).toBeNull();
    expect(sends).toStrictEqual([]);
  },
);

test("a grant from another client after verification fails offers a manual follow-up", async () => {
  const { setGranted, sends } = installControlApproval("Resume the build");
  context.mocks.http.get(`*${orgContract.reverification.path}`, () => {
    return HttpResponse.error();
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  const allow = await findFastControl("button", "Allow for 1 hour", card);
  click(allow);
  await within(card).findByText("Could not save the device change.");
  expect(allow).toBeEnabled();

  setGranted(true);
  context.mocks.ably.trigger("remoteDevicesChanged");
  await within(card).findByText("Allowed");
  expect(within(card).queryByRole("alert")).toBeNull();
  await expect(
    findFastControl("button", "Continue task", card),
  ).resolves.toBeEnabled();
  expect(sends).toStrictEqual([]);
});

test("a live grant supersedes a lost approval response without a follow-up", async () => {
  const { card, setGranted } = await loseApprovalResponse();
  expect(queryFastControl("button", "Continue task", card)).toBeNull();

  setGranted(false);
  context.mocks.ably.trigger("remoteDevicesChanged");
  await expect(
    findFastControl("button", "Allow for 1 hour", card),
  ).resolves.toBeEnabled();
  expect(within(card).queryByRole("alert")).toBeNull();
});

test("a recovered grant lets the user resume only the original follow-up", async () => {
  const prompt = "Resume the build";
  const { card, actionId, sends } = await loseApprovalResponse(prompt);
  expect(sends).toStrictEqual([]);
  click(await findFastControl("button", "Continue task", card));
  await waitFor(() => {
    expect(sends).toMatchObject([
      { threadId: context.resourceId, prompt, clientEventId: actionId },
    ]);
  });
});

test("a disconnected receipt check keeps the recovered grant and offers a retry", async () => {
  const { card, sends } = await loseApprovalResponse("Resume the build");
  const resume = await findFastControl("button", "Continue task", card);
  context.mocks.http.get(`*${chatInputStatusContract.get.path}`, () => {
    return HttpResponse.error();
  });
  click(resume);
  await within(card).findByText(
    "Device access was granted. The task could not continue.",
  );
  expect(queryFastControl("button", "Continue task", card)).toBeNull();
  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: "unavailable",
      input: null,
      replacement: null,
      runId: null,
      terminal: null,
    });
  });
  click(await findFastControl("button", "Retry", card));
  await expect(
    findFastControl("button", "Continue task", card),
  ).resolves.toBeEnabled();
  expect(within(card).queryByRole("alert")).toBeNull();
  expect(sends).toStrictEqual([]);
});

test("Continue task cannot grant access again if the user revokes it during the receipt check", async () => {
  const { card, sends, setGranted } =
    await loseApprovalResponse("Resume the build");
  const resume = await findFastControl("button", "Continue task", card);
  const receipt = context.mocks.deferred<void>();
  context.mocks.api(
    chatInputStatusContract.get,
    async ({ params, respond }) => {
      await receipt.promise;
      return respond(200, {
        threadId: params.threadId,
        eventId: params.eventId,
        status: "unavailable",
        input: null,
        replacement: null,
        runId: null,
        terminal: null,
      });
    },
  );
  click(resume);
  setGranted(false);
  context.mocks.ably.trigger("remoteDevicesChanged");
  const allow = await findFastControl("button", "Allow for 1 hour", card);
  receipt.resolve();
  await waitFor(() => {
    expect(allow).toBeEnabled();
  });
  expect(within(card).queryByRole("alert")).toBeNull();
  expect(sends).toStrictEqual([]);
});

test("a delayed chat receipt retires the failed follow-up after device approval", async () => {
  const prompt = "Resume the build";
  const { actionId, setGranted, chatEvents } = installControlApproval(prompt);
  context.mocks.api(remoteDevicesContract.setServiceAccess, ({ respond }) => {
    setGranted(true);
    return respond(204);
  });
  context.mocks.http.post("*/api/chat/events", () => {
    return HttpResponse.error();
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  const card = await screen.findByTestId("remote-device-approval-card");
  click(await findFastControl("button", "Allow for 1 hour", card));
  await within(card).findByText(
    "Device access was granted. The task could not continue.",
  );
  expect(queryFastControl("button", "Continue task", card)).toBeEnabled();
  chatEvents.push(
    promptEvent({
      id: actionId,
      seqId: 3,
      text: prompt,
      createdAt: "2026-11-26T06:00:03Z",
    }),
  );
  publishRunUpdate(context.resourceId);
  await screen.findByText(prompt);
  await waitFor(() => {
    expect(queryFastControl("button", "Continue task", card)).toBeNull();
    expect(within(card).queryByRole("alert")).toBeNull();
  });
  expect(within(card).getByText("Allowed")).toBeInTheDocument();
});

function installRemoteBatch() {
  const url = new URL("/remote/permissions/batch", "https://app.okou.ai");
  const request = {
    threadId: context.resourceId,
    actionId: runId,
    callbackPrompt: "Resume the build",
    items: JSON.stringify([
      {
        deviceId,
        service: "control",
        reason: "Run the build",
        operations: ["exec"],
      },
      {
        deviceId,
        service: "network",
        reason: "Check the preview",
        operations: ["forward"],
      },
    ]),
  };
  url.search = new URLSearchParams(request).toString();
  const services: RemoteDeviceWireItem["services"] = [
    { service: "exec", action: "ask", expiresAt: null },
    { service: "forward", action: "ask", expiresAt: null },
  ];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
          services,
          accessDurations: ["1h", "24h"],
        },
      ],
    });
  });
  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: "unavailable",
      input: null,
      replacement: null,
      runId: null,
      terminal: null,
    });
  });
  return { url, request, services };
}

test("one remote card reviews both services and submits a single selected duration", async () => {
  const { url, request } = installRemoteBatch();
  const submissions: unknown[] = [];
  context.mocks.api(remoteDevicesContract.approveBatch, ({ body, respond }) => {
    submissions.push(body);
    return respond(409, {
      error: { code: "CONFLICT", message: "Scope changed" },
    });
  });
  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "remote-batch",
        role: "assistant",
        content: url.href,
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  click(await findFastControl("button", "Review permissions"));
  const review = await screen.findByRole("dialog");
  expect(within(review).getByText("Run the build")).toBeVisible();
  expect(within(review).getByText("Check the preview")).toBeVisible();
  const user = userEvent.setup();
  await user.click(
    within(review).getByRole("combobox", { name: "Permission duration" }),
  );
  await user.click(await screen.findByRole("option", { name: "24 hours" }));
  click(await findFastControl("button", "Allow all 2 permissions", review));
  await waitFor(() => {
    expect(submissions).toStrictEqual([{ ...request, expiresIn: "24h" }]);
  });
  await expect(within(review).findByRole("alert")).resolves.toBeVisible();
});

test.each([
  {
    button: "Allow all 2 permissions",
    decision: { action: "approve", expiresIn: "1h" },
    receipt: "Permissions allowed",
  },
  {
    button: "Deny",
    decision: { action: "deny" },
    receipt: "Denied",
  },
])(
  "a threadless approval link records one decision on $button",
  async ({ button, decision, receipt }) => {
    const { url, request } = installRemoteBatch();
    context.mocks.api(
      remoteDevicesContract.accessRequest,
      ({ params, respond }) => {
        return respond(200, {
          actionId: params.actionId,
          items: request.items,
          status: "pending",
        });
      },
    );
    const decisions: unknown[] = [];
    context.mocks.api(
      remoteDevicesContract.decideAccess,
      ({ params, body, respond }) => {
        decisions.push({ id: params.actionId, body });
        return respond(204);
      },
    );
    await setupPage({
      context,
      path: url.pathname + "?actionId=" + request.actionId,
      featureSwitches: { [FeatureSwitchKey.RemoteAgentSessions]: false },
    });
    await expect(screen.findByText("Build Mac")).resolves.toBeInTheDocument();
    expect(screen.getByText("Check the preview")).toBeInTheDocument();
    click(await findFastControl("button", button));
    await waitFor(() => {
      expect(decisions).toStrictEqual([
        { id: request.actionId, body: decision },
      ]);
    });
    await expect(screen.findByRole("status")).resolves.toHaveTextContent(
      receipt,
    );
    expect(queryFastControl("button", "Deny")).toBeNull();
    expect(queryFastControl("button", "Allow all 2 permissions")).toBeNull();
  },
);

test.each([
  { missing: true, message: "This permission link is invalid or unavailable." },
  {
    missing: false,
    message:
      "Could not verify all requested permissions. No permissions can be changed.",
  },
])(
  "a threadless approval reports the reason it cannot load ($missing)",
  async ({ missing, message }) => {
    const { url, request } = installRemoteBatch();
    if (missing) {
      context.mocks.api(remoteDevicesContract.accessRequest, ({ respond }) => {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Remote device not found" },
        });
      });
    } else {
      context.mocks.http.get(
        `*/api/remote-devices/approval-requests/${request.actionId}`,
        () => {
          return HttpResponse.error();
        },
      );
    }
    await setupPage({
      context,
      path: url.pathname + "?actionId=" + request.actionId,
      featureSwitches: { [FeatureSwitchKey.RemoteAgentSessions]: false },
    });
    await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
      message,
    );
    expect(queryFastControl("button", "Deny")).toBeNull();
    expect(queryFastControl("button", "Allow all 2 permissions")).toBeNull();
  },
);

test("an already decided standalone request shows the other tab's receipt without replaying", async () => {
  const { url, request } = installRemoteBatch();
  let decided = false;
  context.mocks.api(
    remoteDevicesContract.accessRequest,
    ({ params, respond }) => {
      return respond(200, {
        actionId: params.actionId,
        items: request.items,
        status: decided ? "denied" : "pending",
      });
    },
  );
  context.mocks.api(remoteDevicesContract.decideAccess, ({ respond }) => {
    decided = true;
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Already decided" },
    });
  });
  await setupPage({
    context,
    path: url.pathname + "?actionId=" + request.actionId,
    featureSwitches: { [FeatureSwitchKey.RemoteAgentSessions]: false },
  });
  click(await findFastControl("button", "Allow all 2 permissions"));
  await expect(screen.findByRole("status")).resolves.toHaveTextContent(
    "Denied",
  );
  expect(queryFastControl("button", "Deny")).toBeNull();
});

test("the standalone remote review groups services under one computer", async () => {
  const { url } = installRemoteBatch();
  await setupPage({ context, path: url.pathname + url.search });
  await expect(screen.findByText("Build Mac")).resolves.toBeVisible();
  expect(screen.getByText("Check the preview")).toBeVisible();
  await expect(
    findFastControl("button", "Allow all 2 permissions"),
  ).resolves.toBeEnabled();
});

test("an existing remote follow-up receipt prevents grants from a stale standalone page", async () => {
  const { url } = installRemoteBatch();
  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: "revoked",
      input: {
        eventId: params.eventId,
        seqId: 3,
        createdAt: "2026-11-26T06:00:00Z",
      },
      replacement: null,
      runId: null,
      terminal: null,
    });
  });
  await setupPage({ context, path: url.pathname + url.search });
  click(await findFastControl("button", "Allow all 2 permissions"));
  await expect(screen.findByText("Follow-up revoked")).resolves.toBeVisible();
  expect(screen.queryByText("Allow all 2 permissions")).toBeNull();
});

test("a remote batch retries only the follow-up after the grant succeeds", async () => {
  const { url, request, services } = installRemoteBatch();
  const durations: string[] = [];
  const sends: ChatEventSendBody[] = [];
  context.mocks.api(remoteDevicesContract.approveBatch, ({ body, respond }) => {
    durations.push(body.expiresIn);
    for (const service of services) {
      service.action = "allow";
      service.expiresAt = new Date(now() + 24 * 3_600_000).toISOString();
    }
    return respond(204);
  });
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sends.push(body);
    if (sends.length === 1) {
      return respond(503, {
        error: { code: "SERVICE_UNAVAILABLE", message: "Chat unavailable" },
      });
    }
    return respond(201, { threadId: request.threadId });
  });
  await setupPage({ context, path: url.pathname + url.search });
  const duration = await screen.findByLabelText("Permission duration");
  expect(duration).toHaveTextContent("1 hour");
  click(duration);
  click(await screen.findByRole("option", { name: "24 hours" }));
  expect(duration).toHaveTextContent("24 hours");
  expect(durations).toStrictEqual([]);
  click(await findFastControl("button", "Allow all 2 permissions"));
  await screen.findByText(
    "Device access was granted. The task could not continue.",
  );
  click(await findFastControl("button", "Continue task"));
  await expect(
    screen.findByText("Chat continued"),
  ).resolves.toBeInTheDocument();

  expect(durations).toStrictEqual(["24h"]);
  const callback = {
    threadId: request.threadId,
    prompt: request.callbackPrompt,
    clientEventId: request.actionId,
  };
  expect(sends).toMatchObject([callback, callback]);
});

test("a confirmed batch resumes the original chat once using its approval id", async () => {
  const { url, request } = installRemoteBatch();
  const approvals: unknown[] = [];
  const sends: unknown[] = [];
  context.mocks.api(remoteDevicesContract.approveBatch, ({ body, respond }) => {
    approvals.push(body);
    return respond(204);
  });
  installMessageExperienceChat({
    threadId: context.resourceId,
    onSendRequest(body) {
      sends.push(body);
    },
    chatEvents: [
      {
        id: "batch-allow",
        role: "assistant",
        content: url.href,
        runId,
        seqId: 1,
        createdAt: "2026-11-26T06:00:00Z",
      },
    ],
  });
  await setupPage({ context, path: `/chats/${context.resourceId}` });
  click(await findFastControl("button", "Review permissions"));
  const dialog = await screen.findByRole("dialog");
  click(await findFastControl("button", "Allow all 2 permissions", dialog));
  await waitFor(() => {
    expect(sends).toMatchObject([
      {
        threadId: request.threadId,
        prompt: request.callbackPrompt,
        clientEventId: request.actionId,
      },
    ]);
  });
  expect(approvals).toStrictEqual([{ ...request, expiresIn: "1h" }]);
});
