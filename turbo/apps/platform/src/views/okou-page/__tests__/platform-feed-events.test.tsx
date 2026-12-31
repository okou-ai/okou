import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  feedContract,
  type AutomationDisabledEvent,
  type PlatformEvent,
} from "@okouai/api-contracts/contracts/feed";
import {
  workflowAutomationsContract,
  workflowsDetailContract,
  type WorkflowDetailResponse,
  type WorkflowAutomationSummary,
} from "@okouai/api-contracts/contracts/workflows";
import { act, screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
const context = testContext();
function pausedEvent(): AutomationDisabledEvent {
  const time = "2026-11-05T03:00:00Z";
  return {
    id: crypto.randomUUID(),
    type: "event",
    sourceType: "platform-event",
    createdAt: time,
    updatedAt: time,
    expiresAt: null,
    priority: 10,
    state: { status: "active" },
    content: {
      eventType: "automation-disabled",
      automationId: crypto.randomUUID(),
      workflowId: crypto.randomUUID(),
      workspaceId: "org_default",
      automationName: "Daily work summary",
      disabledAt: time,
      consecutiveFailures: 3,
      recoveryScheduled: true,
    },
  };
}

function pathTo({ content }: AutomationDisabledEvent) {
  return (
    "/workflows/" +
    content.workflowId +
    "/automations?automationId=" +
    content.automationId +
    "&workspaceId=" +
    content.workspaceId
  );
}

function showEvents(items: PlatformEvent[]) {
  context.mocks.api(feedContract.summary, ({ respond }) => {
    return respond(200, {
      unreadCount: 0,
      hasUnread: false,
      firstItem: items[0] ?? null,
    });
  });
  context.mocks.api(feedContract.list, ({ respond }) => {
    return respond(200, { items });
  });
  return setupPage({
    context,
    path: "/for-you",
  });
}

async function redeliverEvents(
  items: PlatformEvent[],
  ...events: PlatformEvent[]
) {
  items.splice(0);
  act(() => {
    context.mocks.ably.trigger("agentSuggestionsChanged");
  });
  await screen.findByText("All caught up");
  items.push(...events);
  act(() => {
    context.mocks.ably.trigger("agentSuggestionsChanged");
  });
}

function workflow(
  item: AutomationDisabledEvent,
  lifecycle?: "active" | "retired",
) {
  const automation: WorkflowAutomationSummary = {
    id: item.content.automationId,
    ownerUserId: "user_default",
    chatThreadId: null,
    kind: "schedule",
    enabled: Boolean(lifecycle),
    official: null,
    nextRunAt: null,
    lastRunAt: null,
    schedule: { type: "loop", intervalSeconds: 3600 },
    scheduleSummary: "Every hour",
  };
  const detail: WorkflowDetailResponse = {
    id: item.content.workflowId,
    name: "warehouse-report",
    displayName: "Warehouse report",

    description: "Review shipments",
    visibility: "private",
    ownerUserId: "user_default",
    createdAt: item.createdAt,
    createdByUserId: "user_default",
    updatedByUserId: "user_default",
    updatedAt: item.updatedAt,
    instruction: "Review shipments every hour",
    files: null,
    recap: null,
    fileContents: null,
    automations: lifecycle === "retired" ? [] : [automation],
    canManage: !lifecycle,
    canPublish: false,
    importSource: null,
    official: lifecycle
      ? {
          definitionName: "warehouse-report",
          definitionLifecycle: lifecycle,
          installationState: "installed",
          readOnly: true,
        }
      : null,
  };
  context.mocks.api(workflowsDetailContract.get, ({ respond }) => {
    return respond(200, detail);
  });
  return automation;
}

test("a saved notification keeps the workspace and automation when opening Skills", async () => {
  const item = pausedEvent();
  context.mocks.api(workflowAutomationsContract.get, ({ respond }) => {
    return respond(404, { error: { code: "NOT_FOUND", message: "Missing" } });
  });
  await setupPage({
    context,
    path: pathTo(item),
    featureSwitches: { [FeatureSwitchKey.WorkflowAsSkills]: true },
  });
  await screen.findByText("Automation not found or you do not have access");
  expect(location.pathname + location.search).toBe(
    pathTo(item).replace("/workflows/", "/skills/"),
  );
  await expect(
    findFastControl("link", "Back to skills"),
  ).resolves.toHaveAttribute("href", "/skills");
});

test("A saved automation link checks access inside the workspace panel", async () => {
  const item = pausedEvent();
  workflow(item);
  context.mocks.api(workflowAutomationsContract.get, ({ respond }) => {
    return respond(403, { error: { code: "FORBIDDEN", message: "Private" } });
  });
  await setupPage({
    context,
    path: pathTo(item),
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  const panel = screen.getByTestId("chat-thread-sidebar-pane");
  await within(panel).findByText(
    "Automation not found or you do not have access",
  );
  expect(location.pathname).toBe("/");
  expect(panel).not.toHaveTextContent("Warehouse report");
});

test("platform-feed-events-008 an inaccessible automation offers the workflows return link", async () => {
  const item = pausedEvent();
  context.mocks.api(workflowAutomationsContract.get, ({ respond }) => {
    return respond(404, { error: { code: "NOT_FOUND", message: "Missing" } });
  });
  await setupPage({ context, path: pathTo(item) });
  await screen.findByText("Automation not found or you do not have access");
  await expect(
    findFastControl("link", "Back to workflows"),
  ).resolves.toHaveAttribute("href", "/workflows");
  expect(screen.queryByRole("tablist")).not.toBeInTheDocument();
  expect(queryAllByRoleFast("tab")).toHaveLength(0);
  expect(document.body).not.toHaveTextContent(item.content.workflowId);
  expect(document.body).not.toHaveTextContent(item.content.automationId);
  expect(queryFastControl("button", "Try again")).toBeNull();
  expect(queryFastControl("button", "Enable")).toBeNull();
});

test("platform-feed-events-010 an unrecognized workspace is redacted in the destination", async () => {
  const item = pausedEvent();
  item.content.workspaceId = "org_removed_warehouse";
  await setupPage({
    context,
    path: pathTo(item),
    auth: {
      user: { id: "user_default", fullName: "Warehouse member" },
      organization: {
        activeOrg: { id: "org_default", name: "Warehouse" },
        memberships: [
          {
            id: "present-membership",
            organization: { id: "org_default", name: "Warehouse" },
          },
        ],
      },
    },
  });
  await screen.findByText("Automation not found or you do not have access");
  expect(document.body).not.toHaveTextContent(item.content.workspaceId);
});

test("a confirmed enable leaves only the reminder to dismiss after a feed refresh", async () => {
  const item = pausedEvent();
  const items = [item];
  const schedule = workflow(item);
  context.mocks.api(workflowAutomationsContract.get, ({ respond }) => {
    return respond(200, schedule);
  });
  context.mocks.api(workflowAutomationsContract.enable, ({ respond }) => {
    schedule.enabled = true;
    return respond(200, schedule);
  });
  let available = false;
  context.mocks.api(feedContract.dismiss, ({ params, respond }) => {
    return available && params.id === item.id
      ? respond(204)
      : respond(503, { error: { code: "UNAVAILABLE", message: "Try later" } });
  });
  await showEvents(items);
  const enable = await findFastControl("button", "Enable");
  enable.focus();
  await userEvent.setup().keyboard("{Enter}");
  const message = "Couldn’t dismiss this reminder. Try again.";
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(message);
  const card = screen.getByRole("article", { name: "Automation enabled" });
  expect(card).toHaveTextContent(item.content.automationName);
  expect(card).not.toHaveTextContent(
    "An automatic recovery attempt was scheduled.",
  );
  expect(queryFastControl("button", "Enable", card)).toBeNull();
  const dismiss = queryFastControl("button", "Dismiss", card);
  expect(dismiss).toBeEnabled();
  expect(dismiss).toHaveFocus();

  const later = "2026-11-06T03:00:00Z";
  schedule.enabled = false;
  await redeliverEvents(
    items,
    {
      ...item,
      updatedAt: "2026-11-05T04:00:00Z",
      content: { ...item.content, automationName: "Daily briefing" },
    },
    {
      ...item,
      id: crypto.randomUUID(),
      createdAt: later,
      updatedAt: later,
      content: { ...item.content, disabledAt: later },
    },
  );
  const refreshed = await screen.findByRole("article", {
    name: "Automation enabled",
  });
  await expect(
    within(refreshed).findByRole("alert"),
  ).resolves.toHaveTextContent(message);
  expect(
    queryFastControl("link", "View automation", refreshed),
  ).toHaveTextContent("Daily briefing");
  expect(queryFastControl("button", "Enable", refreshed)).toBeNull();
  available = true;
  click(await findFastControl("button", "Dismiss", refreshed));
  const paused = await screen.findByRole("article", {
    name: "Automation paused",
  });
  expect(queryFastControl("button", "Enable", paused)).toBeEnabled();
  expect(queryFastControl("button", "Dismiss", paused)).toBeEnabled();
});

test("a redelivered reminder keeps enable pending and offers both actions if it fails", async () => {
  const item = pausedEvent();
  const items = [item];
  const schedule = workflow(item);
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(workflowAutomationsContract.get, ({ respond }) => {
    return respond(200, schedule);
  });
  context.mocks.api(workflowAutomationsContract.enable, async ({ respond }) => {
    started.resolve();
    await release.promise;
    return respond(409, {
      error: { code: "CONFLICT", message: "Schedule changed" },
    });
  });
  context.mocks.api(feedContract.dismiss, ({ respond }) => {
    return respond(204);
  });
  await showEvents(items);
  click(await findFastControl("button", "Enable"));
  try {
    await started.promise;
    await redeliverEvents(items, item);
    const pending = await screen.findByRole("article", {
      name: "Automation paused",
    });
    expect(queryFastControl("button", "Enable", pending)).toHaveAttribute(
      "aria-disabled",
      "true",
    );
    expect(queryFastControl("button", "Dismiss", pending)).toBeDisabled();
  } finally {
    release.resolve();
  }
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "We couldn’t complete that action. Try again.",
  );
  const card = screen.getByRole("article", { name: "Automation paused" });
  const enable = queryFastControl("button", "Enable", card);
  expect(enable).toBeEnabled();
  expect(enable).not.toHaveAttribute("aria-disabled", "true");
  click(await findFastControl("button", "Dismiss", card));
  await screen.findByText("All caught up");
});

test("platform-feed-events-012 retrying a failed event dismissal clears the card", async () => {
  const item = pausedEvent();
  let available = false;
  const release = context.mocks.deferred<void>();
  context.mocks.api(feedContract.dismiss, async ({ params, respond }) => {
    await release.promise;
    return available && params.id === item.id
      ? respond(204)
      : respond(503, { error: { code: "UNAVAILABLE", message: "Try later" } });
  });
  await showEvents([item]);
  const card = await screen.findByRole("article", {
    name: "Automation paused",
  });
  try {
    const dismiss = await findFastControl("button", "Dismiss", card);
    click(dismiss);
    await waitFor(() => {
      expect(dismiss).toHaveAttribute("aria-disabled", "true");
      expect(queryFastControl("button", "Enable", card)).toBeDisabled();
    });
    expect(screen.queryByText("All caught up")).toBeNull();
  } finally {
    release.resolve();
  }
  await within(card).findByRole("alert");
  expect(
    within(card).getByRole("heading", { name: "Automation paused" }),
  ).toBeVisible();
  expect(card).toHaveTextContent(item.content.automationName);
  available = true;
  click(await findFastControl("button", "Dismiss", card));
  await screen.findByText("All caught up");
  expect(
    screen.queryByRole("article", { name: "Automation paused" }),
  ).toBeNull();
});

test("leaving For you cancels an unconfirmed dismissal", async () => {
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(feedContract.dismiss, async ({ request, respond }) => {
    started.resolve(request.signal);
    await release.promise;
    return respond(204);
  });
  await showEvents([pausedEvent()]);
  click(await findFastControl("button", "Dismiss"));
  const signal = await started.promise;
  try {
    expect(signal.aborted).toBeFalsy();
    expect(screen.queryByText("All caught up")).toBeNull();
    window.history.pushState(null, "", "/");
    window.dispatchEvent(new PopStateEvent("popstate"));
    await waitFor(() => {
      expect(signal.aborted).toBeTruthy();
    });
  } finally {
    release.resolve();
  }
  expect(screen.queryByText("All caught up")).toBeNull();
});

test("a dismissal already completed elsewhere counts as handled", async () => {
  context.mocks.api(feedContract.dismiss, ({ respond }) => {
    return respond(404, { error: { code: "NOT_FOUND", message: "Missing" } });
  });
  await showEvents([pausedEvent()]);
  click(await findFastControl("button", "Dismiss"));
  await screen.findByText("All caught up");
  expect(
    screen.queryByRole("article", { name: "Automation paused" }),
  ).toBeNull();
});

test("platform-feed-events-013 the localized pause timestamp and destination describe the same automation", async () => {
  const item = pausedEvent();
  context.mocks.data.userPreferences({ timezone: "Asia/Shanghai" });
  await showEvents([item]);
  const card = await screen.findByRole("article", {
    name: "Automation paused",
  });
  const time = await within(card).findByText(/Nov 5, 2026.*11:00 AM/);
  expect(time).toHaveAttribute("datetime", item.content.disabledAt);
  const link = await findFastControl("link", "View automation", card);
  expect(link).toHaveTextContent("Daily work summary");
  expect(link).toHaveAttribute("href", pathTo(item));
  expect(card).not.toHaveTextContent(item.content.workspaceId);
});

test("platform-feed-events-011 the system-managed automation is enabled and read-only", async () => {
  const item = pausedEvent(),
    schedule = workflow(item, "active");
  context.mocks.api(workflowAutomationsContract.get, ({ respond }) => {
    return respond(200, schedule);
  });
  await setupPage({ context, path: pathTo(item) });
  await screen.findByText(/This automation is managed by the system/);
  const toggle = await screen.findByRole("switch");
  expect(toggle).toBeChecked();
  expect(toggle).toHaveAttribute("aria-disabled", "true");
  click(toggle);
  expect(toggle).toBeChecked();
  expect(location.pathname).toBe(
    "/workflows/" + item.content.workflowId + "/automations",
  );
});

test("a retired automation feed link opens the authorized read-only workflow snapshot", async () => {
  const item = pausedEvent();
  workflow(item, "retired");
  context.mocks.api(workflowAutomationsContract.get, ({ respond }) => {
    return respond(404, { error: { code: "NOT_FOUND", message: "Missing" } });
  });
  await setupPage({ context, path: pathTo(item) });
  await screen.findByRole("heading", { name: "Warehouse report" });
  const instruction = await screen.findByLabelText("Workflow instruction");
  expect(instruction).toHaveTextContent("Review shipments every hour");
  expect(instruction).toHaveAttribute("contenteditable", "false");
  expect(screen.queryByRole("switch")).toBeNull();
});

test("platform-feed-events-006 ordinary workflow tabs preserve the hourly automation after recovery", async () => {
  const item = pausedEvent(),
    schedule = workflow(item);
  context.mocks.api(workflowAutomationsContract.get, ({ respond }) => {
    return respond(200, schedule);
  });
  await setupPage({ context, path: pathTo(item) });
  const settings = await findFastControl("tab", "Settings");
  click(settings);
  await waitFor(() => {
    return expect(location.pathname).toBe(
      "/workflows/" + item.content.workflowId + "/info",
    );
  });
  expect(location.search).toBe("");
  expect(settings).toHaveAttribute("aria-selected", "true");
  const name = await screen.findByDisplayValue("Warehouse report");
  expect(name).toHaveAttribute("name", "displayName");
  click(await findFastControl("tab", "Overview"));
  const toggle = await screen.findByRole("switch");
  expect(toggle).not.toBeChecked();
  await screen.findByText(/Every (1 )?hour/i);
  expect(location.pathname).toBe(
    "/workflows/" + item.content.workflowId + "/automations",
  );
  expect(location.search).toBe("");
});

test("platform-feed-events-003 a pending retry resolves to the original disabled hourly automation", async () => {
  const item = pausedEvent(),
    schedule = workflow(item);
  let recovering = false;
  const resume = context.mocks.deferred<void>();
  context.mocks.api(
    workflowAutomationsContract.get,
    async ({ params, respond }) => {
      if (params.id !== schedule.id) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Missing" },
        });
      }
      if (!recovering) {
        return respond(503, {
          error: { code: "UNAVAILABLE", message: "Unavailable" },
        });
      }
      await resume.promise;
      return respond(200, schedule);
    },
  );
  await setupPage({ context, path: pathTo(item) });
  await screen.findByText("Couldn’t load this automation");
  await expect(
    findFastControl("link", "Back to workflows"),
  ).resolves.toHaveAttribute("href", "/workflows");
  recovering = true;
  click(await findFastControl("button", "Try again"));
  try {
    await screen.findByRole("status", { name: "Loading automation" });
  } finally {
    resume.resolve();
  }
  await screen.findByText(/Every (1 )?hour/i);
  await expect(screen.findByRole("switch")).resolves.not.toBeChecked();
  expect(location.pathname).toBe(
    "/workflows/" + item.content.workflowId + "/automations",
  );
});

test.each([
  { daysBeforeExpiry: 7, title: "Purchased credits expire within 7 days" },
  { daysBeforeExpiry: 1, title: "Purchased credits expire within 24 hours" },
] as const)(
  "acknowledges the $daysBeforeExpiry-day purchased credit system update",
  async ({ daysBeforeExpiry, title }) => {
    const item: PlatformEvent = {
      ...pausedEvent(),
      content: {
        eventType: "purchased-credit-expiry",
        daysBeforeExpiry,
        remainingCredits: 1250,
        creditExpiresAt: "2026-11-06T03:00:00Z",
      },
    };
    context.mocks.data.userPreferences({ timezone: "Asia/Shanghai" });
    context.mocks.api(feedContract.dismiss, ({ params, respond }) => {
      return params.id === item.id
        ? respond(204)
        : respond(404, { error: { code: "NOT_FOUND", message: "Missing" } });
    });
    await showEvents([item]);
    const card = await screen.findByRole("article", { name: title });
    const details = within(card);
    expect(details.getByText("Expiring credits")).toBeVisible();
    expect(details.getByText("1,250")).toBeVisible();
    expect(details.getByText("Expires at")).toBeVisible();
    await expect(
      details.findByText(/Nov 6, 2026.*11:00 AM/),
    ).resolves.toHaveAttribute("datetime", "2026-11-06T03:00:00Z");
    expect(within(card).getByText("System updates")).toBeInTheDocument();
    expect(queryFastControl("button", "Enable", card)).toBeNull();
    click(await findFastControl("button", "Got it", card));
    await screen.findByText("All caught up");
  },
);
