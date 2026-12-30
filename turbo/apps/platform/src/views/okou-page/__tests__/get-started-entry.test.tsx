import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createCanvas, loadImage } from "@napi-rs/canvas";
import jsQR from "jsqr";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { publicStatusItem } from "./connector-page-test-helpers.ts";
import { connectorCatalogConnectItem } from "../../../mocks/handlers/api-connectors.ts";
import {
  onboardingOAuth,
  onboardingSourceItem,
} from "../../onboarding-sources-first/__tests__/onboarding-catalog-test-helpers.ts";
import { DetachedBrowserContext } from "happy-dom";
import { integrationsAgentPhoneContract } from "@okouai/api-contracts/contracts/integrations-agentphone";
import {
  getStartedContract,
  GET_STARTED_REWARDS_CHANGED_EVENT,
  type GetStartedStatus,
  type GetStartedQuestKey,
} from "@okouai/api-contracts/contracts/get-started";
import { friendReferralsContract } from "@okouai/api-contracts/contracts/friend-referrals";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { integrationsSlackContract } from "@okouai/api-contracts/contracts/integrations-slack";
import { screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { test, expect, onTestFinished, vi } from "vitest";
import { literal } from "zod";
import {
  setupPage,
  click,
  fill,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  expectNativeMetaClick,
  findFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
const context = testContext();
const clock = "2026-09-10T12:00:00.000Z";
const TEST_GET_STARTED_REWARDS = {
  presentation: { amount: 200, limit: 1, target: "user" },
  website: { amount: 200, limit: 1, target: "user" },
  connector: { amount: 100, limit: 10, target: "user" },
  slack: { amount: 2000, limit: 1, target: "org" },
  imessage: { amount: 1000, limit: 1, target: "user" },
  workflow: { amount: 1000, limit: 1, target: "user" },
  invite: { amount: 100, limit: 15, target: "user" },
  checkin: { amount: 100, limit: null, target: "user" },
} as const;

function rewards(
  keys: GetStartedQuestKey[] = [
    "connector",
    "slack",
    "workflow",
    "invite",
    "checkin",
  ],
): GetStartedStatus {
  return {
    serverNow: clock,
    nextResetAt: "2026-09-11T00:00:00.000Z",
    claimedToday: false,
    checkinStreak: 0,
    recentGrants: [],
    get progress() {
      return {
        completed: this.quests.filter((q) => {
          return q.completedCount > 0;
        }).length,
        total: this.quests.length,
      };
    },
    quests: keys.map((key) => {
      const rule = TEST_GET_STARTED_REWARDS[key];
      const claimedCount = key === "connector" ? 3 : key === "invite" ? 1 : 0;
      return {
        key,
        rewardAmount: rule.amount,
        rewardTarget: rule.target,
        claimedCount,
        completedCount: claimedCount,
        limit: rule.limit,
        earnedCredits: claimedCount * rule.amount,
        canEarnMore: true,
        pendingCount: 0,
      };
    }),
  };
}
function record(data: GetStartedStatus, key: GetStartedQuestKey) {
  const row = data.quests.find((q) => {
    return q.key === key;
  });
  if (!row) {
    throw new Error("Missing quest " + key);
  }
  return row;
}
function serveProgress(data: GetStartedStatus) {
  context.mocks.api(getStartedContract.progress, ({ respond }) => {
    return respond(200, data.progress);
  });
}
function serve(data: GetStartedStatus) {
  serveProgress(data);
  servePanel(data);
}
function servePanel(data: GetStartedStatus, gate?: () => Promise<void>) {
  context.mocks.api(getStartedContract.status, async ({ respond }) => {
    await gate?.();
    return respond(200, data);
  });
}
async function home(admin = true, asSkills = false) {
  mockNow(new Date(clock), context.signal);
  const org = {
    id: "org_workshop",
    name: "Workshop",
  };
  context.mocks.api(orgContract.get, ({ respond }) => {
    return respond(200, {
      ...org,
      role: admin ? "admin" : "member",
      tier: "pro",
      computerLimit: 5,
    });
  });
  await setupPage({
    context,
    path: "/",
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.WorkflowAsSkills]: asSkills },
    auth: {
      user: { id: "user_harbor", fullName: "Harbor reader" },
      organization: {
        activeOrg: org,
        memberships: [{ id: org.id, role: admin ? "org:admin" : "org:member" }],
      },
    },
  });
}
async function open() {
  const entry = await screen.findByTestId("get-started-entry");
  await userEvent.click(entry);
  await screen.findByRole("menu");
  return entry;
}
async function quest(key: GetStartedQuestKey) {
  return await screen.findByTestId("get-started-quest-" + key);
}
async function intro(key: GetStartedQuestKey) {
  click(await quest(key));
  return await screen.findByRole("dialog");
}
function referral(success: () => boolean, gate?: Promise<void>) {
  context.mocks.api(friendReferralsContract.link, async ({ respond }) => {
    await gate;
    return success()
      ? respond(200, {
          code: "a7k2p9",
          registeredCount: 1,
          rewardedCount: 0,
          earnedCredits: 0,
        })
      : respond(403, { error: { code: "FORBIDDEN", message: "Unavailable" } });
  });
}
test("get-started-entry-002 browser history returns to chat with the invitation closed", async () => {
  serve(rewards([]));
  referral(() => {
    return true;
  });
  await home();
  click(await findFastControl("link", "Workflows"));
  await waitFor(() => {
    expect(location.pathname).toBe("/workflows");
  });
  window.history.back();
  await open();
  click(await screen.findByTestId("get-started-friend-referral"));
  await screen.findByRole("dialog", { name: "Invite friends, get $20 each" });
  window.history.forward();
  await waitFor(() => {
    expect(location.pathname).toBe("/workflows");
  });
  window.history.back();
  await screen.findByTestId("get-started-entry");
  expect(
    screen.queryByRole("dialog", { name: "Invite friends, get $20 each" }),
  ).toBeNull();
});
test("get-started-entry-003 a denied invitation link can be retried in the open dialog", async () => {
  let allowed = false;
  serve(rewards([]));
  referral(() => {
    return allowed;
  });
  await home();
  await open();
  click(await screen.findByTestId("get-started-friend-referral"));
  const dialog = await screen.findByRole("dialog");
  await within(dialog).findByText(
    "Your invitation link could not be loaded. Try again.",
  );
  allowed = true;
  click(await findFastControl("button", "Try again", dialog));
  await expect(
    findFastControl("button", "Copy invite link", dialog),
  ).resolves.toBeEnabled();
});
test("get-started-entry-005 completed Slack and partially earned connector rewards remain distinguishable", async () => {
  const data = rewards();
  Object.assign(record(data, "slack"), {
    completedCount: 1,
    canEarnMore: false,
  });
  record(data, "connector").completedCount = 4;
  serve(data);
  await home();
  const entry = await open();
  expect(entry).toHaveTextContent("3/5");
  await screen.findByText("How rewards work");
  await expect(quest("workflow")).resolves.toHaveTextContent(/1,000/);
  await expect(quest("invite")).resolves.toHaveTextContent("Invite your team");
  const slack = await quest("slack");
  expect(slack).not.toHaveAttribute("role", "menuitem");
  expect(within(slack).queryByText("Add", { exact: true })).toBeNull();
  const connector = await quest("connector");
  expect(connector).toHaveAttribute("role", "menuitem");
  expect(connector).toHaveTextContent("4/10");
  expect(connector).toHaveTextContent("100");
});
test("get-started-entry-009 workflow completion appears before payment and the paid invoice refreshes the panel", async () => {
  const data = rewards();
  const flow = record(data, "workflow");
  Object.assign(record(data, "slack"), {
    completedCount: 1,
    canEarnMore: false,
  });
  flow.pendingCount = 1;
  serve(data);
  await home();
  const entry = await open();
  expect(entry).toHaveTextContent("3/5");
  await expect(quest("workflow")).resolves.toHaveTextContent("In review");
  Object.assign(flow, {
    pendingCount: 0,
    completedCount: 1,
    canEarnMore: false,
  });
  context.mocks.ably.trigger(GET_STARTED_REWARDS_CHANGED_EVENT, {});
  await waitFor(() => {
    expect(entry).toHaveTextContent("4/5");
  });
  const row = await quest("workflow");
  expect(row).toHaveTextContent("Done");
  expect(row).not.toHaveTextContent("+1,000");
  Object.assign(flow, { claimedCount: 1, earnedCredits: 1000 });
  context.mocks.ably.trigger("billing:changed", {});
  await waitFor(() => {
    expect(row).toHaveTextContent("+1,000");
  });
  await expect(quest("workflow")).resolves.not.toHaveTextContent("In review");
});
test.each([0, 137])(
  "shows only the current invoice offer in the Slack task introduction (%i credits)",
  async (amount) => {
    const data = rewards(["slack"]);
    Object.assign(record(data, "slack"), { rewardAmount: amount });
    serve(data);
    slackStatus({ installed: false, url: null });
    await home();
    await open();
    const dialog = await intro("slack");
    await findFastControl("button", "Add to Slack", dialog);
    expect(within(dialog).queryByText("+0")).toBeNull();
    expect(within(dialog).queryByText("+137") !== null).toBe(amount === 137);
  },
);
function slackStatus(state: {
  installed: boolean;
  url: string | null;
  fail?: boolean;
  gate?: Promise<void>;
  started?: () => void;
}) {
  context.mocks.api(
    integrationsSlackContract.getStatus,
    async ({ respond }) => {
      if (state.gate) {
        state.started?.();
        await state.gate;
      }
      return state.fail
        ? respond(401, { error: { code: "UNAVAILABLE", message: "Offline" } })
        : respond(200, {
            isInstalled: state.installed,
            isConnected: false,
            isAdmin: true,
            workspaceName: null,
            installUrl: state.url,
          });
    },
  );
}
const oauth = "https://accounts.example.test/slack/install?state=workshop";
test.each([
  ["015", null, true],
  ["023", oauth, false],
  ["024", null, false],
] as const)(
  "get-started-entry-%s Slack opens the correct installation destination while retaining the chat",
  async (id, url, fail) => {
    const destination = new URL(
      url ?? "/settings/slack",
      "https://app.okou.ai",
    );
    context.mocks.http.get(destination.origin + destination.pathname, () => {
      return new Response("<title>Slack connection</title>", {
        headers: { "Content-Type": "text/html" },
      });
    });
    const tabs = vi.spyOn(DetachedBrowserContext.prototype, "newPage");
    serve(rewards());
    slackStatus({ installed: false, url, fail });
    await home();
    const editor = await findComposerEditor();
    if (id !== "015") {
      await fill(editor, "Keep my outline");
    }
    await open();
    const dialog = await intro("slack");
    expect(dialog).toHaveTextContent("2,000");
    click(await findFastControl("button", "Add to Slack", dialog));
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
    });
    const dest = new URL(url ?? "/settings/slack", "https://app.okou.ai");
    dest.searchParams.set("_t", String(Date.parse(clock)));
    await waitFor(() => {
      expect(
        tabs.mock.results.map((r) => {
          return r.value.url;
        }),
      ).toContain(dest.href);
    });
    for (const tab of tabs.mock.results) {
      await tab.value.close();
    }
    expect(location.pathname).toBe("/");
    expect(editor.textContent).toBe(id === "015" ? "" : "Keep my outline");
  },
);
test("get-started-entry-026 Slack can use its previously displayed workspace URL while its refresh is held", async () => {
  const address = new URL(oauth);
  context.mocks.http.get(address.origin + address.pathname, () => {
    return new Response("<title>Slack connection</title>", {
      headers: { "Content-Type": "text/html" },
    });
  });
  const tabs = vi.spyOn(DetachedBrowserContext.prototype, "newPage");
  const hold = context.mocks.deferred<void>(),
    request = context.mocks.deferred<void>();
  const state = {
    installed: false,
    url: oauth,
    gate: undefined as Promise<void> | undefined,
    started: () => {
      if (!request.settled()) {
        request.resolve();
      }
    },
  };
  serve(rewards());
  slackStatus(state);
  await home();
  await open();
  const dialog = await intro("slack");
  const add = await findFastControl("button", "Add to Slack", dialog);
  state.gate = hold.promise;
  state.url = "https://accounts.example.test/other";
  context.mocks.ably.trigger("slack:changed", {});
  await request.promise;
  click(add);
  await waitFor(() => {
    expect(
      tabs.mock.results.map((r) => {
        return r.value.url;
      }),
    ).toContain(oauth + "&_t=" + String(Date.parse(clock)));
  });
  for (const tab of tabs.mock.results) {
    await tab.value.close();
  }
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(location.pathname).toBe("/");
  hold.resolve();
});
test("get-started-entry-027 reopening after a blocked Slack popup keeps the quest and uses a fresh timestamp", async () => {
  const launch = context.mocks.browser.open();
  serve(rewards());
  slackStatus({ installed: false, url: oauth });
  await home();
  for (const ms of [0, 1]) {
    mockNow(new Date(Date.parse(clock) + ms), context.signal);
    await expect(open()).resolves.toHaveTextContent("2/5");
    const dialog = await intro("slack");
    const add = await findFastControl("button", "Add to Slack", dialog);
    expect(add).toBeEnabled();
    click(add);
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
    });
    expect(launch.calls.at(-1)).toMatchObject({
      url: oauth + "&_t=" + String(Date.parse(clock) + ms),
      target: "_blank",
    });
    expect(location.pathname).toBe("/");
  }
});
test("get-started-entry-033 reopening refreshes Slack completion without a realtime event", async () => {
  const state = { installed: false, url: oauth };
  const data = rewards();
  data.claimedToday = true;
  Object.assign(record(data, "checkin"), {
    completedCount: 1,
    canEarnMore: false,
  });
  Object.assign(record(data, "invite"), {
    claimedCount: 0,
    completedCount: 0,
    earnedCredits: 0,
  });
  serve(data);
  slackStatus(state);
  await home();
  const entry = await open();
  expect(entry).toHaveTextContent("2/5");
  await userEvent.keyboard("{Escape}");
  state.installed = true;
  Object.assign(record(data, "slack"), {
    completedCount: 1,
    canEarnMore: false,
  });
  await open();
  await waitFor(() => {
    expect(entry).toHaveTextContent("3/5");
  });
  await expect(quest("slack")).resolves.not.toHaveAttribute("role", "menuitem");
  await screen.findByText(/1,200 to go/);
});

function phone(state: { linked: boolean }) {
  const number = "+12025550163",
    code = "73019482";
  context.mocks.api(
    integrationsAgentPhoneContract.getLinkStatus,
    ({ respond }) => {
      return respond(
        200,
        state.linked
          ? {
              linked: true,
              phoneHandle: "+12025550114",
              agentPhoneNumber: number,
              configured: true,
            }
          : { linked: false, agentPhoneNumber: number, configured: true },
      );
    },
  );
  context.mocks.api(
    integrationsAgentPhoneContract.createLinkCode,
    ({ respond }) => {
      return respond(200, { code, expiresAt: "2026-09-10T12:15:00.000Z" });
    },
  );
  return { number, code };
}
test("get-started-entry-011 linking the phone closes its own dialog and credits the member quest", async () => {
  const state = { linked: false };
  phone(state);
  const data = rewards(["connector", "invite", "imessage", "checkin"]);
  serve(data);
  await home(false);
  const entry = await open();
  const dialog = await intro("imessage");
  await within(dialog).findByTestId("agentphone-link-qr");
  state.linked = true;
  Object.assign(record(data, "imessage"), {
    claimedCount: 1,
    completedCount: 1,
    canEarnMore: false,
    earnedCredits: 1000,
  });
  context.mocks.ably.trigger("agentphone:changed", {});
  context.mocks.ably.trigger(GET_STARTED_REWARDS_CHANGED_EVENT, {});
  await screen.findByText("Phone number connected");
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
    expect(entry).toHaveTextContent("3/4");
  });
});
test("get-started-entry-018 browsing connectors leaves the quest dialog for the full catalog", async () => {
  serve(rewards());
  await home();
  await open();
  const dialog = await intro("connector");
  await within(dialog).findByText(
    "Once connected, Okou can work with the permissions you grant.",
  );
  await within(dialog).findByText("Gmail");
  expect(location.pathname).toBe("/");
  const browse = await findFastControl("link", "Browse all connectors", dialog);
  await expectNativeMetaClick(context, browse);
  expect(location.pathname).toBe("/");
  expect(dialog).toBeInTheDocument();

  click(browse);
  await waitFor(() => {
    expect(location.pathname).toBe("/connectors");
    expect(dialog).not.toBeInTheDocument();
  });
  await screen.findByRole("heading", { name: "Connectors" });
});

test.each([
  { asSkills: false, directory: "/workflows" },
  { asSkills: true, directory: "/skills" },
])(
  "Get Started keeps the quest copy and opens $directory",
  async ({ asSkills, directory }) => {
    serve(rewards());
    await home(true, asSkills);
    await open();
    const dialog = await intro("workflow");
    expect(
      within(dialog).getByText(
        "Turn a job you repeat into a workflow the team can run.",
      ),
    ).toBeInTheDocument();
    const browse = await findFastControl("link", "Browse workflows", dialog);
    expect(browse).toHaveAttribute("href", directory);
    click(browse);
    await waitFor(() => {
      expect(location.pathname).toBe(directory);
      expect(dialog).not.toBeInTheDocument();
    });
  },
);

test("Choosing a suggested workflow closes its introduction and fills the composer with its prompt", async () => {
  serve(rewards());
  await home();
  await open();
  const dialog = await intro("workflow");
  click(
    await findFastControl("button", /Keep important emails moving/, dialog),
  );
  await expect(
    screen.findByText(
      /Help me organize incoming Gmail by urgency and prepare reply drafts/,
      {
        selector: "[contenteditable=true] p",
      },
    ),
  ).resolves.toBeInTheDocument();
  expect(dialog).not.toBeInTheDocument();
});

test("Inviting teammates closes the introduction and opens the workspace member settings", async () => {
  serve(rewards());
  await home();
  await open();
  const dialog = await intro("invite");
  click(await findFastControl("button", "Invite teammates", dialog));
  await expect(
    findFastControl("button", "Add member"),
  ).resolves.toBeInTheDocument();
  expect(new URLSearchParams(location.search).get("settings")).toBe("people");
  expect(dialog).not.toBeInTheDocument();
});

function checkIn(
  data: GetStartedStatus,
  options: {
    statusGate?: Promise<void>;
    claimGate?: () => Promise<void>;
    pendingReview?: boolean;
    statusUnavailable?: boolean;
    retryClaim?: boolean;
    completionReceipt?: boolean;
  } = {},
) {
  let confirmed = false;
  const refreshed = context.mocks.deferred<void>();
  let retry = options.retryClaim;
  serveProgress(data);
  context.mocks.api(getStartedContract.status, async ({ respond }) => {
    if (confirmed) {
      if (!refreshed.settled()) {
        refreshed.resolve();
      }
      await options.statusGate;
      if (options.statusUnavailable) {
        return respond(503, {
          error: {
            code: "SERVICE_UNAVAILABLE",
            message: "Rewards status unavailable",
          },
        });
      }
    }
    return respond(200, data);
  });
  context.mocks.api(getStartedContract.checkin, async ({ respond }) => {
    await options.claimGate?.();
    if (retry) {
      retry = false;
      return respond(503, {
        error: { code: "SERVICE_UNAVAILABLE", message: "Check-in unavailable" },
      });
    }
    confirmed = true;
    const row = record(data, "checkin");
    if (options.pendingReview) {
      row.pendingCount = 1;
      return respond(202, {
        status: "pending",
        requestId: crypto.randomUUID(),
      });
    }
    data.claimedToday = true;
    data.checkinStreak += 1;
    Object.assign(row, {
      claimedCount: 1,
      completedCount: 1,
      earnedCredits: 100,
      canEarnMore: false,
    });
    if (options.completionReceipt) {
      return respond(202, {
        status: "pending",
        requestId: crypto.randomUUID(),
        checkin: {
          utcDay: "2026-09-10",
          checkedInToday: true,
          streak: data.checkinStreak,
        },
      });
    }
    return respond(200, {
      id: crypto.randomUUID(),
      questKey: "checkin",
      status: "granted",
      rewardAmount: 100,
      rewardTarget: "user",
      reason: null,
      submittedAt: clock,
      grantedAt: clock,
      expiresAt: "2026-09-17T12:00:00.000Z",
    });
  });
  return refreshed;
}
function rewardReceipt() {
  return screen.findByRole("dialog", { name: "Checked in for today" });
}
test("get-started-entry-036 a ninth-day receipt shows the award and returns focus to the rewards entry", async () => {
  const data = rewards(["connector", "invite", "checkin"]);
  data.checkinStreak = 8;
  checkIn(data);
  await home(false);
  const entry = await open();
  click(await quest("checkin"));
  const receipt = await rewardReceipt();
  await within(receipt).findByText("9-day streak");
  expect(receipt).toHaveTextContent("+100 credits");
  click(await findFastControl("button", "Back to work", receipt));
  await waitFor(() => {
    expect(receipt).not.toBeInTheDocument();
    expect(entry).toHaveFocus();
  });
});
test("returning Home leaves the completed check-in receipt dismissed", async () => {
  const data = rewards(["connector", "checkin"]);
  checkIn(data);
  await home(false);
  await open();
  click(await quest("checkin"));
  const receipt = await rewardReceipt();

  window.history.pushState(null, "", "/works");
  window.dispatchEvent(new PopStateEvent("popstate"));
  await waitFor(() => {
    expect(receipt).not.toBeInTheDocument();
  });
  window.history.back();
  await screen.findByTestId("get-started-entry");
  expect(
    screen.queryByRole("dialog", { name: "Checked in for today" }),
  ).not.toBeInTheDocument();
});

test("get-started-entry-037 the confirmed credit arrives before the refreshed ninth-day streak", async () => {
  const data = rewards(["connector", "checkin"]);
  data.checkinStreak = 8;
  const claim = context.mocks.deferred<void>(),
    approve = context.mocks.deferred<void>(),
    status = context.mocks.deferred<void>();
  const refreshing = checkIn(data, {
    statusGate: status.promise,
    claimGate: async () => {
      claim.resolve();
      await approve.promise;
    },
  });
  await home(false);
  const entry = await open();
  const row = await quest("checkin");
  click(row);
  await claim.promise;
  expect(row).toHaveAttribute("aria-busy", "true");
  expect(screen.queryByRole("dialog")).toBeNull();
  approve.resolve();
  const receipt = await rewardReceipt();
  await refreshing.promise;
  expect(receipt).toHaveTextContent("+100 credits");
  expect(receipt).not.toHaveTextContent("9-day streak");
  expect(row).not.toBeInTheDocument();
  status.resolve();
  await within(receipt).findByText("9-day streak");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(receipt).not.toBeInTheDocument();
    expect(entry).toHaveFocus();
  });
});
test("The first daily credit receipt leads back to a completed check-in", async () => {
  const data = rewards(["checkin", "connector"]);
  data.checkinStreak = 0;
  checkIn(data);
  await home(false);
  await open();
  click(await quest("checkin"));
  const receipt = await rewardReceipt();
  await within(receipt).findByText("1-day streak");
  expect(receipt).toHaveTextContent("+100 credits");
  click(await findFastControl("button", "Back to work", receipt));
  await waitFor(() => {
    expect(receipt).not.toBeInTheDocument();
  });
  await open();
  const completed = await quest("checkin");
  expect(completed).toHaveTextContent("Checked in");
  expect(completed).not.toHaveAttribute("role", "menuitem");
});
test("A member retries a rejected check-in and receives the credit confirmation", async () => {
  checkIn(rewards(["checkin", "connector"]), { retryClaim: true });
  await home(false);
  await open();
  click(await quest("checkin"));
  await screen.findByText("Check-in unavailable");
  expect(screen.queryByRole("dialog")).toBeNull();
  const retry = await quest("checkin");
  expect(retry).toHaveTextContent("Check in");
  click(retry);
  const receipt = await rewardReceipt();
  expect(receipt).toHaveTextContent("+100 credits");
});
test.each([false, true])(
  "Leaving an outstanding check-in keeps the reopened rewards menu usable after the claim settles (completion receipt: %s)",
  async (completionReceipt) => {
    const request = context.mocks.deferred<void>(),
      finish = context.mocks.deferred<void>();
    checkIn(rewards(["checkin", "workflow", "connector"]), {
      completionReceipt,
      claimGate: async () => {
        request.resolve();
        await finish.promise;
      },
    });
    await home(false);
    await open();
    click(await quest("checkin"));
    await request.promise;
    await userEvent.keyboard("{Escape}");
    await waitFor(() => {
      expect(screen.queryByRole("menu")).toBeNull();
    });
    await open();
    finish.resolve();
    const panel = await screen.findByRole("menu");
    await within(panel).findByText("Checked in");
    expect(screen.queryByRole("dialog")).toBeNull();
    click(await quest("workflow"));
    await screen.findByRole("dialog");
  },
);
test("The claim receipt can be dismissed after the rewards status becomes unavailable", async () => {
  checkIn(rewards(["checkin", "invite"]), { statusUnavailable: true });
  await home(false);
  const entry = await open();
  click(await quest("checkin"));
  const receipt = await rewardReceipt();
  await waitFor(() => {
    expect(entry).toHaveTextContent("2/2");
  });
  expect(receipt).toHaveTextContent("+100 credits");
  click(await findFastControl("button", "Back to work", receipt));
  await waitFor(() => {
    expect(receipt).not.toBeInTheDocument();
  });
});
test("get-started-entry-038 a check-in awaiting financial confirmation shows its review state", async () => {
  const data = rewards(["connector", "checkin"]);
  checkIn(data, { pendingReview: true });
  await home(false);
  await open();
  click(await quest("checkin"));
  const review = await screen.findByText("In review");
  expect(review).toBeVisible();
  expect(screen.queryByRole("dialog")).toBeNull();
  expect(screen.queryByText("Checked in")).toBeNull();
  await expect(quest("checkin")).resolves.not.toHaveAttribute(
    "role",
    "menuitem",
  );
});

test("get-started-entry-022 selecting Gmail starts its authorization on the local browser boundary and preserves chat", async () => {
  const auth = onboardingOAuth(context, "gmail", "Gmail");
  const item = onboardingSourceItem({
    slug: "gmail",
    label: "Gmail",
    description: "Local mail access",
    hasAccount: false,
  });
  context.mocks.api(connectorCatalogContract.oneClick, ({ respond }) => {
    return respond(200, { connectors: [connectorCatalogConnectItem(item)] });
  });
  serve(rewards());
  await home();
  const editor = await findComposerEditor();
  await fill(editor, "Keep the release checklist");
  await open();
  const picker = await intro("connector");
  click(await findFastControl("button", /Gmail/, picker));
  await expect(auth.started).resolves.toMatchObject({ slug: "gmail" });
  await waitFor(() => {
    return expect(auth.popup.location.href).toBe(auth.url);
  });
  expect(location.pathname).toBe("/");
  expect(editor.textContent).toBe("Keep the release checklist");
  expect(screen.queryByRole("dialog", { name: "Gmail" })).toBeNull();
  auth.popup.close();
});

test("Copying a pending invitation preserves its referral code and restores focus to the gift entry", async () => {
  const release = context.mocks.deferred<void>();
  serve(rewards([]));
  referral(() => {
    return true;
  }, release.promise);
  await home();
  const entry = await open();
  click(await screen.findByTestId("get-started-friend-referral"));
  const dialog = await screen.findByRole("dialog", { name: /invite friends/i });
  await expect(
    within(dialog).findByText(/buys a usage pack/i),
  ).resolves.toBeVisible();
  expect(
    within(dialog).getByRole("status", { name: /getting.*invitation link/i }),
  ).toBeVisible();
  expect(
    within(dialog).getByRole("heading", {
      name: "Invite friends, get $20 each",
    }),
  ).toBeVisible();
  expect(dialog).toHaveTextContent(
    "You get $20 in credits once a friend completes all 3 steps",
  );
  expect(
    within(dialog).getByText("Signs up with your invite link"),
  ).toBeVisible();
  expect(within(dialog).getByText("Upgrades to Pro or above")).toBeVisible();

  expect(dialog).toHaveTextContent(/expire 1 month/i);
  release.resolve();
  const keyboard = userEvent.setup();
  const copy = await findFastControl("button", "Copy invite link", dialog);
  click(copy);
  await waitFor(async () => {
    return await expect(navigator.clipboard.readText()).resolves.toBe(
      new URL("/sign-up?friend_referral=a7k2p9", location.origin).href,
    );
  });
  await keyboard.keyboard("{Escape}");
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
    expect(entry).toHaveFocus();
  });
});
test("The tenth claim makes the named connector quest non-actionable", async () => {
  const data = rewards(["connector", "workflow"]);
  Object.assign(record(data, "connector"), {
    claimedCount: 10,
    completedCount: 10,
    limit: 10,
    canEarnMore: false,
  });
  serve(data);
  await home();
  await open();
  const row = await quest("connector");
  expect(row).toHaveTextContent(/10\s*\/\s*10/);
  expect(within(row).getByText(/^Connect a connector$/i)).toBeVisible();
  expect(row).not.toHaveAttribute("role", "menuitem");
  expect(within(row).queryByText("Connect", { exact: true })).toBeNull();
});

test("get-started-entry-010 the member phone quest offers the earned credits, scannable SMS instructions and both copy controls", async () => {
  const { number, code } = phone({ linked: false });
  serve(rewards(["imessage", "workflow"]));
  await home(false);
  await open();
  const dialog = await intro("imessage");
  const content = within(dialog);
  const qr = await content.findByTestId("agentphone-link-qr");
  const image = await loadImage(
    Buffer.from(new XMLSerializer().serializeToString(qr)),
  );
  const canvas = createCanvas(408, 408);
  const paint = canvas.getContext("2d");
  paint.drawImage(image, 0, 0, canvas.width, canvas.height);
  const pixels = paint.getImageData(0, 0, canvas.width, canvas.height);
  const sms = jsQR(pixels.data, pixels.width, pixels.height);
  expect(sms?.data).toBe("sms:" + number + "?body=" + code);
  expect(qr).toBeVisible();
  expect(dialog).toHaveTextContent(/1,000/);
  expect(dialog).toHaveTextContent(/camera/i);
  expect(dialog).toHaveTextContent(/text/i);

  await expect(
    findFastControl("button", /copy.*code/i, dialog),
  ).resolves.toBeEnabled();
  await expect(
    findFastControl("button", /copy.*202.*555.*0163/i, dialog),
  ).resolves.toBeEnabled();
  await expect(
    findFastControl("button", /close/i, dialog),
  ).resolves.toBeEnabled();
});

test("get-started-entry-042 A connector chosen in the rewards picker reveals the authentication options from its detail response", async () => {
  const choice = publicStatusItem({
    connectorSlug: "github",
    label: "Choice connector",
    authMethods: ["Personal OAuth", "Workspace OAuth"].map((label, index) => {
      return {
        id: index === 0 ? "personal" : "workspace",
        grantKind: "auth-code",
        label,
        description: null,
        supportsRefresh: true,
        manualFields: [],
        startOptions: [],
      };
    }),
  });
  const release = context.mocks.deferred<void>();
  const selected = context.mocks.deferred<void>();
  context.mocks.api(
    connectorCatalogContract.get,
    async ({ params, respond }) => {
      if (params.connectorSlug !== choice.slug) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Connector unavailable" },
        });
      }
      selected.resolve();
      await release.promise;
      return respond(200, { connector: choice });
    },
  );
  context.mocks.api(connectorCatalogContract.oneClick, ({ respond }) => {
    return respond(200, { connectors: [connectorCatalogConnectItem(choice)] });
  });
  serve(rewards());
  await home();
  await open();
  const picker = await intro("connector");
  click(await findFastControl("button", /Choice connector/, picker));
  await selected.promise;
  expect(screen.queryByText("Workspace OAuth")).toBeNull();
  release.resolve();
  const dialog = await screen.findByRole("dialog", {
    name: "Connect Choice connector",
  });
  await expect(
    findFastControl("tab", "Personal OAuth", dialog),
  ).resolves.toHaveAttribute("aria-selected", "true");
  click(await findFastControl("tab", "Workspace OAuth", dialog));
  expect(
    within(dialog).getByRole("tabpanel", { name: "Workspace OAuth" }),
  ).toBeVisible();
});

test("native check-in confirms completion with rewards unavailable and no credit receipt", async () => {
  let completed = 0;
  context.mocks.api(getStartedContract.progress, ({ respond }) => {
    return respond(200, { completed, total: 3 });
  });
  context.mocks.api(getStartedContract.status, ({ respond }) => {
    return respond(503, {
      error: { code: "SERVICE_UNAVAILABLE", message: "Campaign unavailable" },
    });
  });
  const receipt = { utcDay: "2026-09-10", checkedInToday: false, streak: 4 };
  context.mocks.api(getStartedContract.dailyCheckin, ({ respond }) => {
    return respond(200, receipt);
  });
  context.mocks.api(getStartedContract.checkin, ({ respond }) => {
    completed = 1;
    return respond(202, {
      status: "pending",
      requestId: "e9ab3599-56e2-4ed9-ab59-590fa0401efd",
      checkin: { ...receipt, checkedInToday: true, streak: 5 },
    });
  });
  await home(false);
  const entry = await open();
  click(await quest("checkin"));
  const confirmation = await rewardReceipt();
  await waitFor(() => {
    expect(entry).toHaveTextContent("1/3");
  });
  expect(confirmation).toHaveTextContent("5-day streak");
  expect(confirmation).toHaveTextContent(
    "Your check-in is saved. Eligible credits usually arrive within 10 minutes.",
  );
  expect(confirmation).not.toHaveTextContent("+100 credits");
  click(await findFastControl("button", "Back to work", confirmation));
  await waitFor(() => {
    expect(confirmation).not.toBeInTheDocument();
  });
  await open();
  const done = await screen.findByText("Checked in", { exact: true });
  expect(done).toBeVisible();
  await expect(screen.findByText("5-day streak")).resolves.toBeVisible();
});

test.each([2, 6])(
  "the loading menu reserves a row for each of %i quests",
  async (total) => {
    const keys: GetStartedQuestKey[] = [
      "connector",
      "checkin",
      "slack",
      "workflow",
      "invite",
      "imessage",
    ];
    const data = rewards(keys.slice(0, total));
    const panel = context.mocks.deferred<void>();
    serveProgress(data);
    servePanel(data, () => {
      return panel.promise;
    });
    await home();
    await open();
    const popup = screen.getByRole("menu");
    const menu = within(popup);
    expect(menu.getAllByTestId("get-started-quest-skeleton")).toHaveLength(
      total,
    );
    expect(queryAllByRoleFast("menuitem", popup)).toHaveLength(0);
    panel.resolve();
    await quest("connector");
    expect(menu.queryByTestId("get-started-quest-skeleton")).toBeNull();
  },
);

test("home keeps newer panel progress after dismissal when a completion event is missed", async () => {
  const data = rewards(["connector", "slack", "imessage", "checkin"]);
  data.claimedToday = true;
  record(data, "checkin").completedCount = 1;
  let completed = 0;
  context.mocks.api(getStartedContract.progress, ({ respond }) => {
    return respond(200, { completed, total: 4 });
  });
  const panel = context.mocks.deferred<void>();
  servePanel(data, () => {
    return panel.promise;
  });
  slackStatus({ installed: false, url: oauth });
  await home();
  const entry = await screen.findByTestId("get-started-entry");
  expect(entry).toHaveTextContent("0/4");
  completed = 1;
  context.mocks.ably.trigger(GET_STARTED_REWARDS_CHANGED_EVENT, {});
  await waitFor(() => {
    expect(entry).toHaveTextContent("1/4");
  });
  completed = 2;
  await open();
  expect(entry).toHaveTextContent("1/4");
  panel.resolve();
  await quest("imessage");
  await waitFor(() => {
    expect(entry).toHaveTextContent("2/4");
  });
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("menu")).toBeNull();
  });
  expect(entry).toHaveTextContent("2/4");
  completed = 3;
  context.mocks.ably.triggerOnChannel(
    "org:org_workshop",
    GET_STARTED_REWARDS_CHANGED_EVENT,
    {},
  );
  await waitFor(() => {
    expect(entry).toHaveTextContent("3/4");
  });
  Object.assign(record(data, "imessage"), {
    completedCount: 1,
    canEarnMore: false,
  });
  await open();
  const dialog = await intro("slack");
  await findFastControl("button", "Add to Slack", dialog);
});

test("dismissing a loading menu keeps focus and applies the newer progress without reopening", async () => {
  const data = rewards(["connector", "checkin"]);
  context.mocks.api(getStartedContract.progress, ({ respond }) => {
    return respond(200, { completed: 0, total: 2 });
  });
  const panel = context.mocks.deferred<void>();
  servePanel(data, () => {
    return panel.promise;
  });
  await home();
  const entry = await open();
  expect(entry).toHaveTextContent("0/2");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByRole("menu")).toBeNull();
    expect(entry).toHaveFocus();
  });
  panel.resolve();
  await waitFor(() => {
    expect(entry).toHaveTextContent("1/2");
  });
  expect(entry).toHaveFocus();
  expect(screen.queryByRole("menu")).toBeNull();
});

test.each([
  ["presentation", "Create a presentation", "group", "Presentation templates"],
  ["website", "Build a website", "region", "Website examples"],
] as const)(
  "opens the %s creation tools from the rewards menu",
  async (key, title, role, label) => {
    serve(rewards(["presentation", "website", "checkin"]));
    await home();
    await open();
    const row = await quest(key);
    expect(row).toHaveTextContent(title);
    expect(row).toHaveTextContent("+200");
    expect(screen.queryByText("Connect a connector")).not.toBeInTheDocument();
    click(row);
    await expect(
      screen.findByRole(role, { name: label }),
    ).resolves.toBeInTheDocument();
  },
);

async function messagingChoice() {
  const data = rewards(["imessage", "checkin"]);
  Object.assign(record(data, "imessage"), {
    rewardAmount: 50,
    offersSlackAlternative: true,
  });
  serve(data);
  phone({ linked: false });
  slackStatus({ installed: false, url: oauth });
  await home();
  await open();
  await expect(quest("imessage")).resolves.toHaveTextContent(
    "Add to iMessage or Slack",
  );
  expect(screen.queryByTestId("get-started-quest-slack")).toBeNull();
  const dialog = await intro("imessage");
  expect(dialog).toHaveTextContent("50");
  return dialog;
}

test("opens the phone QR code from the shared messaging quest", async () => {
  const dialog = await messagingChoice();
  click(await findFastControl("button", "Add to iMessage", dialog));
  await expect(
    screen.findByTestId("agentphone-link-qr"),
  ).resolves.toBeVisible();
});

test("opens Slack authorization from the shared messaging quest", async () => {
  context.mocks.http.get(
    new URL(oauth).origin + new URL(oauth).pathname,
    () => {
      return new Response("<title>Slack connection</title>", {
        headers: { "Content-Type": "text/html" },
      });
    },
  );
  const tabs = vi.spyOn(DetachedBrowserContext.prototype, "newPage");
  const dialog = await messagingChoice();
  click(await findFastControl("button", "Add to Slack", dialog));
  const dest = new URL(oauth);
  dest.searchParams.set("_t", String(Date.parse(clock)));
  await waitFor(() => {
    expect(
      tabs.mock.results.map((r) => {
        return r.value.url;
      }),
    ).toContain(dest.href);
  });
  for (const tab of tabs.mock.results) {
    await tab.value.close();
  }
});

test("the rewards menu skips an unknown quest and keeps known quests usable", async () => {
  // Vitest validates the response against the server schema. Model a newer
  // server for this request while keeping the App's quest catalog unchanged.
  const { responses } = getStartedContract.status;
  const status = responses[200];
  const row = status.shape.quests.element;
  const futureRow = row.extend({
    key: row.shape.key.or(literal("future-quest")),
  });
  onTestFinished(() => {
    responses[200] = status;
  });
  Object.assign(responses, {
    200: status.extend({ quests: futureRow.array() }),
  });

  const data = rewards(["presentation", "workflow", "checkin"]);
  Object.assign(record(data, "presentation"), { key: "future-quest" });
  serve(data);
  await home();
  await open();

  await expect(screen.findByText("1,100 to go")).resolves.toBeInTheDocument();
  expect(screen.queryByText("+200")).not.toBeInTheDocument();
  const dialog = await intro("workflow");
  expect(dialog).toHaveTextContent("Automate a task your team repeats");
});

test("shows the creation catalog with the remaining balance and settled credits", async () => {
  const data = rewards([
    "presentation",
    "website",
    "imessage",
    "workflow",
    "checkin",
  ]);
  for (const key of ["imessage", "workflow"] as const) {
    const amount = key === "workflow" ? 200 : 50;
    Object.assign(record(data, key), {
      rewardAmount: amount,
      earnedCredits: amount,
      completedCount: 1,
      claimedCount: 1,
      canEarnMore: false,
    });
  }
  serve(data);
  await home();
  const entry = await open();
  expect(entry).toHaveTextContent("2/5");
  await screen.findByText("500 to go");
  await expect(quest("workflow")).resolves.toHaveTextContent("+200");
  expect(screen.queryByTestId("get-started-quest-slack")).toBeNull();
  await expect(quest("imessage")).resolves.toHaveTextContent("+50");
});
