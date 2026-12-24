import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import { getAction } from "./connector-integrations-test-helpers.ts";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import {
  connectorPermissionsContract,
  type ApplyConnectorPermissions,
} from "@okouai/api-contracts/contracts/connector-permissions";
import { UNKNOWN_PERMISSION_GRANT } from "@okouai/connectors/firewall-contracts";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";

import {
  connectorPermissionsResponse,
  type ConnectorPermissionFixture,
} from "../../../__tests__/connector-permissions.ts";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { permissionMetadata } from "./chat-capability-connector-test-helpers.ts";
import {
  completedConversation,
  createChatCapabilityHelpers,
  FIRST_CAPABILITY_RUN_ID,
  readyChat,
  RUN_PATH,
  RUN_THREAD_ID,
  type CapturedChatSend,
} from "./chat-capability-test-helpers.ts";

import {
  completedEvent,
  publishRunUpdate,
  revokedInputEvent,
} from "./chat-run-test-fixtures.ts";
import { mockAuthorizationCallbackThread } from "./authorization-callback-test-helpers.ts";

const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);
const NOW = "2026-11-20T08:00:00.000Z";
const CALENDAR = "calendar-service";
const REPORTS = "reports-service";
const SERVICES: Readonly<Record<string, string>> = {
  [CALENDAR]: "Calendar Service",
  [REPORTS]: "Reports Service",
};
const SCOPES: Readonly<Record<string, readonly string[]>> = {
  [CALENDAR]: ["events:read", "events:write"],
  [REPORTS]: ["reports:read", "reports:export"],
};
const ASSISTANT_TEXT = "I need a few permissions to build the weekly report.";

type GrantWrites = Record<string, ApplyConnectorPermissions["grants"]>;

function batchLink(items: readonly unknown[], expiresIn?: string): string {
  const url = new URL("/connectors/permissions/batch", "https://app.okou.ai");
  url.searchParams.set("orgId", "org_default");
  url.searchParams.set("userId", "test-user-123");
  url.searchParams.set("items", JSON.stringify(items));
  url.searchParams.set("action", "allow");
  if (expiresIn) {
    url.searchParams.set("expiresIn", expiresIn);
  }
  return url.href;
}

function mockServiceMetadata(
  respondFor: (connectorSlug: string) => Promise<"ok" | "forbidden"> = () => {
    return Promise.resolve("ok");
  },
  scopes = SCOPES,
): void {
  context.mocks.api(
    connectorCatalogContract.permissions,
    async ({ params, respond }) => {
      const label = SERVICES[params.connectorSlug];
      if (!label) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Connector not found" },
        });
      }
      if ((await respondFor(params.connectorSlug)) === "forbidden") {
        return respond(403, {
          error: { code: "FORBIDDEN", message: "Metadata unavailable" },
        });
      }
      return respond(200, {
        permissions: permissionMetadata({
          connectorSlug: params.connectorSlug,
          label,
          permissions: scopes[params.connectorSlug] ?? [],
        }),
      });
    },
  );
}

/**
 * The member's saved grants. Each write is kept per connector, so a test can
 * read exactly which grants the batch asked the server to change.
 */
function mockSavedGrants(
  initial: readonly ConnectorPermissionFixture[] = [],
  loaded?: Promise<void>,
  save?: Promise<void>,
): GrantWrites {
  let grants = [...initial];
  const writes: GrantWrites = {};
  context.mocks.api(
    connectorPermissionsContract.get,
    async ({ query, respond }) => {
      await loaded;
      return respond(200, connectorPermissionsResponse(query, grants));
    },
  );
  context.mocks.api(
    connectorPermissionsContract.apply,
    async ({ body, respond }) => {
      if (body.target.kind !== "builtin") {
        throw new Error("Expected a built-in connector target");
      }
      const { connectorSlug } = body.target;
      writes[connectorSlug] = body.grants;
      await save;
      grants = [
        ...grants.filter((grant) => {
          return !(
            grant.connectorSlug === connectorSlug &&
            body.grants.some((written) => {
              return written.permission === grant.permission;
            })
          );
        }),
        ...body.grants.map((written) => {
          return {
            connectorSlug,
            permission: written.permission,
            action: written.action,
            expiresAt:
              written.expiresIn === "always"
                ? null
                : "2026-11-21T08:00:00.000Z",
          };
        }),
      ];
      return respond(200, connectorPermissionsResponse(body.target, grants));
    },
  );
  return writes;
}

async function openChatWithAction(link: string): Promise<void> {
  mockNow(new Date(NOW), context.signal);
  installCapabilityChat({
    events: completedConversation(`${ASSISTANT_TEXT}\n\n${link}`),
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
  });
  await readyChat();
  await expect(screen.findByText(ASSISTANT_TEXT)).resolves.toBeInTheDocument();
}

async function openBatchCard(link: string): Promise<HTMLElement> {
  await openChatWithAction(link);
  return await screen.findByTestId("permission-batch-action-card");
}

function buttonNamed(
  name: string,
  container: HTMLElement,
): HTMLElement | undefined {
  return queryAllByRoleFast("button", container).find((candidate) => {
    return candidate.textContent?.replace(/\s+/gu, " ").trim() === name;
  });
}

async function openReview(
  card: HTMLElement,
  label = "Review permissions",
): Promise<HTMLElement> {
  const review = await waitFor(() => {
    const found = buttonNamed(label, card);
    if (!found) {
      throw new Error("Expected the " + label + " button");
    }
    return found;
  });
  click(review);
  return await screen.findByRole("dialog", {
    name: "Allow the following permissions",
  });
}

async function serviceGroup(
  review: HTMLElement,
  name: string,
): Promise<HTMLElement> {
  const heading = await within(review).findByRole("heading", { name });
  const group = heading.closest("section");
  if (!group) {
    throw new Error(`Expected the ${name} permission group`);
  }
  return group;
}

async function clickAllow(review: HTMLElement, name: string): Promise<void> {
  const button = await waitFor(() => {
    const found = buttonNamed(name, review);
    expect(found).toBeEnabled();
    return found as HTMLElement;
  });
  click(button);
}

async function allow(review: HTMLElement, name: string): Promise<void> {
  await clickAllow(review, name);
  await waitFor(() => {
    expect(review).not.toBeInTheDocument();
  });
}

function callbackBatchLink() {
  const link = new URL(
    batchLink([
      { connectorSlug: CALENDAR, permission: "events:read" },
      { connectorSlug: REPORTS, permission: "reports:read" },
    ]),
  );
  link.searchParams.set("threadId", RUN_THREAD_ID);
  link.searchParams.set("callbackPrompt", "Continue the summary");
  return link.href;
}

const BATCH_EVENT_ID = "a031a765-7f60-3fc1-a0d5-83eec0c5bd2b";

async function openCallbackBatch({
  initial = [],
  history = [],
  save,
}: {
  initial?: readonly ConnectorPermissionFixture[];
  history?: ReturnType<typeof completedConversation>;
  save?: Promise<void>;
} = {}) {
  mockNow(new Date(NOW), context.signal);
  const writes = mockSavedGrants(initial, undefined, save);
  mockServiceMetadata();
  const sends: CapturedChatSend[] = [];
  const events = completedConversation(callbackBatchLink());
  events.push(
    completedEvent({
      id: "first-completed",
      runId: FIRST_CAPABILITY_RUN_ID,
      seqId: 3,
    }),
    ...history,
  );
  installCapabilityChat({
    events,
    onSend(send) {
      sends.push(send);
    },
  });
  mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  const card = await screen.findByTestId("permission-batch-action-card");
  return { card, sends, writes, events };
}

test("only the selected occurrence of a repeated permission batch opens a dialog", async () => {
  mockSavedGrants();
  mockServiceMetadata();
  const link = batchLink([
    { connectorSlug: CALENDAR, permission: "events:read" },
    { connectorSlug: REPORTS, permission: "reports:read" },
  ]);
  await openChatWithAction(`${link}\n\nAnother request\n\n${link}`);
  const cards = await screen.findAllByTestId("permission-batch-action-card");
  expect(cards).toHaveLength(2);
  const review = await openReview(cards[0]!);
  expect(screen.getAllByRole("dialog", { hidden: true })).toHaveLength(1);
  expect(getAction("link", "View permission details", review)).toHaveAttribute(
    "href",
    link,
  );
});

test("choosing permanent access in one review leaves the next batch at its own duration", async () => {
  const writes = mockSavedGrants();
  mockServiceMetadata();
  const items = [
    { connectorSlug: CALENDAR, permission: "events:read" },
    { connectorSlug: REPORTS, permission: "reports:read" },
  ];
  await openChatWithAction(
    `${batchLink(items, "24h")}\n\nAnother request\n\n${batchLink(items)}`,
  );
  const cards = await screen.findAllByTestId("permission-batch-action-card");
  expect(cards).toHaveLength(2);
  const first = await openReview(cards[0]!);
  const duration = within(first).getByLabelText("Permission duration");
  await waitFor(() => {
    expect(duration).toBeEnabled();
  });
  expect(duration).toHaveTextContent("24 hours");
  click(duration);
  click(await screen.findByRole("option", { name: "Always" }));
  expect(duration).toHaveTextContent("Always");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(first).not.toBeInTheDocument();
  });

  const second = await openReview(cards[1]!);
  expect(
    within(second).getByLabelText("Permission duration"),
  ).toHaveTextContent("1 hour");
  expect(writes).toStrictEqual({});
  await allow(second, "Allow all 2 permissions");
  expect(writes).toStrictEqual({
    [CALENDAR]: [
      { permission: "events:read", action: "allow", expiresIn: "1h" },
    ],
    [REPORTS]: [
      { permission: "reports:read", action: "allow", expiresIn: "1h" },
    ],
  });
});

test("a pending permission save cannot close a reopened review", async () => {
  const hold = context.mocks.deferred<void>();
  mockSavedGrants([], undefined, hold.promise);
  mockServiceMetadata();
  const card = await openBatchCard(
    batchLink([
      { connectorSlug: CALENDAR, permission: "events:read" },
      { connectorSlug: REPORTS, permission: "reports:read" },
    ]),
  );
  const user = userEvent.setup();
  const trigger = getAction("button", "Review permissions", card);
  trigger.focus();
  await user.keyboard("{Enter}");
  const review = await screen.findByRole("dialog");
  await clickAllow(review, "Allow all 2 permissions");
  await waitFor(() => {
    expect(buttonNamed("Saving...", review)).toBeDisabled();
  });
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(review).not.toBeInTheDocument();
  });
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });
  await user.keyboard("{Enter}");
  const reopened = await screen.findByRole("dialog");
  hold.resolve();
  await within(card).findByText("Permissions allowed");
  await expect(
    within(reopened).findByText("Permissions allowed"),
  ).resolves.toBeVisible();
  expect(screen.getByRole("dialog")).toBe(reopened);
});

test("Reopening a fully granted batch shows a revoked follow-up from the conversation", async () => {
  const { card, sends, writes } = await openCallbackBatch({
    initial: [
      {
        connectorSlug: CALENDAR,
        permission: "events:read",
        action: "allow",
        expiresAt: null,
      },
      {
        connectorSlug: REPORTS,
        permission: "reports:read",
        action: "allow",
        expiresAt: null,
      },
    ],
    history: [revokedInputEvent(BATCH_EVENT_ID, 5)],
  });
  const details = await openReview(card, "View permission details");
  await within(details).findByText("Permissions allowed");
  expect(within(details).getByText("Follow-up revoked")).toBeInTheDocument();
  expect(within(card).getByText("Follow-up revoked")).toBeInTheDocument();
  expect(sends).toHaveLength(0);
  expect(writes).toStrictEqual({});
});

test("A receipt during batch approval stops the remaining grants and follow-up", async () => {
  const hold = context.mocks.deferred<void>();
  const { card, sends, writes, events } = await openCallbackBatch({
    save: hold.promise,
  });
  const review = await openReview(card);
  await clickAllow(review, "Allow all 2 permissions");
  await waitFor(() => {
    expect(Object.keys(writes)).toStrictEqual([CALENDAR]);
  });
  events.push(revokedInputEvent(BATCH_EVENT_ID, 5));
  publishRunUpdate(RUN_THREAD_ID);
  await within(review).findByText("Follow-up revoked");
  hold.resolve();
  await waitFor(() => {
    expect(review).not.toBeInTheDocument();
  });
  expect(within(card).getByText("Follow-up revoked")).toBeInTheDocument();
  expect(Object.keys(writes)).toStrictEqual([CALENDAR]);
  expect(sends).toHaveLength(0);
});

test("A revoked follow-up leaves the same batch card available for details without granting again", async () => {
  const { card, sends, writes } = await openCallbackBatch();
  context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
    return respond(200, {
      threadId: params.threadId,
      eventId: params.eventId,
      status: "revoked",
      input: { eventId: params.eventId, seqId: 5, createdAt: NOW },
      replacement: null,
      runId: null,
      terminal: null,
    });
  });
  await allow(await openReview(card), "Allow all 2 permissions");
  await within(card).findByText("Follow-up revoked");
  expect(card).toBeInTheDocument();
  const details = await openReview(card, "View permission details");
  expect(within(details).getByText("Follow-up revoked")).toBeInTheDocument();
  expect(buttonNamed("Allow all 2 permissions", details)).toBeUndefined();
  expect(writes).toStrictEqual({});
  expect(sends).toHaveLength(0);
});

test("A late revocation settles a batch even after the follow-up POST lost its response", async () => {
  const { card, events } = await openCallbackBatch();
  const attempts: (string | undefined)[] = [];
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    attempts.push(body.clientEventId);
    return respond(503, {
      error: { code: "SERVICE_UNAVAILABLE", message: "Run dispatch busy" },
    });
  });
  const review = await openReview(card);
  await clickAllow(review, "Allow all 2 permissions");
  await within(card).findByText("Permissions allowed, but could not continue.");
  events.push(revokedInputEvent(BATCH_EVENT_ID, 5));
  publishRunUpdate(RUN_THREAD_ID);
  await within(review).findByText("Follow-up revoked");
  expect(within(card).getByText("Follow-up revoked")).toBeInTheDocument();
  expect(within(card).queryByRole("alert")).toBeNull();
  expect(attempts).toStrictEqual([BATCH_EVENT_ID]);
});

test("A batch sends one continuation under the Android occurrence ID", async () => {
  const { card, sends } = await openCallbackBatch();
  await allow(await openReview(card), "Allow all 2 permissions");
  expect(sends).toMatchObject([
    {
      clientEventId: "a031a765-7f60-3fc1-a0d5-83eec0c5bd2b",
      chatThreadSortEventId: "a031a765-7f60-3fc1-a0d5-83eec0c5bd2b",
    },
  ]);
});

test("Review full scopes grouped by connector and apply the selected duration together", async () => {
  const writes = mockSavedGrants();
  mockServiceMetadata();
  const requestedLink = batchLink([
    { connectorSlug: CALENDAR, permission: "events:read" },
    { connectorSlug: REPORTS, permission: "reports:read" },
    { connectorSlug: CALENDAR, permission: "events:write" },
    { connectorSlug: REPORTS, permission: UNKNOWN_PERMISSION_GRANT },
  ]);
  const card = await openBatchCard(requestedLink);
  const review = await openReview(card);
  expect(getAction("link", "View permission details", review)).toHaveAttribute(
    "href",
    requestedLink,
  );

  const calendar = await serviceGroup(review, "Calendar Service");
  expect(within(calendar).getByText("events:read")).toBeInTheDocument();
  expect(within(calendar).getByText("Use events:read.")).toBeInTheDocument();
  expect(within(calendar).getByText("events:write")).toBeInTheDocument();
  expect(within(calendar).getByText("Use events:write.")).toBeInTheDocument();
  const reports = await serviceGroup(review, "Reports Service");
  expect(within(reports).getByText("reports:read")).toBeInTheDocument();
  expect(within(reports).getByText("Use reports:read.")).toBeInTheDocument();
  expect(within(reports).getByText("other endpoints")).toBeInTheDocument();
  expect(within(reports).getByText("Other endpoints")).toBeInTheDocument();

  const user = userEvent.setup();
  const duration = within(review).getByRole("combobox", {
    name: "Permission duration",
  });
  await waitFor(() => {
    expect(duration).toBeEnabled();
  });
  await user.click(duration);
  const day = await waitFor(() => {
    const option = queryAllByRoleFast("option").find((candidate) => {
      return candidate.textContent?.trim() === "24 hours";
    });
    if (!option) {
      throw new Error("Expected the 24 hours option");
    }
    return option;
  });
  await user.click(day);
  await waitFor(() => {
    expect(duration).toHaveTextContent("24 hours");
  });

  await allow(review, "Allow all 4 permissions");

  expect(writes).toStrictEqual({
    [CALENDAR]: [
      { permission: "events:read", action: "allow", expiresIn: "24h" },
      { permission: "events:write", action: "allow", expiresIn: "24h" },
    ],
    [REPORTS]: [
      {
        permission: UNKNOWN_PERMISSION_GRANT,
        action: "allow",
        expiresIn: "24h",
      },
      { permission: "reports:read", action: "allow", expiresIn: "24h" },
    ],
  });
  expect(within(card).getByText("Permissions allowed")).toBeInTheDocument();
  const details = await openReview(card, "View permission details");
  await expect(within(details).findByRole("status")).resolves.toHaveTextContent(
    "Permissions allowed",
  );
});

test("an open batch waits for the member to review a refreshed tool catalog before granting same-name permissions", async () => {
  const writes: ApplyConnectorPermissions[] = [];
  const hold = context.mocks.deferred<void>();
  const permissions = ["read_report", "export_report"];
  let tools = false;
  context.mocks.api(connectorPermissionsContract.get, ({ query, respond }) => {
    return respond(200, connectorPermissionsResponse(query, []));
  });
  context.mocks.api(connectorPermissionsContract.apply, ({ body, respond }) => {
    writes.push(body);
    return respond(200, {
      target: body.target,
      grants: body.grants.map(({ permission, action }) => {
        return { permission, action, expiresAt: "2026-11-20T09:00:00.000Z" };
      }),
    });
  });
  context.mocks.api(
    connectorCatalogContract.permissions,
    async ({ params, respond }) => {
      if (tools) {
        await hold.promise;
      }
      return respond(200, {
        permissions: {
          ...permissionMetadata({
            connectorSlug: params.connectorSlug,
            label: tools ? "Report tools" : "Report endpoints",
            permissions,
          }),
          ...(tools ? { supportsUnknownEndpoints: false } : {}),
        },
      });
    },
  );
  const card = await openBatchCard(
    batchLink(
      permissions.map((permission) => {
        return { connectorSlug: REPORTS, permission };
      }),
    ),
  );
  const review = await openReview(card);
  await serviceGroup(review, "Report endpoints");
  const action = "Allow all 2 permissions";
  expect(buttonNamed(action, review)).toBeEnabled();
  tools = true;
  context.mocks.ably.trigger("connectorPermissionUpdated");
  await waitFor(() => {
    expect(buttonNamed(action, review)).toBeDisabled();
  });
  hold.resolve();
  await serviceGroup(review, "Report tools");
  expect(writes).toHaveLength(0);
  await allow(review, action);
  expect(writes).toStrictEqual([
    {
      target: { kind: "builtin", connectorSlug: REPORTS },
      mode: "patch",
      grants: [
        { permission: "export_report", action: "allow", expiresIn: "1h" },
        { permission: "read_report", action: "allow", expiresIn: "1h" },
      ],
    },
  ]);
});

test("The same permission name on two connectors still needs a separate grant for each", async () => {
  mockSavedGrants([
    {
      connectorSlug: CALENDAR,
      permission: "items:read",
      action: "allow",
      expiresAt: null,
    },
  ]);
  mockServiceMetadata(undefined, {
    [CALENDAR]: ["items:read"],
    [REPORTS]: ["items:read"],
  });

  const card = await openBatchCard(
    batchLink([
      { connectorSlug: CALENDAR, permission: "items:read" },
      { connectorSlug: REPORTS, permission: "items:read" },
    ]),
  );

  await expect(
    within(card).findByText("1 permission to allow"),
  ).resolves.toBeInTheDocument();
  const review = await openReview(card);
  const calendar = await serviceGroup(review, "Calendar Service");
  const reports = await serviceGroup(review, "Reports Service");
  expect(within(calendar).getByText("Already allowed")).toBeInTheDocument();
  expect(
    within(reports).queryByText("Already allowed"),
  ).not.toBeInTheDocument();
});

test("Approve only missing scopes without reapplying or extending active grants", async () => {
  // Both active grants end in 30 minutes; a reapplied one would be extended.
  const writes = mockSavedGrants([
    {
      connectorSlug: CALENDAR,
      permission: "events:read",
      action: "allow",
      expiresAt: "2026-11-20T08:30:00.000Z",
    },
    {
      connectorSlug: REPORTS,
      permission: "reports:read",
      action: "allow",
      expiresAt: "2026-11-20T08:30:00.000Z",
    },
  ]);
  mockServiceMetadata();
  const card = await openBatchCard(
    batchLink([
      { connectorSlug: CALENDAR, permission: "events:read" },
      { connectorSlug: REPORTS, permission: "reports:read" },
      { connectorSlug: REPORTS, permission: "reports:export" },
    ]),
  );
  await expect(
    within(card).findByText("1 permission to allow"),
  ).resolves.toBeInTheDocument();
  const review = await openReview(card);
  await serviceGroup(review, "Reports Service");
  expect(within(review).getAllByText("Already allowed")).toHaveLength(2);

  await allow(review, "Allow all 3 permissions");

  expect(writes).toStrictEqual({
    [REPORTS]: [
      { permission: "reports:export", action: "allow", expiresIn: "1h" },
    ],
  });
  expect(within(card).getByText("Permissions allowed")).toBeInTheDocument();
});

test("Keep the whole batch unavailable when one connector's delayed authoritative metadata fails", async () => {
  // No grant write handler: any write would fail as an unhandled request.
  context.mocks.api(connectorPermissionsContract.get, ({ query, respond }) => {
    return respond(200, connectorPermissionsResponse(query, []));
  });
  const release = context.mocks.deferred<void>();
  mockServiceMetadata(async (connectorSlug) => {
    await release.promise;
    return connectorSlug === REPORTS ? "forbidden" : "ok";
  });
  const card = await openBatchCard(
    batchLink([
      { connectorSlug: CALENDAR, permission: "events:read" },
      { connectorSlug: REPORTS, permission: "reports:read" },
      { connectorSlug: REPORTS, permission: "reports:export" },
    ]),
  );
  const review = await openReview(card);
  expect(buttonNamed("Allow all 3 permissions", review)).toBeDisabled();

  release.resolve();

  await expect(within(review).findByRole("alert")).resolves.toHaveTextContent(
    "Could not verify all requested permissions. No permissions can be changed.",
  );
  expect(buttonNamed("Allow all 3 permissions", review)).toBeDisabled();
  const details = queryAllByRoleFast("link", review).find((link) => {
    return link.textContent?.trim() === "View permission details";
  });
  expect(
    new URL(details?.getAttribute("href") ?? "", "https://app.okou.ai")
      .pathname,
  ).toBe("/connectors/permissions/batch");
  expect(within(review).queryByRole("status")).not.toBeInTheDocument();
});

test("Reject the entire batch with an invalid original row", async () => {
  // No grant handlers: the unavailable batch neither reads nor writes grants.
  await openChatWithAction(
    batchLink([
      { connectorSlug: CALENDAR, permission: "events:read" },
      { connectorSlug: REPORTS, permission: 42 },
    ]),
  );

  await expect(
    screen.findByText("Action unavailable"),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByText(
      "This action does not belong to this chat or is no longer valid.",
    ),
  ).toBeInTheDocument();
  expect(
    screen.queryByTestId("permission-batch-action-card"),
  ).not.toBeInTheDocument();
  expect(buttonNamed("Review permissions", document.body)).toBeUndefined();
});

test("A grant receipt missing one requested scope leaves review open with an error", async () => {
  mockServiceMetadata();
  mockSavedGrants();
  context.mocks.api(connectorPermissionsContract.apply, ({ body, respond }) => {
    return respond(
      200,
      connectorPermissionsResponse(body.target, [
        { permission: "events:read", action: "allow", expiresAt: null },
      ]),
    );
  });
  const card = await openBatchCard(
    batchLink([
      { connectorSlug: CALENDAR, permission: "events:read" },
      { connectorSlug: CALENDAR, permission: "events:write" },
    ]),
  );
  const review = await openReview(card);
  const confirm = getAction("button", "Allow all 2 permissions", review);
  await waitFor(() => {
    expect(confirm).toBeEnabled();
  });
  click(confirm);
  await expect(within(review).findByRole("alert")).resolves.toHaveTextContent(
    "Couldn't update permissions",
  );
  expect(review).toBeVisible();
  expect(within(card).queryByText("Permissions allowed")).toBeNull();
});

test("Twenty permissions remain unavailable until both catalogs and saved grants arrive", async () => {
  const catalog = context.mocks.deferred<void>();
  const saved = context.mocks.deferred<void>();
  const scopes = Object.fromEntries(
    [CALENDAR, REPORTS].map((service) => {
      return [
        service,
        Array.from({ length: 10 }, (_, index) => {
          return service + ":view:sheet_" + String(index).padStart(2, "0");
        }),
      ];
    }),
  );
  mockServiceMetadata(async () => {
    await catalog.promise;
    return "ok";
  }, scopes);
  const writes = mockSavedGrants([], saved.promise);
  const rows = Object.entries(scopes).flatMap(([connectorSlug, names]) => {
    return names.map((permission) => {
      return { connectorSlug, permission };
    });
  });
  const card = await openBatchCard(batchLink(rows));
  const review = await openReview(card);
  const panel = within(review);
  await expect(
    panel.findByLabelText("Loading permissions"),
  ).resolves.toBeVisible();
  expect(
    getAction("button", "Allow all 20 permissions", review),
  ).toBeDisabled();
  catalog.resolve();
  for (const [service, names] of Object.entries(scopes)) {
    const section = within(await serviceGroup(review, SERVICES[service]!));
    for (const name of names) {
      expect(section.getByText(name)).toBeVisible();
      expect(section.getByText("Use " + name + ".")).toBeVisible();
    }
  }
  expect(
    getAction("button", "Allow all 20 permissions", review),
  ).toBeDisabled();
  saved.resolve();
  const duration = panel.getByRole("combobox", { name: "Permission duration" });
  await waitFor(() => {
    expect(duration).toBeEnabled();
  });
  await userEvent.click(duration);
  await userEvent.click(await screen.findByRole("option", { name: "Always" }));
  expect(duration).toHaveTextContent("Always");
  await expect(
    panel.findByText(
      "These permissions stay allowed until you change or revoke them.",
    ),
  ).resolves.toBeVisible();
  await allow(review, "Allow all 20 permissions");
  expect(within(card).getByText("Permissions allowed")).toBeVisible();
  for (const [service, names] of Object.entries(scopes)) {
    expect(writes[service]).toStrictEqual(
      names.map((permission) => {
        return {
          permission,
          action: "allow",
          expiresIn: "always",
        };
      }),
    );
  }
});
