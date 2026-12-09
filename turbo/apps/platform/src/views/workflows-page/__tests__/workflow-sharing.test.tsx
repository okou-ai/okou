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

function findAccessChoice(label: string) {
  return waitFor(() => {
    const choice = queryAllByRoleFast("menuitemradio").find((item) => {
      return item.textContent?.startsWith(label);
    });
    if (!choice) {
      throw new Error(`Access choice not found: ${label}`);
    }
    return choice;
  });
}

test("an owner sets all three access levels with one selector and confirms withdrawing access", async () => {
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
  const selector = await findAction("button", "Access");
  expect(selector).toHaveTextContent("Only me");
  click(selector);
  click(await findAccessChoice("Workspace · Can edit"));
  await waitFor(() => {
    return expect(selector).toHaveTextContent("Can edit");
  });
  expect(access).toMatchObject({
    visibility: "organization",
    organizationRole: "editor",
  });
  click(selector);
  click(await findAccessChoice("Workspace · Can view"));
  await waitFor(() => {
    return expect(selector).toHaveTextContent("Can view");
  });
  click(selector);
  click(await findAccessChoice("Only me"));
  const cancelled = await screen.findByRole("dialog");
  click(await findAction("button", "Cancel", cancelled));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(selector).toHaveTextContent("Can view");
  click(selector);
  click(await findAccessChoice("Only me"));
  const confirm = await screen.findByRole("dialog");
  click(await findAction("button", "Make private", confirm));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(access.visibility).toBe("private");
  expect(selector).toHaveTextContent("Only me");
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
  const access = await findAction("button", "Access");
  expect(access).toHaveTextContent("Can edit");
  expect(access).toBeDisabled();
  expect(
    queryAllByRoleFast("button").find((button) => {
      return button.textContent?.trim() === "Delete workflow";
    }),
  ).toBeUndefined();
});
