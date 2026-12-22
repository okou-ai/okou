import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { feedContract } from "@okouai/api-contracts/contracts/feed";
import { createChatRunFixtures, RUN_PATH } from "./chat-run-test-fixtures.ts";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();
const path = "/holiday/tree";
const name = "Open Christmas tree";
const featureSwitches = Object.freeze({
  [FeatureSwitchKey.Christmas2026]: true,
});

test.each([
  "2026-12-19T08:00:00Z",
  "2026-12-25T08:00:00Z",
  "2026-12-28T07:59:59Z",
  "2026-12-28T08:00:00Z",
  "2027-01-11T07:59:59Z",
])("new chat offers the same tree at %s", async (time) => {
  mockNow(new Date(time), context.signal);
  await setupPage({
    context,
    path: "/",
    featureSwitches,
  });
  expect(
    (await screen.findByRole("img", { name })).closest("a"),
  ).toHaveAttribute("href", path);
  expect(screen.getByRole("img", { name })).toHaveAttribute(
    "src",
    "https://static.okou.io/platform/christmas-2026-31ca068dac40/christmas-tree-2026-d4.png",
  );
});

test.each([
  ["2026-12-19T07:59:59Z", true],
  ["2027-01-11T08:00:00Z", true],
  ["2026-12-24T08:00:00Z", false],
] as const)(
  "new chat hides the tree at %s with the switch set to %s",
  async (time, enabled) => {
    mockNow(new Date(time), context.signal);
    await setupPage({
      context,
      path: "/",
      featureSwitches: { [FeatureSwitchKey.Christmas2026]: enabled },
    });
    expect(screen.queryByRole("img", { name })).toBeNull();
  },
);

test("the tree follows the campaign boundaries when a sleeping tab resumes", async () => {
  mockNow(new Date("2026-12-18T21:00:00Z"), context.signal);
  await setupPage({
    context,
    path: "/",
    featureSwitches,
  });
  expect(screen.queryByRole("img", { name })).toBeNull();
  mockNow(new Date("2026-12-19T08:00:00Z"), context.signal);
  document.dispatchEvent(new Event("visibilitychange"));
  await screen.findByRole("img", { name });
  mockNow(new Date("2027-01-11T08:00:00Z"), context.signal);
  window.dispatchEvent(new Event("pageshow"));
  await waitFor(() => {
    expect(screen.queryByRole("img", { name })).toBeNull();
  });
});

test("a conversation has one tree even with a separate navigation rail", async () => {
  mockNow(new Date("2026-12-24T10:30:00Z"), context.signal);
  createChatRunFixtures(context).installRunChat();
  await setupPage({
    context,
    path: RUN_PATH,
    featureSwitches,
  });
  const image = await screen.findByRole("img", { name });
  expect(image.closest("a")).toHaveAttribute("href", path);
});

test.each([true, false])(
  "For You has no holiday entry on desktop=%s",
  async (desktop) => {
    context.mocks.browser.matchMedia((query) => {
      return desktop && query === "(min-width: 48rem)";
    });
    mockNow(new Date("2026-12-25T10:30:00Z"), context.signal);
    context.mocks.api(feedContract.summary, ({ respond }) => {
      return respond(200, {
        firstItem: null,
        unreadCount: 0,
        hasUnread: false,
      });
    });
    await setupPage({
      context,
      path: "/for-you",
      featureSwitches,
    });
    expect(screen.queryByRole("img", { name })).toBeNull();
    expect(document.querySelector('a[href="/holiday/tree"]')).toBeNull();
  },
);

test("the mobile new chat has exactly one holiday entry", async () => {
  context.mocks.browser.matchMedia(() => {
    return false;
  });
  mockNow(new Date("2026-12-25T10:30:00Z"), context.signal);
  await setupPage({
    context,
    path: "/?compose=1",
    featureSwitches,
  });
  const entry = await screen.findByRole("img", { name });
  expect(entry.closest("a")).toHaveAttribute("href", path);
  expect(document.querySelectorAll('a[href="/holiday/tree"]')).toHaveLength(1);
});
