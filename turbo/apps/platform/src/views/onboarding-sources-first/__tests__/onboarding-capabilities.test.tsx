import { expect, test } from "vitest";
import { screen, within } from "@testing-library/react";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";

const context = testContext();

function onboarding(isAdmin: boolean) {
  context.mocks.data.onboardingStatus({
    isAdmin,
    needsOnboarding: true,
    onboardingComplete: false,
  });
}

test("onboarding-capabilities-005 the edited presentation request survives a round trip to chat channels", async () => {
  onboarding(true);
  await setupPage({ context, path: "/onboarding/ready" });
  const task = "Show the most urgent fulfillment delays.";
  await fill(await screen.findByLabelText("Your first task"), task);
  click(await findAction("button", "Presentation"));
  click(await findAction("button", "Back"));
  click(await findAction("button", "Not now"));
  await expect(screen.findByLabelText("Your first task")).resolves.toHaveValue(
    task,
  );
  await expect(findAction("button", "Presentation")).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
});

test("a previous tools bookmark continues to the first task and preserves the query", async () => {
  onboarding(true);
  await setupPage({
    context,
    path: "/onboarding/capabilities?utm_source=bookmark",
  });
  await screen.findByLabelText("Your first task");
  expect(location.pathname).toBe("/onboarding/ready");
  expect(location.search).toBe("?utm_source=bookmark");
});

test.each([
  ["onboarding-capabilities-008", "administrator", true],
  ["onboarding-capabilities-009", "member", false],
] as const)(
  "%s moves directly between chat channels and the first task for a new %s",
  async (_id, role, isAdmin) => {
    onboarding(isAdmin);
    await setupPage({
      context,
      path: "/onboarding/slack",
      auth: { user: { id: "new-" + role, fullName: "Incoming " + role } },
    });
    click(await findAction("button", "Not now"));
    await screen.findByLabelText("Your first task");
    expect(location.pathname).toBe("/onboarding/ready");
    expect(screen.getAllByLabelText("Step 5 of 5").length).toBeGreaterThan(0);
    click(await findAction("button", "Back"));
    await expect(findAction("button", "Not now")).resolves.toBeEnabled();
    expect(location.pathname).toBe("/onboarding/slack");
  },
);

test("tools remain available through Settings during onboarding", async () => {
  onboarding(true);
  await setupPage({ context, path: "/onboarding/ready" });
  await screen.findByLabelText("Your first task");
  click(await findAction("button", "Test User"));
  click(await screen.findByText("Settings"));
  const dialog = await screen.findByRole("dialog");
  click(await findAction("button", "Tools", dialog));
  await expect(
    within(dialog).findByRole("switch", { name: "Financial data" }),
  ).resolves.toBeInTheDocument();
});
