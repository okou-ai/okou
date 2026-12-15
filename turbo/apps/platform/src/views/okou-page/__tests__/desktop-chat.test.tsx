import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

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
    onRefreshCheck: vi.fn<(check: () => Promise<boolean>) => () => void>(() => {
      return vi.fn<() => void>();
    }),
  };
  vi.stubGlobal("okouDesktop", bridge);
  return bridge;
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
