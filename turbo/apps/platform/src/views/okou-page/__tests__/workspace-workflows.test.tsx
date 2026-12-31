import {
  workflowAutomationsContract,
  workflowsCollectionContract,
} from "@okouai/api-contracts/contracts/workflows";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  salesWorkflow,
  serveWorkflows,
} from "../../workflows-page/__tests__/workflow-boundary.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";

const context = testContext();

function openSkills(search = "") {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  return setupPage({
    context,
    host: "app.okou.ai",
    path: "/?sb_type=workflows" + search,
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceMode]: true,
      [FeatureSwitchKey.GoogleOAuthRemediation]: true,
    },
  });
}

test("Skills offers a retry for a failed workflow directory read", async () => {
  const workflow = salesWorkflow(context);
  let available = false;
  context.mocks.api(workflowsCollectionContract.list, ({ respond }) => {
    return available
      ? respond(200, [workflow])
      : respond(500, {
          error: { code: "INTERNAL_SERVER_ERROR", message: "Unavailable" },
        });
  });
  await openSkills();
  const sidebar = screen.getByRole("complementary");
  const retry = await findFastControl("button", "Retry", sidebar);
  available = true;
  click(retry);
  await expect(
    findFastControl("link", "Open Sales Research", sidebar),
  ).resolves.toBeInTheDocument();
});

test.each([
  { view: "default", search: "", browsable: true },
  {
    view: "without automations",
    search: "&sb_automation=without",
    browsable: false,
  },
  { view: "next run", search: "&sb_sort=next-run", browsable: false },
])(
  "Skills shows only reliable rows and retries failed automation data in the $view view",
  async ({ search, browsable }) => {
    const workflow = salesWorkflow(context);
    serveWorkflows(context, () => {
      return [workflow];
    });
    let available = false;
    context.mocks.api(
      workflowAutomationsContract.listWorkspace,
      ({ respond }) => {
        return available
          ? respond(200, [])
          : respond(500, {
              error: { code: "INTERNAL_SERVER_ERROR", message: "Unavailable" },
            });
      },
    );
    await openSkills(search);
    const container = screen.getByRole("complementary");
    const sidebar = within(container);
    const alert = await sidebar.findByRole("alert");
    expect(alert).toHaveTextContent("Could not load automations");
    const link = queryFastControl("link", "Open Sales Research", container);
    expect(Boolean(link)).toBe(browsable);
    expect(sidebar.queryByText("Manual")).toBeNull();
    available = true;
    click(await findFastControl("button", "Retry", alert));
    await sidebar.findByText("Manual");
    expect(
      queryFastControl("link", "Open Sales Research", container),
    ).toBeInTheDocument();
    expect(sidebar.queryByRole("alert")).toBeNull();
  },
);

function serveAutomation(provider: "webhook" | "gmail") {
  const workflow = salesWorkflow(context);
  const automation = {
    id: crypto.randomUUID(),
    ownerUserId: workflow.ownerUserId,
    enabled: false,
    kind: "event" as const,
    chatThreadId: null,
    lastRunAt: null,
    nextRunAt: null,
    official: null,
    schedule: null,
    scheduleSummary: null,
    ...(provider === "gmail"
      ? ({
          eventType: "gmail-new-message",
          eventConfig: { provider: "gmail", event: "new_message" },
        } as const)
      : ({
          eventType: "webhook-received",
          eventConfig: {
            provider: "webhook",
            event: "received",
            auth: { mode: "hmac-sha256" },
          },
          secretLastFour: "8f01",
          lastReceivedAt: null,
        } as const)),
  };
  workflow.automations = [automation];
  serveWorkflows(context, () => {
    return [workflow];
  });
  context.mocks.api(
    workflowAutomationsContract.listWorkspace,
    ({ respond }) => {
      return respond(200, [{ workflow, automation }]);
    },
  );
  return automation;
}

test("the home Skills sidebar can dismiss a restricted webhook upgrade and retry", async () => {
  serveAutomation("webhook");
  context.mocks.api(workflowAutomationsContract.enable, ({ respond }) => {
    return respond(402, {
      error: { code: "TEAM_REQUIRED", message: "Team required" },
    });
  });
  await openSkills();
  click(await findFastControl("button", "Webhook"));
  click(await screen.findByRole("switch", { name: "Enable Sales Research" }));
  const dialog = await screen.findByRole("dialog", {
    name: "Upgrade for webhook automations",
  });
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  if (!screen.queryByRole("switch", { name: "Enable Sales Research" })) {
    click(await findFastControl("button", "Webhook"));
  }
  await expect(
    screen.findByRole("switch", { name: "Enable Sales Research" }),
  ).resolves.not.toHaveAttribute("aria-disabled", "true");
});

test("the directory switch follows the same automation being enabled in the detail panel", async () => {
  const automation = serveAutomation("webhook");
  const release = context.mocks.deferred<void>();
  const started = context.mocks.deferred<void>();
  context.mocks.api(workflowAutomationsContract.enable, async ({ respond }) => {
    started.resolve();
    await release.promise;
    automation.enabled = true;
    return respond(200, automation);
  });
  await openSkills();
  click(await findFastControl("link", "Open Sales Research"));
  const detailToggle = await screen.findByRole("switch", {
    name: "Enable Webhook",
  });
  expect(detailToggle).not.toHaveAttribute("aria-disabled", "true");
  click(detailToggle);
  await started.promise;
  click(
    await findFastControl(
      "button",
      "Webhook",
      screen.getByRole("complementary"),
    ),
  );
  const also = await screen.findByRole("switch", {
    name: "Enable Sales Research",
  });
  expect(also).toHaveAttribute("aria-disabled", "true");
  release.resolve();
  await expect(
    screen.findByRole("switch", { name: "Disable Sales Research" }),
  ).resolves.not.toHaveAttribute("aria-disabled", "true");
});

test("closing a sidebar automation popover preserves the inbox selected in detail", async () => {
  serveAutomation("gmail");
  context.mocks.api(
    workflowAutomationsContract.gmailMailboxes,
    ({ respond }) => {
      return respond(200, {
        mailboxes: ["first@example.com", "second@example.com"].map((email) => {
          return { id: crypto.randomUUID(), email, action: "use" as const };
        }),
      });
    },
  );
  await openSkills();
  click(await findFastControl("link", "Open Sales Research"));
  click(
    await screen.findByRole("switch", { name: "Enable Gmail new message" }),
  );
  const inbox = await screen.findByLabelText("second@example.com");
  click(inbox);
  const pill = await findFastControl(
    "button",
    "Gmail",
    screen.getByRole("complementary"),
  );
  click(pill);
  const toggle = await screen.findByRole("switch", {
    name: "Enable Sales Research",
  });
  expect(screen.getAllByLabelText("second@example.com")).toHaveLength(1);
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(toggle).not.toBeInTheDocument();
  });
  expect(screen.getByLabelText("second@example.com")).toBeChecked();
});
