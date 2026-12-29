import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { chatInputStatusContract } from "@okouai/api-contracts/contracts/chat-input-status";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import {
  connectorPermissionsContract,
  type ApplyConnectorPermissions,
} from "@okouai/api-contracts/contracts/connector-permissions";
import { UNKNOWN_PERMISSION_GRANT } from "@okouai/connectors/firewall-contracts";
import { screen, waitFor, within } from "@testing-library/react";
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
  SECOND_CAPABILITY_RUN_ID,
  readyChat,
  RUN_PATH,
  RUN_THREAD_ID,
  type CapturedChatSend,
} from "./chat-capability-test-helpers.ts";

import {
  completedEvent,
  promptEvent,
  publishRunUpdate,
  revokedInputEvent,
} from "./chat-run-test-fixtures.ts";
import { mockAuthorizationCallbackThread } from "./authorization-callback-test-helpers.ts";
const context = testContext();
const { installCapabilityChat } = createChatCapabilityHelpers(context);
const NOW = "2026-11-20T08:00:00.000Z";
const RECORDS = "records-service";
const REPORTS = "reports-service";
const ASSISTANT_TEXT = "I need connector access to prepare the summary.";

type GrantWrite = ApplyConnectorPermissions["grants"][number];

function permissionLink(args: {
  readonly connectorSlug: string;
  readonly permission: string;
  readonly action?: "allow" | "deny";
  readonly expiresIn?: string;
  readonly callbackPrompt?: string;
}): string {
  const url = new URL("/connectors/permissions", "https://app.okou.ai");
  url.searchParams.set("orgId", "org_default");
  url.searchParams.set("userId", "test-user-123");
  url.searchParams.set("connectorSlug", args.connectorSlug);
  url.searchParams.set("permission", args.permission);
  url.searchParams.set("action", args.action ?? "allow");
  if (args.expiresIn) {
    url.searchParams.set("expiresIn", args.expiresIn);
  }
  if (args.callbackPrompt) {
    url.searchParams.set("callbackPrompt", args.callbackPrompt);
    url.searchParams.set("threadId", RUN_THREAD_ID);
  }
  return url.href;
}

function mockConnectorPermissions(
  connectorSlug: string,
  label: string,
  permissions: readonly string[],
  server?: GrantServer,
): void {
  context.mocks.api(
    connectorCatalogContract.permissions,
    async ({ params, respond }) => {
      if (params.connectorSlug !== connectorSlug) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Connector not found" },
        });
      }
      await server?.metadataHold;
      const detail = permissionMetadata({ connectorSlug, label, permissions });
      return respond(200, {
        permissions:
          server?.supportsUnknownEndpoints === false
            ? {
                ...detail,
                supportsUnknownEndpoints: false,
                defaultPolicy: {
                  permissionDefault: "deny",
                  unknownPolicy: "deny",
                },
              }
            : detail,
      });
    },
  );
}

function grantExpiry(write: GrantWrite): string | null {
  const hours = { "1h": 1, "24h": 24, "7d": 168 } as const;
  if (write.action === "deny" || write.expiresIn === "always") {
    return null;
  }
  const duration = hours[write.expiresIn ?? "1h"];
  return new Date(Date.parse(NOW) + duration * 3_600_000).toISOString();
}

interface GrantServer {
  supportsUnknownEndpoints?: boolean;
  metadataHold?: Promise<void>;
  grants: ConnectorPermissionFixture[];
  readable: boolean;
  writable: boolean;
  /** The latest write for each permission. */
  writes: Record<string, GrantWrite>;
  /** Writes for these permissions wait until the test releases them. */
  holds: Map<string, Promise<void>>;
}

/** The member's saved grants for the connectors on the page. */
function mockGrantServer(
  initial: readonly ConnectorPermissionFixture[] = [],
): GrantServer {
  const server: GrantServer = {
    grants: [...initial],
    readable: true,
    writable: true,
    writes: {},
    holds: new Map(),
  };
  context.mocks.api(connectorPermissionsContract.get, ({ query, respond }) => {
    if (!server.readable) {
      return respond(403, {
        error: { code: "FORBIDDEN", message: "Permission status unavailable" },
      });
    }
    return respond(200, connectorPermissionsResponse(query, server.grants));
  });
  context.mocks.api(
    connectorPermissionsContract.apply,
    async ({ body, respond }) => {
      if (body.target.kind !== "builtin") {
        throw new Error("Expected a built-in connector target");
      }
      const { connectorSlug } = body.target;
      for (const write of body.grants) {
        server.writes[write.permission] = write;
        await server.holds.get(write.permission);
      }
      if (!server.writable) {
        return respond(403, {
          error: { code: "FORBIDDEN", message: "Permission update rejected" },
        });
      }
      server.grants = [
        ...server.grants.filter((grant) => {
          return !body.grants.some((write) => {
            return (
              grant.connectorSlug === connectorSlug &&
              write.permission === grant.permission
            );
          });
        }),
        ...body.grants.map((write) => {
          return {
            connectorSlug,
            permission: write.permission,
            action: write.action,
            expiresAt: grantExpiry(write),
          };
        }),
      ];
      return respond(
        200,
        connectorPermissionsResponse(body.target, server.grants),
      );
    },
  );
  return server;
}

async function openPermissionChat(links: readonly string[]): Promise<void> {
  mockNow(new Date(NOW), context.signal);
  installCapabilityChat({
    events: completedConversation([ASSISTANT_TEXT, ...links].join("\n\n")),
  });
  mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  await readyChat();
  await expect(screen.findByText(ASSISTANT_TEXT)).resolves.toBeInTheDocument();
}

function cardOf(description: HTMLElement): HTMLElement {
  const card = description.closest<HTMLElement>(
    '[data-testid="permission-action-card"]',
  );
  if (!card) {
    throw new Error("Expected a permission card around its description");
  }
  return card;
}

async function findCard(permission: string): Promise<HTMLElement> {
  return cardOf(
    await screen.findByText(
      permission === UNKNOWN_PERMISSION_GRANT
        ? "Other endpoints"
        : `Use ${permission}.`,
    ),
  );
}

function cardButton(card: HTMLElement, name: string): HTMLElement | undefined {
  return queryAllByRoleFast("button", card).find((candidate) => {
    return candidate.textContent?.trim() === name;
  });
}

async function confirm(
  card: HTMLElement,
  label = "Allow for 1 hour",
): Promise<void> {
  const button = await waitFor(() => {
    const found = cardButton(card, label);
    expect(found).toBeEnabled();
    return found as HTMLElement;
  });
  click(button);
}

const REPORT_FOLLOWUP = "Reports access is ready. Continue the summary.";
const REPORT_EVENT_ID = "210f3701-d4c4-3a96-8d0c-8aa5a444f4ef";

function reportCallbackLink() {
  return permissionLink({
    connectorSlug: REPORTS,
    permission: "reports.read",
    callbackPrompt: REPORT_FOLLOWUP,
  });
}

async function openReportCards(
  events: ReturnType<typeof completedConversation>,
) {
  mockConnectorPermissions(REPORTS, "Reports Service", ["reports.read"]);
  const sends: CapturedChatSend[] = [];
  installCapabilityChat({
    events,
    onSend(send) {
      sends.push(send);
    },
  });
  mockAuthorizationCallbackThread(context, RUN_THREAD_ID);
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  return sends;
}

async function allowForDay(card: HTMLElement) {
  const more = await waitFor(() => {
    const found = queryAllByRoleFast("button", card).find((candidate) => {
      return candidate.getAttribute("aria-label") === "More options";
    });
    expect(found).toBeEnabled();
    return found as HTMLElement;
  });
  click(more);
  click(await screen.findByText("24 hours"));
  click(cardButton(card, "Allow for 24 hours")!);
}

test("Identical permission links in separate messages answer with their own callback", async () => {
  mockNow(new Date(NOW), context.signal);
  const server = mockGrantServer();
  const link = reportCallbackLink();
  const sends = await openReportCards(completedConversation(link, link));
  await readyChat();
  const cards = screen.getAllByTestId("permission-action-card");
  await allowForDay(cards[1]!);
  await within(cards[1]!).findByText("Allowed");
  expect(server.writes["reports.read"]?.expiresIn).toBe("24h");
  const secondId = "4f8dbb5a-d1a0-3011-871e-51e56eab41c4";
  expect(sends).toMatchObject([
    {
      prompt: REPORT_FOLLOWUP,
      clientEventId: secondId,
      chatThreadSortEventId: secondId,
    },
  ]);
});

test("A queued follow-up can be rejected after reopening two identical granted requests", async () => {
  mockNow(new Date(NOW), context.signal);
  const server = mockGrantServer([
    {
      connectorSlug: REPORTS,
      permission: "reports.read",
      action: "allow",
      expiresAt: null,
    },
  ]);
  const link = reportCallbackLink();
  const eventId = REPORT_EVENT_ID;
  const events = completedConversation(link, link);
  events.push(
    completedEvent({
      id: "first-completed",
      runId: FIRST_CAPABILITY_RUN_ID,
      seqId: 5,
    }),
    completedEvent({
      id: "second-completed",
      runId: SECOND_CAPABILITY_RUN_ID,
      seqId: 6,
    }),
    promptEvent({ id: eventId, text: REPORT_FOLLOWUP, seqId: 7 }),
  );
  const sends = await openReportCards(events);
  await readyChat();
  await waitFor(() => {
    expect(screen.getAllByText("Allowed")).toHaveLength(2);
  });
  const cards = screen.getAllByTestId("permission-action-card");
  events.push({
    id: crypto.randomUUID(),
    eventType: "input.rejected",
    revokesEventId: eventId,
    content: REPORT_FOLLOWUP,
    error: "Not accepted",
    runId: undefined,
    seqId: 8,
    createdAt: NOW,
  });
  publishRunUpdate(RUN_THREAD_ID);
  await within(cards[0]!).findByText("Follow-up rejected");
  expect(within(cards[1]!).getByText("Allowed")).toBeInTheDocument();
  expect(sends).toHaveLength(0);
  expect(server.writes).toStrictEqual({});
});

test("A receipt arriving during a grant settles the request before the follow-up POST", async () => {
  mockNow(new Date(NOW), context.signal);
  const server = mockGrantServer();
  const hold = context.mocks.deferred<void>();
  server.holds.set("reports.read", hold.promise);
  const link = reportCallbackLink();
  const events = completedConversation(link);
  events.push(
    completedEvent({
      id: "first-completed",
      runId: FIRST_CAPABILITY_RUN_ID,
      seqId: 3,
    }),
  );
  const sends = await openReportCards(events);
  const card = await findCard("reports.read");
  await confirm(card);
  await waitFor(() => {
    expect(server.writes["reports.read"]).toBeDefined();
  });
  events.push(revokedInputEvent(REPORT_EVENT_ID, 4));
  publishRunUpdate(RUN_THREAD_ID);
  await within(card).findByText("Follow-up revoked");
  hold.resolve();
  await waitFor(() => {
    expect(card).toHaveAttribute("aria-busy", "false");
  });
  expect(within(card).getByText("Follow-up revoked")).toBeInTheDocument();
  expect(sends).toHaveLength(0);
});

test.each(["rejected", "queued", "wrong-thread"] as const)(
  "A %s follow-up receipt prevents both permission writes and duplicate messages",
  async (status) => {
    const server = mockGrantServer();
    mockConnectorPermissions(REPORTS, "Reports Service", ["reports.read"]);
    await openPermissionChat([reportCallbackLink()]);
    const eventId = REPORT_EVENT_ID;
    let posts = 0;
    context.mocks.api(chatEventsContract.send, ({ respond }) => {
      posts += 1;
      return respond(201, { threadId: RUN_THREAD_ID });
    });
    context.mocks.api(chatInputStatusContract.get, ({ params, respond }) => {
      expect(params.eventId).toBe(eventId);
      return respond(200, {
        threadId:
          status === "wrong-thread"
            ? "c0000000-0000-4000-8000-000000000801"
            : RUN_THREAD_ID,
        eventId,
        input: { eventId, seqId: 5, createdAt: NOW },
        status: status === "wrong-thread" ? "queued" : status,
        runId: null,
        replacement: null,
        terminal: null,
      });
    });
    const card = await findCard("reports.read");
    await confirm(card);
    const expected = {
      rejected: "Follow-up rejected",
      queued: "Follow-up sent",
      "wrong-thread": "Couldn't update permissions",
    };
    await within(card).findByText(expected[status]);
    expect(card).toBeInTheDocument();
    expect(cardButton(card, "Allow for 1 hour")).toBeUndefined();
    expect(server.writes).toStrictEqual({});
    expect(posts).toBe(0);
  },
);

test("Fail closed on permission load and save errors", async () => {
  const followUp = "Records access is ready. Continue the summary.";
  const server = mockGrantServer();
  server.readable = false;
  server.writable = false;
  mockConnectorPermissions(RECORDS, "Records Service", ["records.read"]);
  await openPermissionChat([
    permissionLink({
      connectorSlug: RECORDS,
      permission: "records.read",
      callbackPrompt: followUp,
    }),
  ]);
  const card = await findCard("records.read");

  await expect(
    within(card).findByText("Couldn't load permission status"),
  ).resolves.toBeInTheDocument();
  expect(cardButton(card, "Allow for 1 hour")).toBeUndefined();
  expect(screen.queryByText(followUp)).not.toBeInTheDocument();

  // The permission service recovers and announces fresh permission status.
  server.readable = true;
  context.mocks.ably.trigger("connectorPermissionUpdated");
  await confirm(card);

  await expect(
    within(card).findByText("Couldn't update permissions"),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText(followUp)).not.toBeInTheDocument();
});

test("A saved grant for a permission removed from the catalog cannot be confirmed", async () => {
  mockGrantServer([
    {
      connectorSlug: RECORDS,
      permission: "records.archive",
      action: "allow",
      expiresAt: null,
    },
  ]);
  mockConnectorPermissions(RECORDS, "Records Service", ["records.read"]);

  await openPermissionChat([
    permissionLink({ connectorSlug: RECORDS, permission: "records.archive" }),
  ]);

  // The catalog no longer describes it, so the card names the permission.
  const card = cardOf(await screen.findByText("Allow records.archive"));
  await expect(
    within(card).findByText("Unknown permission"),
  ).resolves.toBeInTheDocument();
  expect(cardButton(card, "Allow for 1 hour")).toBeUndefined();
});

test("Two open Gmail tool cards can approve distinct tools consecutively", async () => {
  const server = mockGrantServer();
  server.supportsUnknownEndpoints = false;
  const connectorSlug = "gmail";
  const permissions = ["trash_message", "create_filter"];
  let preflights = 0;
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    preflights++;
    return respond(200, { enabled: false, required: false });
  });
  mockConnectorPermissions(connectorSlug, "Gmail", permissions, server);
  await openPermissionChat(
    permissions.map((permission) => {
      return permissionLink({ connectorSlug, permission });
    }),
  );
  const first = await findCard("trash_message");
  const second = await findCard("create_filter");
  await within(second).findByText("Allow for 1 hour");
  await confirm(first);
  await within(first).findByText("Allowed");
  await confirm(second);
  await within(second).findByText("Allowed");
  expect(preflights).toBe(2);
  expect(server.writes).toMatchObject({
    trash_message: { action: "allow" },
    create_filter: { action: "allow" },
  });
});

test("An open tool card cannot confirm while a remote permission change is refreshing", async () => {
  const server = mockGrantServer();
  server.supportsUnknownEndpoints = false;
  const connectorSlug = "gmail";
  const permission = "create_filter";
  mockConnectorPermissions(connectorSlug, "Gmail", [permission], server);
  await openPermissionChat([permissionLink({ connectorSlug, permission })]);
  const card = await findCard("create_filter");
  const button = await within(card).findByText("Allow for 1 hour");
  expect(button).toBeEnabled();

  const hold = context.mocks.deferred<void>();
  server.metadataHold = hold.promise;
  context.mocks.ably.trigger("connectorPermissionUpdated");
  await waitFor(() => {
    expect(cardButton(card, "Allow for 1 hour")).toBeDisabled();
  });
  hold.resolve();
  await confirm(card);
  await within(card).findByText("Allowed");
  expect(server.writes[permission]?.action).toBe("allow");
});

test("A granted permission exposes the full operation and expiry in its details", async () => {
  mockNow(new Date(NOW), context.signal);
  const permission =
    "reports.financial-statements.including-unpublished-drafts.read";
  mockGrantServer([
    {
      connectorSlug: REPORTS,
      permission,
      action: "allow",
      expiresAt: "2026-11-21T08:00:00.000Z",
    },
  ]);
  mockConnectorPermissions(REPORTS, "Reports Service", [permission]);
  await openPermissionChat([
    permissionLink({ connectorSlug: REPORTS, permission }),
  ]);
  const card = within(await findCard(permission));
  await card.findByText("Allowed");
  expect(card.getByText("Expires in 24 hours")).toBeInTheDocument();
  click(card.getByLabelText("View permission details"));
  const details = await screen.findByRole("dialog");
  expect(details).toHaveTextContent("Reports Service");
  expect(details).toHaveTextContent(`Use ${permission}.`);
  expect(details).toHaveTextContent("Expires in 24 hours");
});

test("Reflect current connector permission decisions", async () => {
  const server = mockGrantServer([
    {
      connectorSlug: RECORDS,
      permission: "records.read",
      action: "allow",
      expiresAt: "2027-06-01T00:00:00.000Z",
    },
    {
      connectorSlug: RECORDS,
      permission: "records.write",
      action: "deny",
      expiresAt: null,
    },
    {
      connectorSlug: RECORDS,
      permission: "records.archive",
      action: "allow",
      expiresAt: "2025-06-01T00:00:00.000Z",
    },
  ]);
  mockConnectorPermissions(RECORDS, "Records Service", [
    "records.read",
    "records.write",
    "records.archive",
  ]);
  await openPermissionChat([
    permissionLink({ connectorSlug: RECORDS, permission: "records.read" }),
    permissionLink({
      connectorSlug: RECORDS,
      permission: "records.write",
      action: "deny",
    }),
    permissionLink({ connectorSlug: RECORDS, permission: "records.archive" }),
  ]);

  const read = await findCard("records.read");
  await expect(within(read).findByText("Allowed")).resolves.toBeInTheDocument();
  expect(cardButton(read, "Allow for 1 hour")).toBeUndefined();
  const write = await findCard("records.write");
  await expect(
    within(write).findByText("Blocked"),
  ).resolves.toBeInTheDocument();
  const archive = await findCard("records.archive");
  await expect(
    within(archive).findByText("Expired"),
  ).resolves.toBeInTheDocument();
  expect(cardButton(archive, "Allow for 1 hour")).toBeEnabled();

  // Another tab allows the archive permission until 2027.
  server.grants = server.grants.map((grant) => {
    return grant.permission === "records.archive"
      ? { ...grant, expiresAt: "2027-06-01T00:00:00.000Z" }
      : grant;
  });
  context.mocks.ably.trigger("connectorPermissionUpdated");

  await expect(
    within(archive).findByText("Allowed"),
  ).resolves.toBeInTheDocument();
  expect(cardButton(archive, "Allow for 1 hour")).toBeUndefined();
});

test("Permission cards keep the full operation pending and expose callback failure", async () => {
  mockNow(new Date(NOW), context.signal);
  mockGrantServer();
  const events = completedConversation(reportCallbackLink());
  events.push(
    completedEvent({
      id: "first-completed",
      runId: FIRST_CAPABILITY_RUN_ID,
      seqId: 3,
    }),
  );
  await openReportCards(events);
  await readyChat();
  const continuation: {
    prompt?: string;
    clientEventId?: string;
    chatThreadSortEventId?: string;
  } = {};
  const release = context.mocks.deferred<void>();
  context.mocks.api(chatEventsContract.send, async ({ body, respond }) => {
    continuation.prompt = body.prompt;
    continuation.clientEventId = body.clientEventId;
    continuation.chatThreadSortEventId = body.chatThreadSortEventId;
    await release.promise;
    return respond(503, {
      error: { code: "SERVICE_UNAVAILABLE", message: "Run dispatch busy" },
    });
  });
  const card = await findCard("reports.read");

  await confirm(card);

  // The grant is saved and the follow-up chat request is now pending.
  await waitFor(() => {
    expect(continuation.prompt).toBe(REPORT_FOLLOWUP);
  });
  expect(continuation.clientEventId).toBe(REPORT_EVENT_ID);
  expect(continuation.chatThreadSortEventId).toBe(REPORT_EVENT_ID);
  expect(cardButton(card, "Allow for 1 hour")).toHaveAttribute(
    "aria-busy",
    "true",
  );
  expect(within(card).queryByText("Allowed")).toBeNull();

  release.resolve();

  await expect(
    within(card).findByText("Couldn't update permissions"),
  ).resolves.toBeInTheDocument();
  expect(within(card).queryByText("Allowed")).toBeNull();

  events.push(revokedInputEvent(REPORT_EVENT_ID, 5));
  publishRunUpdate(RUN_THREAD_ID);
  await within(card).findByText("Follow-up revoked");
  expect(within(card).queryByText("Couldn't update permissions")).toBeNull();
});

test("Review and confirm connector permissions individually", async () => {
  const followUp = "Exports are allowed. Continue the report.";
  const server = mockGrantServer();
  const exportHold = context.mocks.deferred<void>();
  server.holds.set("exports.run", exportHold.promise);
  mockConnectorPermissions(REPORTS, "Reports Service", [
    "reports.read",
    "reference.read",
    "exports.run",
  ]);
  await openPermissionChat([
    permissionLink({
      connectorSlug: REPORTS,
      permission: "reports.read",
      expiresIn: "7d",
    }),
    permissionLink({
      connectorSlug: REPORTS,
      permission: UNKNOWN_PERMISSION_GRANT,
    }),
    permissionLink({
      connectorSlug: REPORTS,
      permission: "reference.read",
      action: "deny",
    }),
    permissionLink({
      connectorSlug: REPORTS,
      permission: "exports.run",
      callbackPrompt: followUp,
    }),
  ]);

  const reports = await findCard("reports.read");
  await waitFor(() => {
    expect(cardButton(reports, "Allow for 7 days")).toBeEnabled();
  });
  await allowForDay(reports);
  await expect(
    within(reports).findByText("Allowed"),
  ).resolves.toBeInTheDocument();

  const unknown = await findCard(UNKNOWN_PERMISSION_GRANT);
  await confirm(unknown);
  await expect(
    within(unknown).findByText("Allowed"),
  ).resolves.toBeInTheDocument();

  const reference = await findCard("reference.read");
  await confirm(reference, "Block");
  await expect(
    within(reference).findByText("Blocked"),
  ).resolves.toBeInTheDocument();

  const exportsCard = await findCard("exports.run");
  await confirm(exportsCard);
  await waitFor(() => {
    expect(cardButton(exportsCard, "Allow for 1 hour")).toHaveAttribute(
      "aria-busy",
      "true",
    );
  });
  expect(screen.queryByText(followUp)).not.toBeInTheDocument();

  exportHold.resolve();

  await expect(screen.findByText(followUp)).resolves.toBeInTheDocument();
  await expect(
    within(exportsCard).findByText("Allowed"),
  ).resolves.toBeInTheDocument();
  expect(server.writes).toStrictEqual({
    "reports.read": {
      permission: "reports.read",
      action: "allow",
      expiresIn: "24h",
    },
    [UNKNOWN_PERMISSION_GRANT]: {
      permission: UNKNOWN_PERMISSION_GRANT,
      action: "allow",
      expiresIn: "1h",
    },
    "reference.read": { permission: "reference.read", action: "deny" },
    "exports.run": {
      permission: "exports.run",
      action: "allow",
      expiresIn: "1h",
    },
  });
});

test("The operation request names its method, path, reason and grant scope", async () => {
  mockGrantServer();
  mockConnectorPermissions(REPORTS, "Reports Service", ["reports.read"]);
  const link = new URL(
    permissionLink({ connectorSlug: REPORTS, permission: "reports.read" }),
  );
  link.searchParams.set("method", "GET");
  link.searchParams.set("path", "/monthly-reports");
  link.searchParams.set("reason", "Prepare monthly summary");
  await openPermissionChat([link.href]);
  const card = await findCard("reports.read");
  await waitFor(() => {
    return expect(cardButton(card, "Allow for 1 hour")).toBeEnabled();
  });
  expect(card).toHaveTextContent("GET /monthly-reports");
  expect(card).toHaveTextContent("Prepare monthly summary");
  expect(card).toHaveTextContent("All your accounts and chats");
  click(within(card).getByLabelText("View permission details"));
  const details = await screen.findByRole("dialog");
  expect(details).toHaveTextContent("Reports Service");
  expect(details).toHaveTextContent("GET /monthly-reports");
  expect(details).toHaveTextContent("Prepare monthly summary");
});
