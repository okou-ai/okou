import {
  findAction,
  queryAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import { christmasContract } from "@okouai/api-contracts/contracts/christmas";
import { onboardingCompleteContract } from "@okouai/api-contracts/contracts/onboarding";
import { screen, waitFor, fireEvent } from "@testing-library/react";
import { expect, test } from "vitest";
import { setupPage, startPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import tasks from "../../../signals/christmas-tasks.json";
import { christmasReturn } from "../../../signals/christmas-link.ts";
import { mockNow } from "../../../lib/time.ts";

const context = testContext();
const path = "/holiday/tree";
const env = Object.freeze({ VITE_CHRISTMAS_TREE_PATH: path });
const progress = Object.freeze({
  active: true,
  bonus: true,
  offer: "ready" as const,
  completed: [],
  claims: [],
});
function install() {
  mockNow(new Date("2026-12-25T09:00Z"), context.signal);
  context.mocks.api(christmasContract.status, ({ respond }) => {
    return respond(200, progress);
  });
  const sent: { prompt: string; threadId?: string; clientEventId?: string }[] =
    [];
  const reserved: { task: number; threadId: string; eventId: string }[] = [];
  mockChatLifecycle(context, {
    onSendRequest: (b) => {
      sent.push(b);
    },
  });
  context.mocks.api(christmasContract.reserve, ({ body, respond }) => {
    reserved.push(body);
    return respond(200, { reserved: true });
  });
  return { sent, reserved };
}
test.each([1, 2, 3, 4, 5, 6])(
  "task %i opens as a draft and only an explicit click sends the edited text",
  async (task) => {
    const { sent, reserved } = install();
    await setupPage({ context, path: path + "?christmasTask=" + task, env });
    const input = await screen.findByRole("textbox", { name: "Task prompt" });
    expect(input).toHaveValue(tasks[task - 1]?.prompt);
    expect(sent).toHaveLength(0);
    expect(reserved).toHaveLength(0);
    const prompt = "Use my own project " + task;
    fireEvent.change(input, { target: { value: prompt } });
    fireEvent.click(getAction("button", "Send prompt"));
    await waitFor(() => {
      expect(sent).toHaveLength(1);
    });
    expect(sent[0]?.prompt).toBe(prompt);
    expect(reserved).toStrictEqual([
      { task, threadId: sent[0]?.threadId, eventId: sent[0]?.clientEventId },
    ]);
  },
);
test("old onboarding links cannot auto-send arbitrary text", async () => {
  const { sent } = install();
  await setupPage({
    context,
    path: "/onboarding?christmasTask=5&prompt=example&skipOnboarding=true",
    env,
  });
  await expect(screen.findByRole("textbox")).resolves.toHaveValue(
    tasks[4]?.prompt,
  );
  expect(sent).toHaveLength(0);
});
test("new members finish provisioning only on explicit confirmation", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  const { sent } = install();
  let provisions = 0;
  context.mocks.api(onboardingCompleteContract.complete, ({ respond }) => {
    provisions++;
    context.mocks.data.onboardingStatus({
      needsOnboarding: false,
      onboardingComplete: true,
    });
    return respond(200, { needsOnboarding: false, onboardingComplete: true });
  });
  await setupPage({ context, path: path + "?christmasTask=6", env });
  await expect(screen.findByRole("textbox")).resolves.toHaveValue(
    tasks[5]?.prompt,
  );
  expect(provisions).toBe(0);
  fireEvent.click(getAction("button", "Send prompt"));
  await waitFor(() => {
    expect(sent).toHaveLength(1);
  });
  expect(provisions).toBe(1);
});
test("protected task survives sign-in and only a same-origin, valid task can return", async () => {
  await startPage({
    context,
    path: path + "?christmasTask=4",
    auth: null,
    env,
  });
  await waitFor(() => {
    expect(location.pathname).toBe("/sign-in");
  });
  const destination = new URL(
    new URLSearchParams(location.search).get("redirect_url") ?? "",
  );
  expect(destination.pathname + destination.search).toBe(
    path + "?christmasTask=4",
  );
  expect(christmasReturn(destination, destination.origin)?.search).toBe(
    "?christmasTask=4",
  );
  expect(christmasReturn(destination, "https://wrong.example")).toBeNull();
  expect(
    christmasReturn(
      new URL(
        path + "?christmasTask=1&christmasTask=5&prompt=x",
        destination.origin,
      ),
      destination.origin,
    )?.search,
  ).toBe("");
});
test("the single offer links to either billing view and all six tasks remain open", async () => {
  install();
  await setupPage({ context, path, env });
  fireEvent.click(await findAction("button", "Christmas offer · View offer"));
  expect(getAction("link", "Top up credits")).toHaveAttribute(
    "href",
    "/?settings=billing&billingView=credits",
  );
  expect(getAction("link", "View Pro")).toHaveAttribute(
    "href",
    "/?settings=billing&billingView=plans",
  );
  fireEvent.click(getAction("button", "All gifts"));
  for (const item of tasks) {
    expect(getAction("button", item.task + " · View gift")).toBeVisible();
  }
});
test("a stale task deep link shows only the discount after December 27", async () => {
  mockNow(new Date("2027-01-10T16:00Z"), context.signal);
  context.mocks.api(christmasContract.status, ({ respond }) => {
    return respond(200, { ...progress, active: false });
  });
  await setupPage({ context, path: path + "?christmasTask=2", env });
  await screen.findByText("Task rewards ended December 27.");
  expect(screen.queryByRole("textbox")).toBeNull();
  expect(screen.queryByText("All gifts")).toBeNull();
  expect(getAction("link", "View Pro")).toBeVisible();
});
test("both discount links disappear when one category has been used", async () => {
  context.mocks.api(christmasContract.status, ({ respond }) => {
    return respond(200, { ...progress, active: false, offer: "used" });
  });
  await setupPage({ context, path, env });
  await screen.findByText(/used your Christmas discount/u);
  expect(queryAction("link", "View Pro")).toBeNull();
  expect(queryAction("link", "Top up credits")).toBeNull();
});

test("an accepted claim is pending until the invoice credits the member", async () => {
  context.mocks.api(christmasContract.status, ({ respond }) => {
    return respond(200, {
      ...progress,
      completed: [1],
      claims: [
        {
          gift: 1,
          requestId: "64899567-016b-44aa-be50-c31189a93c86",
          credits: null,
          expiresAt: null,
          here: true,
        },
      ],
    });
  });
  await setupPage({ context, path, env });
  fireEvent.click(
    await findAction("button", tasks[0]?.task + " · Reward pending"),
  );
  await expect(screen.findByText("Reward pending")).resolves.toBeVisible();
  expect(queryAction("button", "Claim reward")).toBeNull();
  expect(screen.queryByText(/Credits expire/u)).toBeNull();
});

test("a coupon bound to another workspace cannot be claimed again", async () => {
  context.mocks.api(christmasContract.status, ({ respond }) => {
    return respond(200, { ...progress, active: false, offer: "assigned" });
  });
  await setupPage({ context, path, env });
  await expect(
    screen.findByText(/where it was issued/u),
  ).resolves.toBeVisible();
  expect(queryAction("link", "View Pro")).toBeNull();
  expect(queryAction("link", "Top up credits")).toBeNull();
});
