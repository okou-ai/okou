import { mockReview } from "../../okou-page/__tests__/chat-action-fixture.ts";
import { mailContract } from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";

import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
  type TestContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  batchGmailDraft,
  batchMailId,
  batchMailPath,
  findMailButton,
  installBatchMailApi,
  mailButton,
  mailResponse,
} from "../../okou-page/__tests__/mail-batch-test-helpers.ts";
import {
  acme as personal,
  design as team,
  invited as other,
} from "../../okou-page/__tests__/switcher-directory-fixture.ts";

const context = testContext();
const draftId = batchMailId(1);
function draftReview() {
  return mockReview(
    context,
    { actionType: "email.review", arguments: { draftId } },
    draftId,
  );
}
function batchReview() {
  return mockReview(
    context,
    { actionType: "email.review", arguments: { batchId: draftId } },
    draftId,
  );
}
const unavailable = "This review is unavailable in this workspace.";

function workspaceSession(workspaces = [personal, team]) {
  const memberships = workspaces.map((organization) => {
    return { id: `member-${organization.id}`, organization };
  });
  let activeOrg = personal;
  const sdk = context.mocks.clerk();
  mockedClerk.setActive.mockImplementation(({ organization }) => {
    const selected = workspaces.find((org) => {
      return org.id === organization;
    });
    if (!selected) {
      throw new Error("Unknown workspace");
    }
    activeOrg = selected;
    sdk.organization({ activeOrg, memberships });
    sdk.stateChanged();
    return Promise.resolve();
  });
  return (runtime: TestContext, path: string, enabled = true) => {
    return setupPage({
      context: runtime,
      host: "app.okou.ai",
      path,
      auth: {
        user: { id: "user_reviewer", fullName: "Reviewer" },
        session: { token: activeOrg.id },
        organization: { activeOrg, memberships },
      },
      featureSwitches: { [FeatureSwitchKey.GoogleOAuthRemediation]: enabled },
    });
  };
}

test.each(["single", "batch"])(
  "A %s review opens in the workspace the user picks, on the original URL and without sending",
  async (kind) => {
    const open = workspaceSession();
    const draft = batchGmailDraft(1, { gmailReview: "ready" });
    const mailbox = installBatchMailApi(context, [[draftId, draft]]);
    context.mocks.api(mailContract.sendReviewedDraft, ({ params, respond }) => {
      mailbox.sends.push(params.mailDraftId);
      return respond(204);
    });
    const batchPath = batchMailPath(context, [draftId], "Quarterly review");
    const path = kind === "batch" ? batchPath : draftReview();
    const missing = { error: { code: "NOT_FOUND", message: "Not found" } };
    context.mocks.api(mailContract.getDraft, ({ request, respond }) => {
      return request.headers.get("authorization") === "Bearer " + team.id
        ? respond(200, mailResponse(draftId, draft))
        : respond(404, missing);
    });
    context.mocks.api(mailContract.getBatch, ({ request, respond }) => {
      return request.headers.get("authorization") === "Bearer " + team.id
        ? respond(200, {
            title: "Quarterly review",
            drafts: [
              { mailDraftId: draftId, provider: "gmail", status: "draft" },
            ],
          })
        : respond(404, missing);
    });
    const reload = vi.spyOn(window.location, "reload");
    const original = createTestRuntime(context);
    await open(original, path);
    await screen.findByText(unavailable);
    expect(screen.queryByText("Proposal 1")).toBeNull();
    expect(screen.queryByText("Quarterly review")).toBeNull();
    expect(screen.queryByText(team.name)).toBeNull();
    expect(mailButton(/^Send/u)).toBeNull();
    const switcher = await findMailButton("Switch workspace");
    click(switcher);
    const menu = await screen.findByRole("menu");
    expect(within(menu).queryByText(personal.name)).toBeNull();
    expect(mockedClerk.setActive).not.toHaveBeenCalled();
    click(within(menu).getByText(team.name));
    await waitFor(() => {
      expect(reload).toHaveBeenCalledOnce();
      expect(menu).not.toBeInTheDocument();
    });
    expect(location.href).toBe(`https://app.okou.ai${path}`);

    // A hard navigation starts a new app using the selected Clerk session.
    const destination = location.pathname + location.search + location.hash;
    cleanup();
    original.dispose();
    await open(context, destination);
    await screen.findByText("Proposal 1");
    expect(screen.queryByRole("dialog")).toBeNull();
    const send = await findMailButton(
      kind === "batch" ? "Send 1 email" : "Send",
    );
    await waitFor(() => {
      expect(send).toBeEnabled();
    });
    if (kind === "batch") {
      click(send);
      await screen.findByRole("dialog", { name: "Send 1 email?" });
    }
    expect(mailbox.sends).toStrictEqual([]);
    expect(mailbox.discards).toStrictEqual([]);
  },
);

test.each(["single", "batch"])(
  "A forbidden %s review with one workspace stays private on retry",
  async (kind) => {
    const open = workspaceSession([personal]);
    const error = { code: "FORBIDDEN", message: "Private review details" };
    context.mocks.api(mailContract.getDraft, ({ respond }) => {
      return respond(403, { error });
    });
    context.mocks.api(mailContract.getBatch, ({ respond }) => {
      return respond(403, { error });
    });
    const path =
      kind === "batch" ? batchMailPath(context, [draftId]) : draftReview();
    const reload = vi.spyOn(window.location, "reload");
    const original = createTestRuntime(context);
    await open(original, path);
    await screen.findByText(unavailable);
    expect(mailButton("Switch workspace")).toBeNull();
    click(await findMailButton("Try again"));
    expect(reload).toHaveBeenCalledOnce();
    expect(location.href).toBe(`https://app.okou.ai${path}`);
    cleanup();
    original.dispose();
    await open(context, location.pathname + location.search + location.hash);
    await screen.findByText(unavailable);
    expect(screen.queryByText(error.message)).toBeNull();
    expect(mailButton(/^Send/u)).toBeNull();
    expect(mockedClerk.setActive).not.toHaveBeenCalled();
  },
);

test("A missing batch stays private after a switch and never probes other workspaces", async () => {
  const open = workspaceSession([personal, team, other]);
  const mailbox = installBatchMailApi(context, []);
  let credentials = new Set<string | null>();
  context.mocks.api(mailContract.getBatch, ({ request, respond }) => {
    credentials.add(request.headers.get("authorization"));
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Mail draft batch not found" },
    });
  });
  const path = batchReview();
  const reload = vi.spyOn(window.location, "reload");
  const original = createTestRuntime(context);
  await open(original, path);
  await screen.findByText(unavailable);
  const switcher = await findMailButton("Switch workspace");
  click(switcher);
  const menu = within(await screen.findByRole("menu"));
  expect(menu.getByText(other.name)).toBeInTheDocument();
  expect(credentials).toStrictEqual(new Set(["Bearer " + personal.id]));

  credentials = new Set();
  click(menu.getByText(team.name));
  await waitFor(() => {
    expect(reload).toHaveBeenCalledOnce();
  });
  cleanup();
  original.dispose();
  await open(context, path);
  await screen.findByText(unavailable);
  expect(mailButton(/^Send/u)).toBeNull();
  expect(credentials).toStrictEqual(new Set(["Bearer " + team.id]));
  expect(mailbox.reads).toStrictEqual([]);
  expect(mailbox.sends).toStrictEqual([]);
});

test("A failed switch stays private and a later workspace change revalidates the same approval", async () => {
  const open = workspaceSession();
  installBatchMailApi(context, []);
  mockedClerk.setActive.mockRejectedValueOnce(new Error("Private failure"));
  const reload = vi.spyOn(window.location, "reload");
  await open(context, draftReview());
  click(await findMailButton("Switch workspace"));
  click(within(await screen.findByRole("menu")).getByText(team.name));
  await screen.findByText("Couldn’t switch workspaces. Try again.");
  expect(screen.queryByText("Private failure")).toBeNull();
  expect(mailButton("Switch workspace")).toBeEnabled();
  expect(location.href).toBe(`https://app.okou.ai/actions/${draftId}`);

  expect(reload).not.toHaveBeenCalled();
  const sdk = context.mocks.clerk();
  sdk.organization({ activeOrg: team, memberships: [{ id: team.id }] });
  sdk.stateChanged();
  await waitFor(() => {
    expect(reload).toHaveBeenCalledOnce();
  });
  expect(location.pathname).toBe("/actions/" + draftId);
  expect(mockedClerk.setActive).toHaveBeenCalledOnce();
});

test("Dismissing the workspace menu returns focus without opening a workspace", async () => {
  const open = workspaceSession();
  installBatchMailApi(context, []);
  await open(context, draftReview());
  const trigger = await findMailButton("Switch workspace");
  const user = userEvent.setup();
  await user.click(trigger);
  await screen.findByRole("menu");
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });
  expect(mockedClerk.setActive).not.toHaveBeenCalled();
});

test.each(["single", "batch"])(
  "The disabled switch keeps the original unavailable %s review",
  async (kind) => {
    const open = workspaceSession();
    installBatchMailApi(context, []);
    const path = kind === "batch" ? batchReview() : draftReview();
    await open(context, path, false);
    await screen.findByText("This email is no longer available.");
    expect(mailButton("Switch workspace")).toBeNull();
    expect(mailButton("Try again")).toBeNull();
  },
);
