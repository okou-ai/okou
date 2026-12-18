import {
  workflowVisibilityContract,
  workflowsDetailContract,
  type WorkflowAccess,
} from "@okouai/api-contracts/contracts/workflows";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  setupPage,
  click,
  fill,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import { salesWorkflow, serveWorkflows } from "./workflow-boundary.ts";

const context = testContext();

function chooseOption(trigger: HTMLElement, name: string) {
  click(trigger);
  click(screen.getByRole("option", { name }));
}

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
