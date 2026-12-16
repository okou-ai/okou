import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  connectorAccountsContract,
  type ConnectorAccountConnection,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { chatConnectorOverviewFixture } from "./chat-composer-connectors-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findEnabledButton,
  publishRunUpdate,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";

const context = testContext();
const origin = "https://app.okou.ai";

function makeAccount(
  id: string,
  displayName: string,
  connectionStatus: "connected" | "reconnect-required" = "connected",
  connectorSlug: "github" | "slack" = "github",
): ConnectorAccountConnection {
  return {
    id,
    target: { kind: "builtin", connectorSlug },
    displayName,
    isDefault: false,
    authMethod: "oauth",
    connectionStatus,
    reconnectReason: null,
    externalId: id,
    externalUsername: null,
    externalEmail: null,
    oauthScopes: null,
    tokenExpiresAt: null,
    createdAt: "2026-09-01T00:00:00Z",
    updatedAt: "2026-09-01T00:00:00Z",
    missingRequiredFields: [],
    configuredFieldKeys: [],
  };
}

function approvalUrl(
  connectionId: string,
  requestId: string,
  prompt: string,
  connectorSlug: "github" | "slack" = "github",
) {
  return (
    origin +
    `/connectors/accounts/${connectionId}/member-approval?` +
    new URLSearchParams({
      threadId: RUN_THREAD_ID,
      callbackPrompt: prompt,
      kind: "builtin",
      connectorSlug,
      requestId,
    }).toString()
  );
}

function reconnectUrl(connectionId: string, prompt: string) {
  return (
    origin +
    `/connectors/github/reconnect/${connectionId}?` +
    new URLSearchParams({
      threadId: RUN_THREAD_ID,
      callbackPrompt: prompt,
    }).toString()
  );
}

function installAccounts(
  accounts: Map<string, ConnectorAccountConnection>,
  allowedById: Map<string, boolean>,
) {
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      const account = accounts.get(params.connectionId);
      return account
        ? respond(200, account)
        : respond(404, {
            error: { code: "NOT_FOUND", message: "Account removed" },
          });
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.accountPolicies,
    ({ query, respond }) => {
      const slug = query.kind === "builtin" ? query.connectorSlug : null;
      return respond(
        200,
        [...accounts.values()]
          .filter((account) => {
            return (
              slug === null ||
              (account.target.kind === "builtin" &&
                account.target.connectorSlug === slug)
            );
          })
          .map((account) => {
            const allowed = allowedById.get(account.id) ?? false;
            return {
              connectionId: account.id,
              allowed,
              enabled: allowed,
              expiresAt: null,
            };
          }),
      );
    },
  );
  context.mocks.api(
    chatConnectorAccessContract.approveAccount,
    ({ params, respond }) => {
      allowedById.set(params.connectionId, true);
      return respond(200, {
        connectionId: params.connectionId,
        allowed: true,
        enabled: true,
        expiresAt: null,
      });
    },
  );
  context.mocks.api(chatEventsContract.send, ({ respond }) => {
    return respond(201, { threadId: RUN_THREAD_ID });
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
}

const idA = "a0000000-0000-4000-8000-000000000001";
const idB = "b0000000-0000-4000-8000-000000000002";
const idC = "c0000000-0000-4000-8000-000000000003";

test("mixed approval and reconnect cards for the same builtin account sync immediately on 404 without affecting other accounts", async () => {
  const accounts = new Map([
    [idA, makeAccount(idA, "GitHub A", "reconnect-required", "github")],
    [idB, makeAccount(idB, "GitHub B", "connected", "github")],
  ]);
  const allowedById = new Map([
    [idA, true],
    [idB, true],
  ]);
  installAccounts(accounts, allowedById);
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "m1",
        runId,
        seqId: 1,
        text: [
          approvalUrl(idA, crypto.randomUUID(), "Approve A", "github"),
          reconnectUrl(idA, "Reconnect A"),
          approvalUrl(idB, crypto.randomUUID(), "Approve B", "github"),
        ].join("\n\n"),
      }),
      completedEvent({ id: "d1", runId, seqId: 2 }),
    ],
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const approvalCards = await screen.findAllByTestId(
    "connector-account-action-card",
  );
  const reconnectCard = await screen.findByTestId("connector-action-card");
  expect(approvalCards).toHaveLength(2);
  await findEnabledButton("Continue", approvalCards[0]!);
  await findEnabledButton("Continue", approvalCards[1]!);
  await findEnabledButton("Reconnect", reconnectCard);

  // Removing A and clicking Reconnect updates BOTH the reconnect card and A's approval card
  // immediately without waiting for connector:changed, while B stays available.
  accounts.delete(idA);
  click(await findEnabledButton("Reconnect", reconnectCard));
  await waitFor(() => {
    expect(screen.getAllByTestId("unavailable-action-card")).toHaveLength(1);
    expect(
      screen.getAllByTestId("connector-account-action-card-unavailable"),
    ).toHaveLength(1);
  });
  const remainingApprovalCards = screen.getAllByTestId(
    "connector-account-action-card",
  );
  expect(remainingApprovalCards).toHaveLength(1);
  await within(remainingApprovalCards[0]!).findByText(/GitHub B/);
  await findEnabledButton("Continue", remainingApprovalCards[0]!);
});

test("clicking an approval card after silent account removal also marks a sibling reconnect card unavailable", async () => {
  const accounts = new Map([
    [idA, makeAccount(idA, "GitHub A", "reconnect-required", "github")],
    [idB, makeAccount(idB, "GitHub B", "reconnect-required", "github")],
  ]);
  const allowedById = new Map([
    [idA, true],
    [idB, true],
  ]);
  installAccounts(accounts, allowedById);
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "m1",
        runId,
        seqId: 1,
        text: [
          approvalUrl(idA, crypto.randomUUID(), "Approve A", "github"),
          reconnectUrl(idA, "Reconnect A"),
          reconnectUrl(idB, "Reconnect B"),
        ].join("\n\n"),
      }),
      completedEvent({ id: "d1", runId, seqId: 2 }),
    ],
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const approvalCard = await screen.findByTestId(
    "connector-account-action-card",
  );
  const reconnectCards = await screen.findAllByTestId("connector-action-card");
  expect(reconnectCards).toHaveLength(2);
  await findEnabledButton("Continue", approvalCard);
  await findEnabledButton("Reconnect", reconnectCards[0]!);
  await findEnabledButton("Reconnect", reconnectCards[1]!);

  accounts.delete(idA);
  click(await findEnabledButton("Continue", approvalCard));
  await waitFor(() => {
    expect(screen.getAllByTestId("unavailable-action-card")).toHaveLength(1);
    expect(
      screen.getAllByTestId("connector-account-action-card-unavailable"),
    ).toHaveLength(1);
  });
  const remainingReconnectCards = screen.getAllByTestId(
    "connector-action-card",
  );
  expect(remainingReconnectCards).toHaveLength(1);
  await within(remainingReconnectCards[0]!).findByText(/GitHub B/);
  await findEnabledButton("Reconnect", remainingReconnectCards[0]!);
});

test.each([
  { label: "A,B,C", ids: [idA, idB, idC] },
  { label: "A,A,B", ids: [idA, idA, idB] },
  { label: "A,A,A", ids: [idA, idA, idA] },
] as const)(
  "member approval cards [$label] update visible state on permission change notification",
  async ({ ids }) => {
    const accounts = new Map([
      [idA, makeAccount(idA, "Account A")],
      [idB, makeAccount(idB, "Account B")],
      [idC, makeAccount(idC, "Account C")],
    ]);
    const allowedById = new Map([
      [idA, false],
      [idB, false],
      [idC, false],
    ]);
    installAccounts(accounts, allowedById);
    const urls = ids.map((id, idx) => {
      return approvalUrl(id, crypto.randomUUID(), `Task ${idx + 1}`);
    });
    const runId = crypto.randomUUID();
    createChatRunFixtures(context).installRunChat({
      threadId: RUN_THREAD_ID,
      chatEvents: [
        assistantEvent({
          id: "m1",
          runId,
          seqId: 1,
          text: urls.join("\n\n"),
        }),
        completedEvent({ id: "d1", runId, seqId: 2 }),
      ],
    });
    await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
    const cards = await screen.findAllByTestId("connector-account-action-card");
    expect(cards).toHaveLength(3);
    for (const card of cards) {
      await findEnabledButton("Allow for 1h", card);
    }

    for (const id of ids) {
      allowedById.set(id, true);
    }
    await waitFor(() => {
      expect(
        context.mocks.ably.hasSubscription("connectorAccountAccessChanged"),
      ).toBeTruthy();
      expect(
        context.mocks.ably.hasSubscription("connector:changed"),
      ).toBeTruthy();
    });
    context.mocks.ably.trigger("connectorAccountAccessChanged");
    for (const card of cards) {
      await findEnabledButton("Continue", card);
    }
  },
);

test("connector:changed refreshes matching builtin connector cards without affecting other connectors", async () => {
  const accounts = new Map([
    [idA, makeAccount(idA, "GitHub A", "connected", "github")],
    [idB, makeAccount(idB, "GitHub B", "connected", "github")],
    [idC, makeAccount(idC, "Slack C", "connected", "slack")],
  ]);
  const allowedById = new Map([
    [idA, false],
    [idB, false],
    [idC, false],
  ]);
  installAccounts(accounts, allowedById);
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "m1",
        runId,
        seqId: 1,
        text: [
          approvalUrl(idA, crypto.randomUUID(), "Task A", "github"),
          reconnectUrl(idA, "Reconnect A"),
          approvalUrl(idB, crypto.randomUUID(), "Task B", "github"),
          approvalUrl(idC, crypto.randomUUID(), "Task C", "slack"),
        ].join("\n\n"),
      }),
      completedEvent({ id: "d1", runId, seqId: 2 }),
    ],
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const cards = await screen.findAllByTestId("connector-account-action-card");
  expect(cards).toHaveLength(3);
  for (const card of cards) {
    await findEnabledButton("Allow for 1h", card);
  }
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("connector:changed"),
    ).toBeTruthy();
  });

  accounts.set(
    idA,
    makeAccount(idA, "GitHub A", "reconnect-required", "github"),
  );
  accounts.set(idC, makeAccount(idC, "Slack C", "reconnect-required", "slack"));
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "github" });
  await within(cards[0]!).findByText(/Reconnect required/i);
  expect(within(cards[2]!).queryByText(/Reconnect required/i)).toBeNull();
});

test.each([
  { label: "A,B,C", ids: [idA, idB, idC] },
  { label: "A,A,B", ids: [idA, idA, idB] },
  { label: "A,A,A", ids: [idA, idA, idA] },
] as const)(
  "member approval cards [$label] arriving sequentially keep prior cards visible and ready",
  async ({ ids }) => {
    const accounts = new Map([
      [idA, makeAccount(idA, "Account A")],
      [idB, makeAccount(idB, "Account B")],
      [idC, makeAccount(idC, "Account C")],
    ]);
    const allowedById = new Map([
      [idA, false],
      [idB, false],
      [idC, false],
    ]);
    installAccounts(accounts, allowedById);
    const runId1 = crypto.randomUUID();
    const events = [
      assistantEvent({
        id: "m1",
        runId: runId1,
        seqId: 1,
        text: approvalUrl(ids[0], crypto.randomUUID(), "Task 1"),
      }),
      completedEvent({ id: "d1", runId: runId1, seqId: 2 }),
    ];
    createChatRunFixtures(context).installRunChat({
      threadId: RUN_THREAD_ID,
      chatEvents: events,
    });
    await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
    await findEnabledButton(
      "Allow for 1h",
      await screen.findByTestId("connector-account-action-card"),
    );

    const runId2 = crypto.randomUUID();
    events.push(
      assistantEvent({
        id: "m2",
        runId: runId2,
        seqId: 3,
        text: approvalUrl(ids[1], crypto.randomUUID(), "Task 2"),
      }),
      completedEvent({ id: "d2", runId: runId2, seqId: 4 }),
    );
    publishRunUpdate();
    await waitFor(() => {
      expect(
        screen.getAllByTestId("connector-account-action-card"),
      ).toHaveLength(2);
    });
    await findEnabledButton(
      "Allow for 1h",
      screen.getAllByTestId("connector-account-action-card")[1]!,
    );

    const runId3 = crypto.randomUUID();
    events.push(
      assistantEvent({
        id: "m3",
        runId: runId3,
        seqId: 5,
        text: approvalUrl(ids[2], crypto.randomUUID(), "Task 3"),
      }),
      completedEvent({ id: "d3", runId: runId3, seqId: 6 }),
    );
    publishRunUpdate();
    await waitFor(() => {
      expect(
        screen.getAllByTestId("connector-account-action-card"),
      ).toHaveLength(3);
    });
    for (const card of screen.getAllByTestId("connector-account-action-card")) {
      await findEnabledButton("Allow for 1h", card);
    }
  },
);

test("clicking A after silent revocation prompts for approval without continuing, and a new card reflects silent disconnect", async () => {
  const accounts = new Map([
    [idA, makeAccount(idA, "Account A")],
    [idB, makeAccount(idB, "Account B")],
    [idC, makeAccount(idC, "Account C")],
  ]);
  const allowedById = new Map([
    [idA, true],
    [idB, true],
    [idC, true],
  ]);
  installAccounts(accounts, allowedById);
  const runId = crypto.randomUUID();
  const events = [
    assistantEvent({
      id: "m1",
      runId,
      seqId: 1,
      text: [
        approvalUrl(idA, crypto.randomUUID(), "Task A"),
        approvalUrl(idB, crypto.randomUUID(), "Task B"),
        approvalUrl(idC, crypto.randomUUID(), "Task C"),
      ].join("\n\n"),
    }),
    completedEvent({ id: "d1", runId, seqId: 2 }),
  ];
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: events,
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const cards = await screen.findAllByTestId("connector-account-action-card");
  for (const card of cards) {
    await findEnabledButton("Continue", card);
  }

  allowedById.set(idA, false);
  click(await findEnabledButton("Continue", cards[0]!));
  await findEnabledButton("Allow for 1h", cards[0]!);
  await findEnabledButton("Continue", cards[1]!);
  await findEnabledButton("Continue", cards[2]!);
  expect(allowedById.get(idA)).toBeFalsy();

  // Silent account disconnect without an Ably event is reflected when a new card for A arrives.
  accounts.set(idA, makeAccount(idA, "Account A", "reconnect-required"));
  const runId2 = crypto.randomUUID();
  events.push(
    assistantEvent({
      id: "m2",
      runId: runId2,
      seqId: 3,
      text: approvalUrl(idA, crypto.randomUUID(), "Task A2"),
    }),
    completedEvent({ id: "d2", runId: runId2, seqId: 4 }),
  );
  publishRunUpdate();
  await waitFor(() => {
    expect(screen.getAllByTestId("connector-account-action-card")).toHaveLength(
      4,
    );
  });
  const card4 = screen.getAllByTestId("connector-account-action-card")[3]!;
  await within(card4).findByText(/Reconnect required/i);
  await findEnabledButton("Continue", cards[1]!);
  await findEnabledButton("Continue", cards[2]!);
});

test("catalog-reconnect cards for the same account become unavailable together without affecting sibling accounts", async () => {
  const accounts = new Map([
    [idA, makeAccount(idA, "Work GitHub", "reconnect-required")],
    [idB, makeAccount(idB, "Personal GitHub", "reconnect-required")],
  ]);
  installAccounts(accounts, new Map());
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "m1",
        runId,
        seqId: 1,
        text: [
          reconnectUrl(idA, "Task 1"),
          reconnectUrl(idA, "Task 2"),
          reconnectUrl(idA, "Task 3"),
          reconnectUrl(idB, "Task 4"),
        ].join("\n\n"),
      }),
      completedEvent({ id: "d1", runId, seqId: 2 }),
    ],
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const cards = await screen.findAllByTestId("connector-action-card");
  expect(cards).toHaveLength(4);
  for (const card of cards) {
    await findEnabledButton("Reconnect", card);
  }

  accounts.delete(idA);
  click(await findEnabledButton("Reconnect", cards[0]!));
  await waitFor(() => {
    expect(screen.getAllByTestId("unavailable-action-card")).toHaveLength(3);
  });
  const remaining = screen.getAllByTestId("connector-action-card");
  expect(remaining).toHaveLength(1);
  await within(remaining[0]!).findByText(/Personal GitHub/);
  await findEnabledButton("Reconnect", remaining[0]!);
});

test("connectorAccountAccessChanged updates Slack approval card while sibling GitHub reconnect cards stay ready", async () => {
  const accounts = new Map([
    [idA, makeAccount(idA, "Slack A", "connected", "slack")],
    [idB, makeAccount(idB, "GitHub B", "reconnect-required", "github")],
    [idC, makeAccount(idC, "GitHub C", "reconnect-required", "github")],
  ]);
  const allowedById = new Map([[idA, false]]);
  installAccounts(accounts, allowedById);
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "m1",
        runId,
        seqId: 1,
        text: [
          approvalUrl(idA, crypto.randomUUID(), "Approve Slack A", "slack"),
          reconnectUrl(idB, "Reconnect GitHub B"),
          reconnectUrl(idC, "Reconnect GitHub C"),
        ].join("\n\n"),
      }),
      completedEvent({ id: "d1", runId, seqId: 2 }),
    ],
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const approvalCard = await screen.findByTestId(
    "connector-account-action-card",
  );
  const reconnectCards = await screen.findAllByTestId("connector-action-card");
  expect(reconnectCards).toHaveLength(2);
  await findEnabledButton("Allow for 1h", approvalCard);
  for (const card of reconnectCards) {
    await findEnabledButton("Reconnect", card);
  }
  await waitFor(() => {
    expect(
      context.mocks.ably.hasSubscription("connectorAccountAccessChanged"),
    ).toBeTruthy();
  });

  allowedById.set(idA, true);
  context.mocks.ably.trigger("connectorAccountAccessChanged");
  await findEnabledButton("Continue", approvalCard);
  for (const card of screen.getAllByTestId("connector-action-card")) {
    await findEnabledButton("Reconnect", card);
  }
});

async function openAndCloseConnectorsOverview(
  accounts: Map<string, ConnectorAccountConnection>,
) {
  const githubAccounts = [...accounts.values()].filter((account) => {
    return (
      account.target.kind === "builtin" &&
      account.target.connectorSlug === "github"
    );
  });
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      return respond(200, [
        chatConnectorOverviewFixture({
          target: { kind: "builtin", connectorSlug: "github" },
          label: "GitHub",
          accounts: githubAccounts,
        }),
      ]);
    },
  );
  click(await findFastControl("button", "Connectors"));
  const list = await screen.findByRole("list", { name: "Connectors" });
  await within(list).findByText("GitHub");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("dialog", { name: "Connectors" })).toBeNull();
  });
}

test("returning window focus restores and clears the reconnect hint on an approval card without connector:changed", async () => {
  const accounts = new Map([
    [idA, makeAccount(idA, "GitHub A", "connected", "github")],
  ]);
  const allowedById = new Map([[idA, true]]);
  installAccounts(accounts, allowedById);
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: [
      assistantEvent({
        id: "m1",
        runId,
        seqId: 1,
        text: approvalUrl(idA, crypto.randomUUID(), "Approve A", "github"),
      }),
      completedEvent({ id: "d1", runId, seqId: 2 }),
    ],
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const card = await screen.findByTestId("connector-account-action-card");
  await findEnabledButton("Continue", card);
  expect(within(card).queryByText(/Reconnect required/i)).toBeNull();

  await openAndCloseConnectorsOverview(accounts);

  window.dispatchEvent(new Event("blur"));
  accounts.set(
    idA,
    makeAccount(idA, "GitHub A", "reconnect-required", "github"),
  );
  window.dispatchEvent(new Event("focus"));
  await within(card).findByText(/Reconnect required/i);

  window.dispatchEvent(new Event("blur"));
  accounts.set(idA, makeAccount(idA, "GitHub A", "connected", "github"));
  window.dispatchEvent(new Event("focus"));
  await waitFor(() => {
    expect(within(card).queryByText(/Reconnect required/i)).toBeNull();
  });
});

test("window focus updates reconnect hint when a reconnect card registered before an approval card for the same account", async () => {
  const accounts = new Map([
    [idA, makeAccount(idA, "GitHub A", "connected", "github")],
    [idB, makeAccount(idB, "GitHub B", "reconnect-required", "github")],
  ]);
  const allowedById = new Map([[idA, true]]);
  installAccounts(accounts, allowedById);
  const runId1 = crypto.randomUUID();
  const events = [
    assistantEvent({
      id: "m1",
      runId: runId1,
      seqId: 1,
      text: [
        reconnectUrl(idA, "Reconnect A"),
        reconnectUrl(idB, "Reconnect B"),
      ].join("\n\n"),
    }),
    completedEvent({ id: "d1", runId: runId1, seqId: 2 }),
  ];
  createChatRunFixtures(context).installRunChat({
    threadId: RUN_THREAD_ID,
    chatEvents: events,
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const reconnectCards = await screen.findAllByTestId("connector-action-card");
  expect(reconnectCards).toHaveLength(2);
  for (const reconnectCard of reconnectCards) {
    await findEnabledButton("Reconnect", reconnectCard);
  }

  const runId2 = crypto.randomUUID();
  events.push(
    assistantEvent({
      id: "m2",
      runId: runId2,
      seqId: 3,
      text: approvalUrl(idA, crypto.randomUUID(), "Approve A", "github"),
    }),
    completedEvent({ id: "d2", runId: runId2, seqId: 4 }),
  );
  publishRunUpdate();
  const approvalCard = await screen.findByTestId(
    "connector-account-action-card",
  );
  await findEnabledButton("Continue", approvalCard);
  expect(within(approvalCard).queryByText(/Reconnect required/i)).toBeNull();

  await openAndCloseConnectorsOverview(accounts);

  window.dispatchEvent(new Event("blur"));
  accounts.set(
    idA,
    makeAccount(idA, "GitHub A", "reconnect-required", "github"),
  );
  window.dispatchEvent(new Event("focus"));
  await within(approvalCard).findByText(/Reconnect required/i);

  window.dispatchEvent(new Event("blur"));
  accounts.set(idA, makeAccount(idA, "GitHub A", "connected", "github"));
  window.dispatchEvent(new Event("focus"));
  await waitFor(() => {
    expect(within(approvalCard).queryByText(/Reconnect required/i)).toBeNull();
  });
});
