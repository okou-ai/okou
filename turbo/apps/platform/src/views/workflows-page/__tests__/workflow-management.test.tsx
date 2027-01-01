import {
  workflowAutomationsContract,
  workflowVisibilityContract,
  workflowsDetailContract,
  type WorkflowAccess,
  type WorkflowAutomationSummary,
} from "@okouai/api-contracts/contracts/workflows";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { mountMacSelectionStyles } from "../../css/__tests__/mac-selection-fixture.ts";
import { findAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import { salesWorkflow, serveWorkflows } from "./workflow-boundary.ts";

const context = testContext();

function schedule(
  nextRunAt: string,
  enabled = true,
): WorkflowAutomationSummary {
  return {
    id: crypto.randomUUID(),
    ownerUserId: "test-user-123",
    enabled,
    kind: "schedule",
    chatThreadId: null,
    lastRunAt: null,
    nextRunAt,
    official: null,
    schedule: { type: "cron", cronExpression: "0 9 * * *", timezone: "UTC" },
    scheduleSummary: "Daily",
  };
}

function directory() {
  const workflows = [
    salesWorkflow(context, {
      id: crypto.randomUUID(),
      name: "alpha-sales",
      displayName: "Alpha sales",
      visibility: "public",
      createdAt: "2026-11-01T00:00:00Z",
      description: "Prepare outreach",
      automations: [schedule("2026-12-05T09:00:00Z")],
    }),
    salesWorkflow(context, {
      id: crypto.randomUUID(),
      name: "bravo-ops",
      displayName: "Bravo ops",
      createdAt: "2026-11-02T00:00:00Z",
      automations: [schedule("2026-12-01T09:00:00Z", false)],
    }),
    salesWorkflow(context, {
      id: crypto.randomUUID(),
      name: "charlie-launch",
      displayName: "Charlie launch",
      createdAt: "2026-11-04T00:00:00Z",
      description: "Review approvals",
    }),
    salesWorkflow(context, {
      id: crypto.randomUUID(),
      name: "delta-research",
      displayName: "Delta research",
      createdAt: "2026-11-03T00:00:00Z",
      automations: [
        schedule("2026-12-07T09:00:00Z"),
        schedule("2026-12-03T09:00:00Z"),
      ],
    }),
  ];
  serveWorkflows(context, () => {
    return workflows;
  });
  context.mocks.api(
    workflowAutomationsContract.listWorkspace,
    ({ respond }) => {
      return respond(
        200,
        workflows.flatMap((workflow) => {
          return workflow.automations.map((automation) => {
            return {
              workflow,
              automation,
            };
          });
        }),
      );
    },
  );
}

function menuChoice(role: "menuitem" | "menuitemradio", label: string) {
  const item = queryAllByRoleFast(role).find((node) => {
    return node.textContent?.trim() === label;
  });
  if (!item) {
    throw new Error(`Missing menu choice: ${label}`);
  }
  return item;
}

function titles() {
  return within(screen.getByRole("main"))
    .queryAllByRole("article")
    .flatMap((row) => {
      return queryAllByRoleFast("link", row).map((link) => {
        return link.getAttribute("aria-label");
      });
    });
}

async function expectTitles(expected: string[]) {
  await waitFor(() => {
    expect(titles()).toStrictEqual(
      expected.map((title) => {
        return `Open ${title}`;
      }),
    );
  });
}

function chooseOption(trigger: HTMLElement, name: string) {
  click(trigger);
  click(screen.getByRole("option", { name }));
}

test.each([
  ["workflow-instructions-003", "Workflow instruction", ""],
  ["workflow-instructions-004", "Workflow file content", "?file=notes.md"],
])(
  "%s preserves the editable draft after a conflict and saves it on retry",
  async (_id, label, query) => {
    const work = salesWorkflow(context);
    serveWorkflows(context, () => {
      return [work];
    });
    let conflict = true;
    const value = "Verify the Q4 figures";
    context.mocks.api(workflowsDetailContract.update, ({ body, respond }) => {
      if (conflict) {
        return respond(409, {
          error: { code: "CONFLICT", message: "Revision conflict" },
        });
      }
      if (query) {
        work.fileContents = body.files ?? [];
      } else {
        work.instruction = body.instruction ?? null;
      }
      return respond(200, work);
    });
    await setupPage({
      context,
      path: "/workflows/" + work.id + "/instructions" + query,
    });
    await fill(await screen.findByLabelText(label), value);
    await screen.findByText("You have unsaved changes");
    click(await findAction("button", "Save"));
    await screen.findByText("Revision conflict");
    expect(screen.getByLabelText(label)).toHaveTextContent(value);
    expect(screen.getByText("You have unsaved changes")).toBeVisible();
    const retry = await findAction("button", "Save");
    expect(retry).toBeEnabled();
    conflict = false;
    click(retry);
    await waitFor(() => {
      return expect(screen.queryByText("You have unsaved changes")).toBeNull();
    });
    expect(screen.getByLabelText(label)).toHaveTextContent(value);
    const persisted = query
      ? work.fileContents?.find((file) => {
          return file.path === "notes.md";
        })?.content
      : work.instruction;
    expect(persisted).toBe(value);
  },
);

test("workflow-instructions-006 a discarded notes edit cannot be restored by undo", async () => {
  const work = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [work];
  });
  await setupPage({
    context,
    path: "/workflows/" + work.id + "/instructions?file=notes.md",
  });
  const label = "Workflow file content";
  await fill(await screen.findByLabelText(label), "Unpublished notes");
  click(await findAction("button", "Discard"));
  await screen.findByText("Keep notes");
  await userEvent.click(screen.getByLabelText(label));
  await userEvent.keyboard("{Control>}z{/Control}");
  expect(screen.getByLabelText(label)).toHaveTextContent("Keep notes");
  expect(screen.queryByText("You have unsaved changes")).toBeNull();
  await fill(screen.getByLabelText(label), "Replacement notes");
  await expect(
    screen.findByText("You have unsaved changes"),
  ).resolves.toBeVisible();
});

test("Mac users can copy part of a read-only workflow instruction without editing it", async () => {
  const work = salesWorkflow(context, { canManage: false, canPublish: false });
  serveWorkflows(context, () => {
    return [work];
  });
  await setupPage({ context, path: `/workflows/${work.id}/instructions` });
  const instruction = await screen.findByText("Review the pipeline");
  mountMacSelectionStyles(context.signal);
  const user = userEvent.setup({ delay: null });
  await user.pointer([
    { target: instruction, offset: 7, keys: "[MouseLeft>]" },
    { target: instruction, offset: 19 },
    "[/MouseLeft]",
  ]);
  const copied = await user.copy();
  expect(copied?.getData("text/plain")).toBe("the pipeline");
  await user.keyboard("x");
  expect(instruction).toHaveTextContent("Review the pipeline");
  expect(screen.queryByText("You have unsaved changes")).toBeNull();
});

test("opens a retired snapshot file from its original URL with read-only content", async () => {
  const archived = salesWorkflow(context, {
    name: "proactive-planning",
    displayName: "Planning",
    official: {
      definitionName: "proactive-planning",
      definitionLifecycle: "retired",
      installationState: "installed",
      readOnly: true,
    },
    canManage: false,
    canPublish: false,
    files: [{ path: "plan.txt", size: 13 }],
    fileContents: [{ path: "plan.txt", content: "Original plan" }],
  });
  serveWorkflows(context, () => {
    return [archived];
  });
  await setupPage({ context, path: `/workflows/${archived.id}?file=plan.txt` });
  const file = await screen.findByLabelText("Workflow file content");
  expect(file).toHaveValue("Original plan");
  expect(file).toBeDisabled();
  expect(screen.queryByText("Save")).toBeNull();
});

test("returning to Instructions without a file shows the main text and keeps the attachment draft separate", async () => {
  const work = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [work];
  });
  const path = `/workflows/${work.id}/instructions`;
  await setupPage({ context, path: path + "?pnl_type=queue" });
  const user = userEvent.setup({ delay: null });
  await user.click(await screen.findByLabelText("Workflow files"));
  await user.click(await screen.findByText("notes.md"));
  await fill(
    await screen.findByLabelText("Workflow file content"),
    "Unpublished notes",
  );
  await screen.findByText("You have unsaved changes");
  expect(new URLSearchParams(location.search).get("file")).toBe("notes.md");

  click(await findAction("tab", "Settings"));
  await screen.findByLabelText("Name");
  click(await findAction("tab", "Instructions"));
  expect(location.pathname + location.search).toBe(path + "?pnl_type=queue");
  await expect(
    screen.findByLabelText("Workflow instruction"),
  ).resolves.toHaveTextContent("Review the pipeline");

  await user.click(screen.getByLabelText("Workflow files"));
  await user.click(await screen.findByText("notes.md"));
  await expect(
    screen.findByLabelText("Workflow file content"),
  ).resolves.toHaveTextContent("Unpublished notes");
});

test("workflow directory combines visibility and automation filters and restores the unfiltered list", async () => {
  const user = userEvent.setup();
  directory();
  await setupPage({ context, path: "/workflows" });
  await expectTitles([
    "Charlie launch",
    "Delta research",
    "Bravo ops",
    "Alpha sales",
  ]);
  const filter = await findAction("button", "Filter workflows");
  click(filter);
  click(menuChoice("menuitemradio", "Private"));
  click(menuChoice("menuitemradio", "With automations"));
  await expectTitles(["Delta research", "Bravo ops"]);
  expect(filter).toHaveTextContent("2");
  expect(new URLSearchParams(location.search).get("filter")).toBe("private");
  expect(new URLSearchParams(location.search).get("automation")).toBe(
    "automated",
  );
  await user.keyboard("{Escape}");
  expect(filter).toHaveFocus();
  click(filter);
  click(menuChoice("menuitemradio", "Workspace shared"));
  click(menuChoice("menuitemradio", "Without automations"));
  await user.keyboard("{Escape}");
  await screen.findByText("No matching workflows");
  click(await findAction("button", "Clear filters"));
  await expectTitles([
    "Charlie launch",
    "Delta research",
    "Bravo ops",
    "Alpha sales",
  ]);
  expect(location.search).toBe("");
});

test("workflow search restores URL state and preserves both filters and sorting", async () => {
  directory();
  await setupPage({
    context,
    path: "/workflows?filter=private&automation=without&sort=alphabetical&q=APPROVALS",
  });
  await expectTitles(["Charlie launch"]);
  const input = screen.getByRole("searchbox", { name: "Search workflows…" });
  expect(input).toHaveValue("APPROVALS");
  await fill(input, " /charlie-launch ");
  await expectTitles(["Charlie launch"]);
  await fill(input, "outreach");
  await screen.findByText("No matching workflows");
  const user = userEvent.setup();
  await user.click(
    await findAction(
      "button",
      "Clear search",
      screen.getByRole("group", { name: "Workflows" }),
    ),
  );
  await expectTitles(["Charlie launch"]);
  expect(input).toHaveValue("");
  expect(input).toHaveFocus();
  expect(new URLSearchParams(location.search).get("automation")).toBe(
    "without",
  );
  click(await findAction("button", "Filter workflows"));
  click(menuChoice("menuitem", "Clear filters"));
  await expectTitles([
    "Alpha sales",
    "Bravo ops",
    "Charlie launch",
    "Delta research",
  ]);
  expect(location.search).toBe("?sort=alphabetical");
  click(await findAction("button", "Sort workflows"));
  click(menuChoice("menuitemradio", "Newest created"));
  await expectTitles([
    "Charlie launch",
    "Delta research",
    "Bravo ops",
    "Alpha sales",
  ]);
  expect(location.search).toBe("");
});

test("next run orders by the earliest enabled schedule and leaves unscheduled workflows accessible", async () => {
  directory();
  await setupPage({
    context,
    path: "/workflows?sort=next-run&filter=automated",
  });
  await expectTitles(["Delta research", "Alpha sales", "Bravo ops"]);
  click(await findAction("button", "Filter workflows"));
  expect(menuChoice("menuitemradio", "With automations")).toHaveAttribute(
    "aria-checked",
    "true",
  );
  click(menuChoice("menuitemradio", "Private"));
  await expectTitles(["Delta research", "Bravo ops"]);
  expect(new URLSearchParams(location.search).get("automation")).toBe(
    "automated",
  );
  click(menuChoice("menuitem", "Clear filters"));
  await expectTitles([
    "Delta research",
    "Alpha sales",
    "Bravo ops",
    "Charlie launch",
  ]);
  expect(location.search).toBe("?sort=next-run");
});

test("an owner sets scope and workspace role and retries a failed private-access confirmation", async () => {
  const work = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [work];
  });
  let access: WorkflowAccess = {
    visibility: "private",
    organizationRole: "viewer",
    canManage: true,
    canEdit: true,
  };
  const privateStarted = context.mocks.deferred<void>();
  const privateGate = context.mocks.deferred<void>();
  let failPrivate = true;
  context.mocks.api(workflowVisibilityContract.getAccess, ({ respond }) => {
    return respond(200, access);
  });
  context.mocks.api(
    workflowVisibilityContract.updateAccess,
    async ({ body, respond }) => {
      if (body.visibility === "private" && failPrivate) {
        failPrivate = false;
        privateStarted.resolve();
        await privateGate.promise;
        return respond(503, {
          error: { code: "SERVICE_UNAVAILABLE", message: "Please retry" },
        });
      }
      access = { ...access, ...body };
      work.visibility =
        body.visibility === "organization" ? "public" : "private";
      return respond(200, access);
    },
  );
  await setupPage({
    context,
    path: `/workflows/${work.id}/info`,
  });
  const audience = await screen.findByRole("combobox", { name: "Access" });
  expect(audience).toHaveTextContent("Only me");
  expect(screen.queryByRole("combobox", { name: "Workspace" })).toBeNull();

  chooseOption(audience, "Default Org");
  const role = await screen.findByRole("combobox", { name: "Workspace" });
  expect(audience).toHaveTextContent("Default Org");
  expect(role).toHaveTextContent("Can view");
  expect(access).toMatchObject({
    visibility: "organization",
    organizationRole: "viewer",
  });

  chooseOption(role, "Can edit");
  await waitFor(() => {
    return expect(role).toHaveTextContent("Can edit");
  });
  expect(access).toMatchObject({
    visibility: "organization",
    organizationRole: "editor",
  });

  chooseOption(role, "Can view");
  await waitFor(() => {
    return expect(role).toHaveTextContent("Can view");
  });

  chooseOption(audience, "Only me");
  const cancelled = await screen.findByRole("dialog");
  click(await findAction("button", "Cancel", cancelled));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(audience).toHaveTextContent("Default Org");
  expect(role).toHaveTextContent("Can view");

  chooseOption(audience, "Only me");
  const confirm = await screen.findByRole("dialog");
  const confirmButton = await findAction("button", "Make private", confirm);
  const cancelButton = await findAction("button", "Cancel", confirm);
  click(confirmButton);
  await privateStarted.promise;
  expect(confirmButton).toBeDisabled();
  expect(cancelButton).toBeDisabled();
  privateGate.resolve();
  await waitFor(() => {
    expect(confirmButton).toBeEnabled();
  });
  expect(confirm).toBeInTheDocument();
  expect(audience).toHaveTextContent("Default Org");
  click(confirmButton);
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(access.visibility).toBe("private");
  expect(audience).toHaveTextContent("Only me");
  expect(screen.queryByRole("combobox", { name: "Workspace" })).toBeNull();
});

test("a shared editor can save the original instructions while sharing and deletion remain owner-only", async () => {
  const work = salesWorkflow(context, {
    ownerUserId: "another-member",
    visibility: "public",
    canManage: false,
    canPublish: false,
  });
  serveWorkflows(context, () => {
    return [work];
  });
  context.mocks.api(workflowVisibilityContract.getAccess, ({ respond }) => {
    return respond(200, {
      visibility: "organization",
      organizationRole: "editor",
      canManage: false,
      canEdit: true,
    });
  });
  context.mocks.api(workflowsDetailContract.update, ({ body, respond }) => {
    work.instruction = body.instruction ?? null;
    return respond(200, work);
  });
  await setupPage({
    context,
    path: `/workflows/${work.id}/instructions`,
  });
  await screen.findByLabelText("Workflow instruction");
  await waitFor(() => {
    return expect(
      screen.getByLabelText("Workflow instruction"),
    ).toHaveAttribute("contenteditable", "true");
  });
  await fill(screen.getByLabelText("Workflow instruction"), "Shared revision");
  click(await findAction("button", "Save"));
  await waitFor(() => {
    return expect(screen.queryByText("You have unsaved changes")).toBeNull();
  });
  expect(work.instruction).toBe("Shared revision");
  click(await findAction("tab", "Settings"));
  const audience = await screen.findByRole("combobox", { name: "Access" });
  const role = await screen.findByRole("combobox", { name: "Workspace" });
  expect(audience).toHaveTextContent("Default Org");
  expect(audience).toBeDisabled();
  expect(role).toHaveTextContent("Can edit");
  expect(role).toBeDisabled();
  expect(
    queryAllByRoleFast("button").find((button) => {
      return button.textContent?.trim() === "Delete workflow";
    }),
  ).toBeUndefined();
});
