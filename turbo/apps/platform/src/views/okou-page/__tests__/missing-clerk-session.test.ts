import { ClerkAPIResponseError } from "@clerk/shared/error";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import {
  click,
  fill,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";
import { RUN_PATH, RUN_THREAD_ID } from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();
const host = "app.okou.ai";
function missingSession() {
  return new ClerkAPIResponseError("Not found", {
    status: 404,
    data: [
      {
        code: "resource_not_found",
        message: "Not found",
        long_message: "No session was found with id test-session-id",
      },
    ],
  });
}

function replacement(userId: string, orgId = "org_default") {
  const active = {
    id: "fresh",
    status: "active",
    lastActiveOrganizationId: orgId,
    user: { id: userId },
  };
  return { lastActiveSessionId: active.id, signedInSessions: [active] };
}

test("a missing workspace-scoped chat token reloads the original conversation once for the same member", async () => {
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID });
  const reload = vi.spyOn(window.location, "reload");
  mockedClerk.client.reload.mockResolvedValue(replacement("test-user-123"));
  mockedClerk.sessionGetToken.mockImplementation((options) => {
    return options?.organizationId
      ? Promise.reject(missingSession())
      : Promise.resolve("test-token");
  });
  await startPage({ context, host, path: RUN_PATH });
  await waitFor(() => {
    expect(reload).toHaveBeenCalledTimes(1);
  });
  expect(location.pathname).toBe(RUN_PATH);
  expect(mockedClerk.client.reload).toHaveBeenCalledTimes(1);
  expect(mockedClerk.signOut).not.toHaveBeenCalled();
  expect(mockedClerk.setActive).not.toHaveBeenCalled();
});

test.each([
  ["another account", replacement("other-user"), "/"],
  ["a different workspace", replacement("test-user-123", "new-org"), "/"],
  [
    "no signed-in accounts",
    { lastActiveSessionId: null, signedInSessions: [] },
    "https://app.okou.ai/sign-in?redirect_url=" +
      encodeURIComponent(
        "https://app.okou.ai/connectors?keywords=quarterly+ledger",
      ),
  ],
] as const)(
  "a stale tab with %s leaves the previous workspace without replaying the request",
  async (_label, client, target) => {
    const navigation = context.mocks.browser.locationReplace();
    await setupPage({ context, host, path: "/connectors" });
    const search = await screen.findByPlaceholderText("Find connectors");
    mockedClerk.client.reload.mockResolvedValue(client);
    mockedClerk.sessionGetToken.mockRejectedValue(missingSession());
    await fill(search, "quarterly ledger");
    await waitFor(() => {
      expect(navigation.calls).toStrictEqual([target]);
    });
    expect(screen.queryByText(/No session was found/u)).toBeNull();
  },
);

test("a repeated missing session stops automatic reloads and offers a manual refresh", async () => {
  const reload = vi.spyOn(window.location, "reload");
  const first = createTestRuntime(context);
  installPlatformLifecycle(first.signal);
  await setupPage({ context: first, host, path: "/connectors" });
  const search = await screen.findByPlaceholderText("Find connectors");
  mockedClerk.client.reload.mockResolvedValue(replacement("test-user-123"));
  mockedClerk.sessionGetToken.mockRejectedValue(missingSession());
  await fill(search, "quarterly ledger");
  await waitFor(() => {
    expect(reload).toHaveBeenCalledTimes(1);
  });
  first.dispose();

  const second = createTestRuntime(context);
  installPlatformLifecycle(second.signal);
  await startPage({ context: second, host, path: "/connectors" });
  const notice = await screen.findByRole("dialog", { name: "Session changed" });
  expect(notice).toBeVisible();
  expect(reload).toHaveBeenCalledTimes(1);
  click(within(notice).getByText("Refresh", { selector: "button" }));
  expect(reload).toHaveBeenCalledTimes(2);
});

test("a missing organization is surfaced without restarting the session", async () => {
  await setupPage({ context, host, path: "/connectors" });
  const search = await screen.findByPlaceholderText("Find connectors");
  mockedClerk.sessionGetToken.mockRejectedValueOnce(
    new ClerkAPIResponseError("Organization not found", {
      status: 404,
      data: [{ code: "resource_not_found", message: "Organization not found" }],
    }),
  );
  await fill(search, "quarterly ledger");
  await screen.findByText(/Organization not found/u);
  await fill(search, "missing-service");
  await expect(
    screen.findByText('No connectors matching "missing-service"'),
  ).resolves.toBeInTheDocument();
  expect(mockedClerk.client.reload).not.toHaveBeenCalled();
});

test("a failed session lookup leaves the old workspace without signing out other tabs", async () => {
  const navigation = context.mocks.browser.locationReplace();
  await setupPage({ context, host, path: "/connectors" });
  const search = await screen.findByPlaceholderText("Find connectors");
  mockedClerk.client.reload.mockRejectedValueOnce(new Error("Offline"));
  mockedClerk.sessionGetToken.mockRejectedValue(
    new ClerkAPIResponseError("Not found", {
      status: 404,
      data: [{ code: "session_not_found", message: "Not found" }],
    }),
  );
  await fill(search, "quarterly ledger");
  await waitFor(() => {
    expect(navigation.calls).toStrictEqual(["/"]);
  });
  expect(mockedClerk.signOut).not.toHaveBeenCalled();
});
