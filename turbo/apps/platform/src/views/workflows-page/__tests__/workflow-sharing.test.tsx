import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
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

test("a workflow owner chooses workspace viewers or editors using the artifact sharing role menu", async () => {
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
  context.mocks.api(workflowVisibilityContract.getAccess, ({ respond }) => {
    return respond(200, access);
  });
  context.mocks.api(
    workflowVisibilityContract.updateAccess,
    ({ body, respond }) => {
      access = { ...access, ...body };
      work.visibility =
        body.visibility === "organization" ? "public" : "private";
      return respond(200, access);
    },
  );
  await setupPage({
    context,
    path: `/workflows/${work.id}/info`,
    featureSwitches: { [FeatureSwitchKey.WorkflowSharingRoles]: true },
  });
  click(await screen.findByRole("radio", { name: "Workspace" }));
  const role = await findAction("button", "Workspace");
  click(role);
  click(await screen.findByText("Can edit"));
  await waitFor(() => {
    return expect(
      queryAllByRoleFast("button").find((button) => {
        return button.getAttribute("aria-label") === "Workspace";
      }),
    ).toHaveTextContent("Can edit");
  });
  expect(access).toMatchObject({
    visibility: "organization",
    organizationRole: "editor",
  });
  click(await screen.findByRole("radio", { name: "Only me" }));
  const confirm = await screen.findByRole("dialog");
  click(await findAction("button", "Make private", confirm));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(access.visibility).toBe("private");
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
    featureSwitches: { [FeatureSwitchKey.WorkflowSharingRoles]: true },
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
  const workspace = await screen.findByRole("radio", { name: "Workspace" });
  expect(workspace).toHaveAttribute("aria-disabled", "true");
  expect(
    queryAllByRoleFast("button").find((button) => {
      return button.textContent?.trim() === "Delete workflow";
    }),
  ).toBeUndefined();
});
