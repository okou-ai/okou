import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";

const context = testContext();

function openChat(enabled: boolean) {
  return setupPage({
    context,
    path: "/",
    auth: { user: { id: "alex", fullName: "Alex Rivera" } },
    featureSwitches: { [FeatureSwitchKey.DesktopWebChat]: enabled },
  });
}

function desktop() {
  const checks = new Set<() => Promise<boolean>>();
  const bridge = {
    start: () => {
      return Promise.resolve({
        ticket: null,
        userId: mockedClerk.user?.id ?? "",
        orgId: mockedClerk.organization?.id ?? "",
      });
    },
    ready: vi.fn<() => void>(),
    failed: vi.fn<() => void>(),
    openThisMac: vi.fn<() => void>(),
    switchWorkspace: vi.fn<() => void>(),
    signOut: vi.fn<() => void>(),
    onSignOut: vi.fn<() => void>(),
    onRefreshCheck: (check: () => Promise<boolean>) => {
      checks.add(check);
      return () => {
        checks.delete(check);
      };
    },
  };
  vi.stubGlobal("okouDesktop", bridge);
  return {
    ...bridge,
    canRefresh() {
      const [check] = checks;
      if (checks.size !== 1 || !check) {
        throw new Error("Expected a single mounted composer");
      }
      return check();
    },
  };
}
test("desktop-chat-001 a browser user with the switch sees the original rail", async () => {
  await openChat(true);
  const rail = await screen.findByTestId("labeled-nav-rail");
  expect(within(rail).queryByLabelText("This Mac")).toBeNull();
});
test("desktop-chat-002 the enabled Mac user can bring up native controls without leaving the chat", async () => {
  const bridge = desktop();
  await openChat(true);
  const rail = await screen.findByTestId("labeled-nav-rail");
  const control = await within(rail).findByLabelText("This Mac");
  click(control);
  expect(bridge.openThisMac).toHaveBeenCalledTimes(1);
  expect(control).toBeInTheDocument();
});
test("desktop-chat-003 a disabled switch hides the native entry even with a bridge", async () => {
  desktop();
  await openChat(false);
  const rail = await screen.findByTestId("labeled-nav-rail");
  expect(within(rail).queryByLabelText("This Mac")).toBeNull();
});

test("desktop-chat-004 wait for a draft acknowledgement before refreshing a hidden window", async () => {
  const bridge = desktop();
  const received = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(composerDraftContract.patch, async ({ respond }) => {
    received.resolve();
    await release.promise;
    return respond(204);
  });
  await openChat(true);
  const editor = await findComposerEditor();
  await expect(bridge.canRefresh()).resolves.toStrictEqual(true);
  await fill(editor, "Keep my last edit");
  await expect(bridge.canRefresh()).resolves.toStrictEqual(false);
  await received.promise;
  await expect(bridge.canRefresh()).resolves.toStrictEqual(false);
  release.resolve();
  await waitFor(async () => {
    await expect(bridge.canRefresh()).resolves.toStrictEqual(true);
  });
  expect(editor).toHaveTextContent("Keep my last edit");
});
