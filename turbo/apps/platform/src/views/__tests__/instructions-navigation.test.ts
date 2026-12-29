import {
  instructionsContract,
  type InstructionsRequest,
} from "@okouai/api-contracts/contracts/instructions";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { mockedClerk } from "../../__tests__/mock-auth.ts";
import { click, fill, setupPage } from "../../__tests__/page-helper.ts";
import { testContext } from "../../signals/__tests__/test-helpers.ts";
import { getButtonByName } from "../artifacts-page/__tests__/artifact-catalog-test-helpers.ts";
import { findFastControl } from "../okou-page/__tests__/chat-message-experience-test-helpers.ts";

const context = testContext();

const member = "member-navigation";
const personal = "/?settings=my-okou&focus=instructions";

function documentService() {
  let saved = {
    userId: "member-personal",
    orgId: "org_default",
    content: "Use concise updates.",
    version: "first-revision",
    updatedAt: "2026-07-15T09:00:00.000Z",
  };
  let failing = false;
  const updates: InstructionsRequest[] = [];
  context.mocks.api(instructionsContract.get, ({ respond }) => {
    return respond(200, saved);
  });
  context.mocks.api(instructionsContract.update, ({ body, respond }) => {
    updates.push(body);
    if (failing) {
      return respond(500, {
        error: { message: "Unavailable", code: "INTERNAL_ERROR" },
      });
    }
    if (body.ifVersion !== saved.version) {
      return respond(409, {
        error: { message: "Revision changed", code: "CONFLICT" },
      });
    }
    saved = { ...saved, content: body.content, version: "member-revision" };
    return respond(200, saved);
  });
  return {
    updates,
    offline(value: boolean) {
      failing = value;
    },
    cliSave() {
      saved = {
        ...saved,
        content: "Use headings from the CLI.",
        version: "cli-revision",
      };
    },
  };
}

const getInstructionsEditor = () => {
  return screen.getByLabelText("Instructions", {
    selector: "[contenteditable]",
  });
};

const action = (name: string) => {
  return getButtonByName(name);
};

async function openInstructions() {
  await setupPage({
    context,
    path: "/?settings=my-okou&focus=instructions",
    auth: { user: { id: "member-personal", fullName: "Ordinary Member" } },
  });
  await screen.findByText("Use concise updates.", { exact: true });
}

async function startWorkspaceInstructions(path = personal) {
  const workspaces = [
    { id: "org_alpha", name: "Alpha" },
    { id: "org_beta", name: "Beta" },
  ];
  const memberships = workspaces.map((w) => {
    return {
      id: "membership-" + w.id,
      organization: w,
      role: "org:member",
    };
  });
  let active = workspaces[0]!;
  const clerk = context.mocks.clerk();
  mockedClerk.setActive.mockImplementation(({ organization }) => {
    const next = workspaces.find((w) => {
      return w.id === organization;
    });
    if (!next) {
      throw new Error("Unknown workspace");
    }
    active = next;
    mockedClerk.sessionGetToken.mockResolvedValue(next.id);
    clerk.organization({ activeOrg: active, memberships });
    clerk.stateChanged();
    return Promise.resolve();
  });
  context.mocks.api(instructionsContract.get, ({ respond }) => {
    return respond(200, {
      orgId: active.id,
      userId: member,
      content: active.name + " saved instructions",
      version: "saved-" + active.id,
      updatedAt: "2026-08-01T00:00:00.000Z",
    });
  });
  await setupPage({
    context,
    path,
    auth: {
      user: { id: member, fullName: "Taylor Member" },
      organization: { activeOrg: active, memberships },
    },
  });
}

const findInstructionsEditor = () => {
  return screen.findByLabelText("Instructions", {
    selector: "[contenteditable]",
  });
};

async function dismiss() {
  await userEvent.setup({ delay: null }).keyboard("{Escape}");
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
}

async function reopen(container?: HTMLElement) {
  click(await findFastControl("button", "My Okou", container));
  click(await findFastControl("tab", "Instructions", container));
  return findInstructionsEditor();
}

async function changeWorkspace(name: string) {
  click(await screen.findByLabelText("Switch workspace"));
  const menu = await screen.findByRole("menu");
  click(await within(menu).findByText(name, { exact: true }));
  await waitFor(() => {
    return expect(menu).not.toBeInTheDocument();
  });
}

test("my-okou-001 Clearing personal Instructions saves an empty document at its original revision", async () => {
  const service = documentService();
  await openInstructions();
  await fill(getInstructionsEditor(), "");
  await screen.findByText("Unsaved changes");
  click(action("Save"));
  await screen.findByText("Instructions saved");
  expect(service.updates).toStrictEqual([
    { content: "", ifVersion: "first-revision" },
  ]);
  expect(getInstructionsEditor()).toHaveTextContent(/^$/);
  expect(screen.queryByText("Unsaved changes")).toBeNull();
  expect(
    screen.getByText(/Used the next time Okou starts working/),
  ).toBeInTheDocument();
  expect(new URLSearchParams(location.search).get("settings")).toBe("my-okou");
});

test("my-okou-002 A discarded change restores the original and a failed change stays editable for retry", async () => {
  const service = documentService();
  await openInstructions();
  await fill(getInstructionsEditor(), "To discard");
  click(action("Discard"));
  await waitFor(() => {
    return expect(getInstructionsEditor()).toHaveTextContent(
      "Use concise updates.",
    );
  });
  service.offline(true);
  await fill(getInstructionsEditor(), "Kept after failure");
  click(action("Save"));
  await screen.findByText(/Couldn’t save your instructions/);
  expect(getInstructionsEditor()).toHaveTextContent("Kept after failure");
  expect(action("Save")).toBeEnabled();
  service.offline(false);
  click(action("Save"));
  await screen.findByText("Instructions saved");
  expect(getInstructionsEditor()).toHaveTextContent("Kept after failure");
  expect(screen.queryByText("Unsaved changes")).toBeNull();
});

test("my-okou-003 A conflicting CLI revision protects the member's local edits until explicit reload", async () => {
  const service = documentService();
  await openInstructions();
  await fill(getInstructionsEditor(), "Local unsaved revision");
  service.cliSave();
  click(action("Save"));
  const reload = await findFastControl("button", "Reload saved instructions");
  expect(service.updates).toStrictEqual([
    { content: "Local unsaved revision", ifVersion: "first-revision" },
  ]);
  expect(action("Save")).toBeDisabled();
  expect(getInstructionsEditor()).toHaveTextContent("Local unsaved revision");
  click(reload);
  await waitFor(() => {
    return expect(getInstructionsEditor()).toHaveTextContent(
      "Use headings from the CLI.",
    );
  });
  expect(screen.queryByText("Unsaved changes")).toBeNull();
});

test("my-okou-005 A CLI update announced during editing preserves the draft until the member reloads", async () => {
  const service = documentService();
  await openInstructions();
  await fill(getInstructionsEditor(), "Draft to keep locally");
  await vi.waitUntil(() => {
    return context.mocks.ably.hasSubscription("personalInstructionsChanged");
  });
  service.cliSave();
  context.mocks.ably.trigger("personalInstructionsChanged", {});
  const reload = await findFastControl("button", "Reload saved instructions");
  expect(getInstructionsEditor()).toHaveTextContent("Draft to keep locally");
  expect(action("Save")).toBeDisabled();
  click(reload);
  await waitFor(() => {
    return expect(getInstructionsEditor()).toHaveTextContent(
      "Use headings from the CLI.",
    );
  });
  expect(screen.queryByText("Unsaved changes")).toBeNull();
});

test("leaving Instructions retires a pending save before the member edits the draft again", async () => {
  documentService();
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    instructionsContract.update,
    async ({ request, body, respond }) => {
      started.resolve(request.signal);
      await release.promise;
      return respond(200, {
        orgId: "org_default",
        userId: "member-personal",
        content: body.content,
        version: "new-revision",
        updatedAt: "2026-07-15T09:10:00.000Z",
      });
    },
  );
  await openInstructions();
  await fill(getInstructionsEditor(), "First edit");
  click(action("Save"));
  const signal = await started.promise;
  const panel = await screen.findByRole("dialog");
  click(await findFastControl("button", "Chat", panel));
  await waitFor(() => {
    expect(signal.aborted).toBeTruthy();
  });
  const editor = await reopen(panel);
  await fill(editor, "Later edit");
  release.resolve();
  await dismiss();
  await expect(reopen()).resolves.toHaveTextContent("Later edit");
  expect(action("Save")).toBeEnabled();
});

test("my-okou-007 A personal draft survives leaving its section and dismissing Settings", async () => {
  await startWorkspaceInstructions();
  await screen.findByText("Alpha saved instructions");
  await fill(await findInstructionsEditor(), "Keep the release notes short.");
  let panel = await screen.findByRole("dialog");
  click(await findFastControl("button", "Chat", panel));
  await waitFor(() => {
    return expect(
      screen.queryByLabelText("Instructions", {
        selector: "[contenteditable]",
      }),
    ).toBeNull();
  });
  await expect(reopen(panel)).resolves.toHaveTextContent(
    "Keep the release notes short.",
  );
  await dismiss();
  await expect(reopen()).resolves.toHaveTextContent(
    "Keep the release notes short.",
  );
  panel = await screen.findByRole("dialog");
  expect(within(panel).getByText("Unsaved changes")).toBeInTheDocument();
});

test("my-okou-010 Switching back to Alpha restores only its personal Instructions draft", async () => {
  await startWorkspaceInstructions();
  await screen.findByText("Alpha saved instructions");
  await fill(await findInstructionsEditor(), "Alpha local draft");
  await dismiss();
  await changeWorkspace("Beta");
  await reopen();
  await screen.findByText("Beta saved instructions");
  await fill(await findInstructionsEditor(), "Beta local draft");
  await screen.findByText("Unsaved changes");
  await dismiss();
  await changeWorkspace("Alpha");
  await expect(reopen()).resolves.toHaveTextContent("Alpha local draft");
  await expect(findInstructionsEditor()).resolves.not.toHaveTextContent(
    "Beta local draft",
  );
});
