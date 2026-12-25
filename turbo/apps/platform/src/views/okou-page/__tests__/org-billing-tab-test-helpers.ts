import type {
  UsagePackManagementResponse,
  UsagePackUsd,
} from "@okouai/api-contracts/contracts/billing";
import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect } from "vitest";
import { click } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  action,
  april,
  billing,
  openWorkspace,
} from "./workspace-billing-fixtures.ts";

export const ending = billing("pro", {
  cancelAtPeriodEnd: true,
  currentPeriodEnd: april,
});

export const defaultWorkspacePackages = [
  { memberId: "alex", usagePackUsd: 20 },
  { memberId: "beck", usagePackUsd: 20 },
  { memberId: "pending-finance", usagePackUsd: 20 },
] as const;

export async function compare(context: TestContext) {
  await openWorkspace(context);
  click(await action("Compare all plans"));
  return screen.findByRole("dialog", { name: "Choose a plan" });
}

export async function pick(name: string, value: RegExp | string) {
  click(await screen.findByRole("combobox", { name: "Usage for " + name }));
  click(await screen.findByRole("option", { name: value }));
}

export async function checkDefaultPackages() {
  for (const name of ["Alex", "Beck", "invite@example.org"]) {
    const select = await screen.findByRole("combobox", {
      name: "Usage for " + name,
    });
    expect(select).toBeEnabled();
    expect(select).toHaveTextContent("21,234 credits · 6% off");
    click(select);
    await expect(
      screen.findByRole("option", {
        name: "$20 · 21,234 credits · 6% off",
        selected: true,
      }),
    ).resolves.toBeInTheDocument();
    await userEvent.keyboard("{Escape}");
  }
}

export function allocation(
  memberId: string,
  usagePackUsd: UsagePackUsd,
  pendingChange: UsagePackManagementResponse["allocations"][number]["pendingChange"] = null,
) {
  return {
    id:
      memberId === "alex"
        ? "ff83eae2-2408-49a7-b703-83f8abaff731"
        : "afc32d4d-cbe6-403c-acb5-49071c362ec9",
    memberId,
    usagePackUsd,
    currentPeriodEnd: april,
    pendingChange,
  };
}

export async function chooseCard(
  context: TestContext,
  plan: string,
  choice: string,
) {
  const dialog = await compare(context);
  const card = await within(dialog).findByRole("article", {
    name: plan + " plan",
  });
  click(await action(choice, card));
  return screen.findByRole("dialog", { name: "Configure member packages" });
}
