import { randomUUID } from "node:crypto";
import { FeatureSwitchKey } from "@okouai/core";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import {
  workflowVisibilityContract,
  workflowsCollectionContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { expect, test } from "vitest";
import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { featureSwitchesRoutes } from "../feature-switches";
import { workflowsRoutes } from "../workflows";
import { createRouteMocks } from "./helpers/route-test";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";

const context = testContext();
const app = setupApp({
  context,
  routes: [...workflowsRoutes, ...featureSwitchesRoutes],
});
interface Actor {
  readonly userId: string;
  readonly orgId: string;
  readonly role: "org:member" | "org:admin";
}
function as(actor: Actor) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.role,
  );
  return { authorization: "Bearer clerk-session" };
}
async function enabled(actor: Actor) {
  await accept(
    app(featureSwitchesContract).update({
      headers: as(actor),
      body: { switches: { [FeatureSwitchKey.WorkflowSharingRoles]: true } },
    }),
    [200],
  );
}
async function actors() {
  installWorkflowVolumeS3Fixture(context);
  const orgId = `org_${randomUUID()}`;
  const owner: Actor = {
    userId: `user_${randomUUID()}`,
    orgId,
    role: "org:member",
  };
  const editor: Actor = {
    userId: `user_${randomUUID()}`,
    orgId,
    role: "org:member",
  };
  const admin: Actor = {
    userId: `user_${randomUUID()}`,
    orgId,
    role: "org:admin",
  };
  for (const actor of [owner, editor, admin]) {
    await enabled(actor);
  }
  const created = await accept(
    app(workflowsCollectionContract).create({
      headers: as(owner),
      body: {
        name: `shared-${randomUUID().slice(0, 8)}`,
        instruction: "Original instruction",
      },
    }),
    [201],
  );
  return { owner, editor, admin, params: { workflowId: created.body.id } };
}

test("the same sharing switch gates both reading and changing access", async () => {
  const { owner, params } = await actors();
  await accept(
    app(featureSwitchesContract).update({
      headers: as(owner),
      body: { switches: { [FeatureSwitchKey.WorkflowSharingRoles]: false } },
    }),
    [200],
  );
  await accept(
    app(workflowVisibilityContract).getAccess({ headers: as(owner), params }),
    [403],
  );
  await accept(
    app(workflowVisibilityContract).updateAccess({
      headers: as(owner),
      params,
      body: { visibility: "organization", organizationRole: "editor" },
    }),
    [403],
  );
  const detail = await accept(
    app(workflowsDetailContract).get({ headers: as(owner), params }),
    [200],
  );
  expect(detail.body.visibility).toBe("private");
  await enabled(owner);
  const access = await accept(
    app(workflowVisibilityContract).updateAccess({
      headers: as(owner),
      params,
      body: { visibility: "organization", organizationRole: "editor" },
    }),
    [200],
  );
  expect(access.body).toMatchObject({
    visibility: "organization",
    organizationRole: "editor",
  });
});

test("a member owner grants workspace editing while retaining exclusive deletion and sharing control", async () => {
  const { owner, editor, admin, params } = await actors();
  const shared = await accept(
    app(workflowVisibilityContract).updateAccess({
      headers: as(owner),
      params,
      body: { visibility: "organization", organizationRole: "editor" },
    }),
    [200],
  );
  expect(shared.body).toMatchObject({
    visibility: "organization",
    organizationRole: "editor",
    canManage: true,
    canEdit: true,
  });
  const access = await accept(
    app(workflowVisibilityContract).getAccess({ headers: as(editor), params }),
    [200],
  );
  expect(access.body).toMatchObject({ canEdit: true, canManage: false });
  await accept(
    app(workflowsDetailContract).update({
      headers: as(editor),
      params,
      body: {
        instruction: "Edited instruction",
        files: [{ path: "reference.md", content: "Edited reference" }],
      },
    }),
    [200],
  );
  const updated = await accept(
    app(workflowsDetailContract).get({ headers: as(owner), params }),
    [200],
  );
  expect(updated.body).toMatchObject({
    instruction: "Edited instruction",
    fileContents: [{ path: "reference.md", content: "Edited reference" }],
  });
  for (const actor of [editor, admin]) {
    await accept(
      app(workflowsDetailContract).delete({ headers: as(actor), params }),
      [403],
    );
    await accept(
      app(workflowVisibilityContract).updateAccess({
        headers: as(actor),
        params,
        body: { visibility: "private", organizationRole: "viewer" },
      }),
      [403],
    );
    await accept(
      app(workflowVisibilityContract).demote({ headers: as(actor), params }),
      [403],
    );
  }
  await accept(
    app(workflowsDetailContract).delete({ headers: as(owner), params }),
    [204],
  );
});

test("workspace viewers and administrators cannot edit; withdrawing access revokes readers and editors", async () => {
  const { owner, editor, admin, params } = await actors();
  const access = app(workflowVisibilityContract);
  await accept(
    access.updateAccess({
      headers: as(owner),
      params,
      body: { visibility: "organization", organizationRole: "viewer" },
    }),
    [200],
  );
  for (const actor of [editor, admin]) {
    const read = await accept(
      access.getAccess({ headers: as(actor), params }),
      [200],
    );
    expect(read.body).toMatchObject({ canEdit: false, canManage: false });
    await accept(
      app(workflowsDetailContract).update({
        headers: as(actor),
        params,
        body: { instruction: "Unauthorized edit" },
      }),
      [403],
    );
  }
  await accept(
    access.updateAccess({
      headers: as(owner),
      params,
      body: { visibility: "organization", organizationRole: "editor" },
    }),
    [200],
  );
  await accept(
    app(workflowsDetailContract).update({
      headers: as(editor),
      params,
      body: { instruction: "Authorized edit" },
    }),
    [200],
  );
  await accept(
    access.updateAccess({
      headers: as(owner),
      params,
      body: { visibility: "organization", organizationRole: "viewer" },
    }),
    [200],
  );
  await accept(
    app(workflowsDetailContract).update({
      headers: as(editor),
      params,
      body: { instruction: "Revoked edit" },
    }),
    [403],
  );
  await accept(
    access.updateAccess({
      headers: as(owner),
      params,
      body: { visibility: "private", organizationRole: "viewer" },
    }),
    [200],
  );
  for (const actor of [editor, admin]) {
    await accept(
      app(workflowsDetailContract).get({ headers: as(actor), params }),
      [404],
    );
    await accept(access.getAccess({ headers: as(actor), params }), [404]);
  }
  const own = await accept(
    app(workflowsDetailContract).get({ headers: as(owner), params }),
    [200],
  );
  expect(own.body.instruction).toBe("Authorized edit");
});

test("a known workflow ID never grants sharing or editing across workspaces", async () => {
  const { owner, params } = await actors();
  await accept(
    app(workflowVisibilityContract).updateAccess({
      headers: as(owner),
      params,
      body: { visibility: "organization", organizationRole: "editor" },
    }),
    [200],
  );
  const foreign: Actor = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
    role: "org:admin",
  };
  await enabled(foreign);
  await accept(
    app(workflowVisibilityContract).getAccess({ headers: as(foreign), params }),
    [404],
  );
  await accept(
    app(workflowVisibilityContract).updateAccess({
      headers: as(foreign),
      params,
      body: { visibility: "organization", organizationRole: "editor" },
    }),
    [404],
  );
  await accept(
    app(workflowsDetailContract).update({
      headers: as(foreign),
      params,
      body: { instruction: "Foreign edit" },
    }),
    [404],
  );
  const preserved = await accept(
    app(workflowsDetailContract).get({ headers: as(owner), params }),
    [200],
  );
  expect(preserved.body.instruction).toBe("Original instruction");
});
