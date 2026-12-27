import { screen, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import {
  userPreferencesContract,
  type UserPreferences,
} from "@okouai/api-contracts/contracts/user-preferences";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { defaultPreferences } from "../../../mocks/handlers/api-user-preferences.ts";
const context = testContext();

function preferences(timezone: string | null) {
  const defaults = new Intl.DateTimeFormat().resolvedOptions();
  vi.spyOn(Intl.DateTimeFormat.prototype, "resolvedOptions").mockReturnValue({
    ...defaults,
    timeZone: "Asia/Shanghai",
  });
  context.mocks.browser.language("en-US");
  const current: UserPreferences = {
    ...defaultPreferences(),
    timezone,
    locale: "en-US",
    supportedLocales: ["en-US"],
  };
  const calls: string[] = [];
  context.mocks.api(userPreferencesContract.get, ({ respond }) => {
    calls.push("read");
    return current.timezone
      ? respond(200, current)
      : respond(409, {
          error: {
            code: "USER_PREFERENCES_UNINITIALIZED",
            message: "No time zone yet",
          },
        });
  });
  context.mocks.api(userPreferencesContract.initialize, ({ body, respond }) => {
    calls.push("initialize");
    current.memoryInitialized = true;
    current.timezone ??= body.timezone ?? null;
    current.locale = body.locale;
    return respond(200, current);
  });
  context.mocks.api(userPreferencesContract.update, ({ body, respond }) => {
    calls.push("update");
    Object.assign(current, body);
    return respond(200, current);
  });
  return { current, calls };
}

test("user-timezone-initialization-001 A first visit to Workflows saves the member's Shanghai timezone and English locale", async () => {
  const saved = preferences(null);
  await setupPage({ context, path: "/workflows" });
  await expect(
    screen.findByRole("heading", { name: "Workflows" }),
  ).resolves.toBeVisible();
  expect(saved.current).toMatchObject({
    timezone: "Asia/Shanghai",
    locale: "en-US",
  });
  expect(saved.calls).toStrictEqual(["read", "initialize"]);
});

test("user-timezone-initialization-003 Account preferences show the saved Pacific timezone on a Shanghai device", async () => {
  const saved = preferences("America/Los_Angeles");
  await setupPage({ context, path: "/?settings=preference" });
  const settings = within(await screen.findByRole("dialog"));
  await expect(
    settings.findByRole("combobox", { name: /time zone/i }),
  ).resolves.toHaveTextContent("Pacific Time (PT)");
  expect(saved.calls).toStrictEqual(["read"]);
});

test("A failed preference read stops the member’s first visit to Workflows", async () => {
  context.mocks.api(userPreferencesContract.get, ({ respond }) => {
    return respond(500, {
      error: {
        code: "INTERNAL_SERVER_ERROR",
        message: "Workspace preferences are unavailable",
      },
    });
  });
  await expect(
    setupPage({ context, path: "/workflows", host: "app.okou.ai" }),
  ).rejects.toThrow("Workspace preferences are unavailable");
});

test("A prefetched preferences conflict initializes the workspace without another preferences GET", async () => {
  const saved = preferences(null);
  const script = document.createElement("script");
  script.type = "application/json";
  script.dataset.okouApiBootstrap = "";
  script.dataset.method = "GET";
  script.dataset.path = encodeURIComponent(userPreferencesContract.get.path);
  script.dataset.contentType = "application/json";
  script.dataset.status = "409";
  script.textContent = JSON.stringify({
    error: {
      code: "USER_PREFERENCES_UNINITIALIZED",
      message: "Initialize preferences",
    },
  });
  document.body.append(script);
  try {
    await setupPage({ context, path: "/workflows" });
    await expect(
      screen.findByRole("heading", { name: "Workflows" }),
    ).resolves.toBeVisible();
    expect(saved.calls).toStrictEqual(["initialize"]);
    expect(saved.current.timezone).toBe("Asia/Shanghai");
  } finally {
    script.remove();
  }
});

test("bootstrap provisions missing member memory even when the timezone already exists", async () => {
  const saved = preferences("America/Los_Angeles");
  saved.current.memoryInitialized = false;
  await setupPage({ context, path: "/?settings=preference" });
  const settings = within(await screen.findByRole("dialog"));
  await expect(
    settings.findByRole("combobox", { name: /time zone/i }),
  ).resolves.toHaveTextContent("Pacific Time (PT)");
  expect(saved.current.memoryInitialized).toBeTruthy();
  expect(saved.calls).toStrictEqual(["read", "initialize"]);
});
