import { inspect } from "node:util";
import { friendReferralsContract } from "@okouai/api-contracts/contracts/friend-referrals";
import {
  act,
  cleanup,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import { expect, test, vi } from "vitest";
import indexHtml from "../../../../index.html?raw";
import { mockedClerk, mockedClerkLoad } from "../../../__tests__/mock-auth.ts";
import {
  setupPage,
  startPage,
  type SetupPageAuth,
} from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { bootstrapSkeleton } from "../../../test/bootstrap-skeleton.ts";
import { installPlatformLifecycle } from "../../../test/platform-lifecycle.ts";
import { findFastControl } from "../../okou-page/__tests__/chat-message-experience-test-helpers.ts";
import {
  harbor,
  statusService,
} from "../../okou-page/__tests__/discord-consent-fixtures.ts";

const context = testContext();

const oauthDevHost = "app.vm7.ai";
const oauthUser = { id: "mira", fullName: "Mira Han" } as const;

const appHost = "app.okou.ai";
const signature = "f".repeat(64);
const developerTarget = "https://app.okou.ai/onboarding?flow=developer";
const developerSignup =
  "/sign-up?" + new URLSearchParams({ redirect_url: developerTarget });
const friendReferralCookie = "__Secure-okou-friend-referral-visit";
const discordGuild = "1000000000000045312";
const discordState = "D".repeat(43);
const discordProof = "P".repeat(43);
const discordPendingPath =
  "/settings/discord?status=pending&guild_id=" + discordGuild;
const discordEntryPath =
  discordPendingPath +
  "#" +
  new URLSearchParams({
    discord_oauth: "approve",
    state: discordState,
    approval_proof: discordProof,
  });

const continuationHost = "app.okou.ai";
const continuationMember = () => {
  return {
    user: { id: "member-erin", fullName: "Erin Ward" },
    organization: { activeOrg: null, memberships: [] },
  };
};
const signedTelegram =
  "bot=official&tgUser=682913&tgUserName=erin_case&tgDisplayName=Erin+Ward&ts=1795000000&sig=" +
  "19".repeat(32) +
  "&context=mobile&context=setup";
const continuationDestinations = [
  [
    "prefill",
    "onboarding prefill",
    "/onboarding?prefill=c7897d85-46e8-452a-ba78-c22f1053e0af",
  ],
  [
    "001",
    "email message",
    "/settings/email?message=letter-421&expires=1900000000&signature=" +
      "c9".repeat(32),
  ],
  [
    "002",
    "signed phone",
    "/settings/agentphone?handle=%2B15555550194&agent=phone-71&ts=1795000000&sig=" +
      "3e".repeat(32) +
      "&context=device&channel=imessage&context=callback",
  ],
  [
    "003",
    "Slack OAuth",
    "/connectors/slack/callback?integration=slack&code=reply-87&state=state-828&team=T602",
  ],
  [
    "004",
    "Teams OAuth",
    "/connectors/microsoft-365/callback?integration=teams&code=reply-19&state=state-813&tenantId=tenant-31",
  ],
  [
    "005",
    "GitHub installation",
    "/connectors/github/callback?integration=github&state=state-451&installation_id=58231&setup_action=install",
  ],
  [
    "006",
    "Slack settings",
    "/settings/slack?context=install&u=U19K&c=C428&w=T602&t=1795000000.728&context=team",
  ],
  ["007", "Telegram identity", "/settings/telegram?" + signedTelegram],
  ["008", "mixed-case Telegram", "/SETTINGS/Telegram/?" + signedTelegram],
  [
    "010",
    "pending Discord",
    "/settings/discord?status=pending&guild_id=892541296347801054",
  ],
  [
    "011",
    "Discord install",
    "/settings/discord/install?status=connected&guild_id=782541296347801056",
  ],
  [
    "012",
    "Teams conversation",
    "/settings/teams?conversationId=conv-903&context=team&activityId=mention-17&channelId=channel-4&tenantId=tenant-74&threadId=reply-116&teamsUserId=person-31&orgId=workspace-61&teamsAadObjectId=directory-34&context=channel",
  ],
] as const;

const localConsentTenant = "app.vm7.ai:8443";
const localConsentMember = {
  user: { id: "local-consent-reader", fullName: "Harbor Reader" },
} as const;

function oauthConsentDestination(host: string) {
  const consent = new URL("https://" + host + "/oauth-consent");
  for (const [key, value] of [
    ["client_id", "journal-client"],
    ["response_type", "code"],
    ["state", "winter-31"],
    ["scope", "openid profile"],
    ["resource", "https://calendar.example"],
    ["resource", "https://journal.example"],
  ] as const) {
    consent.searchParams.append(key, value);
  }
  return consent.href;
}

function oauthReturning(to: string) {
  return new URLSearchParams({ redirect_url: to }).toString();
}

function visitOauthPage(
  path: string,
  auth: SetupPageAuth = null,
  host = oauthDevHost,
) {
  return setupPage({
    context,
    host,
    path,
    auth,
  });
}

function openForm(path: string) {
  return setupPage({
    context,
    host: "app.okou.ai",
    auth: null,
    path,
  });
}

/** The viewport meta the deployed document ships with. */
function installDeployedViewport(): {
  readonly meta: HTMLMetaElement;
  readonly appPolicy: string;
} {
  const deployed = new DOMParser()
    .parseFromString(indexHtml, "text/html")
    .querySelector<HTMLMetaElement>('meta[name="viewport"]');
  if (!deployed) {
    throw new Error("index.html is missing its viewport meta");
  }
  const meta = document.importNode(deployed, true);
  document.head.append(meta);
  context.signal.addEventListener(
    "abort",
    () => {
      meta.remove();
    },
    { once: true },
  );
  return { meta, appPolicy: deployed.content };
}

function pinchPrevented(): boolean {
  return !fireEvent(
    document.body,
    new Event("gesturestart", { bubbles: true, cancelable: true }),
  );
}

function controlWheelPrevented(): boolean {
  // Happy DOM's WheelEvent drops modifier keys, so the trackpad pinch arrives
  // as its MouseEvent base with the same wheel type and Control key.
  return !fireEvent(
    document.body,
    new MouseEvent("wheel", { bubbles: true, cancelable: true, ctrlKey: true }),
  );
}

function pushBrowserPath(path: string): void {
  window.history.pushState({}, "", path);
  window.dispatchEvent(new PopStateEvent("popstate"));
}

async function visitReturnPage(path: string) {
  await setupPage({ context, host: appHost, path, auth: null });
}

async function clerkChooses(url: string) {
  const push = mockedClerkLoad.mock.lastCall?.[0]?.routerPush;
  if (!push) {
    throw new Error("Clerk did not receive a routing callback");
  }
  const documentNavigation = vi.fn<(target: string | URL) => void>();
  await act(async () => {
    await push(url, { windowNavigate: documentNavigation });
  });
  return documentNavigation;
}

function formDestination(form: HTMLElement) {
  const value = form.dataset.clerkForceRedirectUrl;
  expect(value).toBeTruthy();
  return new URL(value!);
}

function browserRecords() {
  const messages: unknown[][] = [];
  for (const level of [
    "log",
    "info",
    "debug",
    "warn",
    "error",
    "trace",
    "table",
    "group",
    "groupCollapsed",
  ] as const) {
    vi.spyOn(console, level).mockImplementation((...args: unknown[]) => {
      messages.push(args);
    });
  }
  const storage = vi.spyOn(Storage.prototype, "setItem");
  return () => {
    return inspect(
      [
        messages,
        storage.mock.calls,
        Object.entries(localStorage),
        Object.entries(sessionStorage),
      ],
      { depth: null },
    );
  };
}

async function followOrganizationRedirect(entry: string) {
  // No form renders in the document that initiates a full-page redirect.
  await startPage({
    context,
    path: entry,
    host: continuationHost,
    auth: continuationMember(),
  });
  await waitFor(() => {
    expect(window.location.pathname).toBe("/sign-in/tasks/choose-organization");
  });
  const next = new URL(window.location.href);
  expect(next.origin).toBe("https://" + continuationHost);
  cleanup();
  await setupPage({
    context: createTestRuntime(context),
    path: next.pathname + next.search + next.hash,
    host: next.host,
    auth: continuationMember(),
  });
  const form = await screen.findByTestId("clerk-sign-in");
  expect(form).toBeVisible();
  return { next, form };
}

function localConsentLogin(returnHost: string) {
  const request = new URL("https://" + returnHost + "/oauth-consent");
  request.searchParams.set("client_id", "fixture.harbor");
  const query = new URLSearchParams({ redirect_url: request.href });
  return {
    request,
    options: {
      context,
      host: localConsentTenant,
      auth: localConsentMember,
      path: "/sign-in?" + query.toString(),
    },
  };
}

test.each([
  ["001", oauthDevHost],
  ["002", "app.okou.ai"],
] as const)(
  "auth-v1-oauth-%s Both login surfaces preserve the full consent request on %s",
  async (_id, host) => {
    const to = oauthConsentDestination(host);
    await visitOauthPage("/sign-in?" + oauthReturning(to), null, host);
    const form = await screen.findByTestId("clerk-sign-in");
    expect(form).toHaveAttribute("data-clerk-force-redirect-url", to);
    expect(screen.getByTestId("clerk-google-one-tap")).toHaveAttribute(
      "data-sign-in-force-redirect-url",
      to,
    );
    expect(
      JSON.parse(
        screen.getByTestId("clerk-provider-config").dataset
          .clerkAllowedRedirectOrigins ?? "[]",
      ),
    ).toContain("https://" + host);
    expect(form).toHaveAttribute("data-clerk-sign-up-force-redirect-url", to);
  },
);

async function visitMcpAuth(mode: "sign-in" | "sign-up") {
  const request = new URL("https://app.okou.ai/oauth-consent");
  request.search = new URLSearchParams({
    client_id: "oauth-client-7f3a",
    redirect_uri: "https://partner.example.test/callback",
    resource: "https://okou.ai/mcp",
    state: "opaque-state",
  }).toString();
  await visitOauthPage(
    `/${mode}#/?` + oauthReturning(request.href),
    null,
    request.host,
  );
  return {
    form: await screen.findByTestId("clerk-" + mode),
    signIn: request.href,
    signUp: request.href + "#okou-mcp-signup",
  };
}

test("only registration from sign-in or One Tap marks a return to MCP consent", async () => {
  const { form, signIn, signUp } = await visitMcpAuth("sign-in");
  expect(form).toHaveAttribute("data-clerk-force-redirect-url", signIn);
  expect(form).toHaveAttribute("data-clerk-sign-up-force-redirect-url", signUp);
  const oneTap = screen.getByTestId("clerk-google-one-tap");
  expect(oneTap).toHaveAttribute("data-sign-up-force-redirect-url", signUp);
  expect(oneTap).toHaveAttribute("data-sign-in-force-redirect-url", signIn);
});

test("switching to sign-in from registration keeps the original MCP request", async () => {
  const { form, signIn, signUp } = await visitMcpAuth("sign-up");
  expect(form).toHaveAttribute("data-clerk-force-redirect-url", signUp);
  expect(form).toHaveAttribute("data-clerk-sign-in-force-redirect-url", signIn);
});

test("auth-v1-oauth-003 A hash continuation survives registration from sign-in", async () => {
  const to = oauthConsentDestination(oauthDevHost);
  await visitOauthPage("/sign-in#/?" + oauthReturning(to));
  const form = await screen.findByTestId("clerk-sign-in");
  expect(form).toHaveAttribute("data-clerk-force-redirect-url", to);
  expect(form).toHaveAttribute("data-clerk-sign-up-force-redirect-url", to);
});

test("auth-v1-oauth-004 A hash continuation on sign-up is offered on the sign-in form", async () => {
  const to = oauthConsentDestination(oauthDevHost);
  await visitOauthPage("/sign-up#/?" + oauthReturning(to));
  const form = await screen.findByTestId("clerk-sign-up");
  expect(form).toHaveAttribute("data-clerk-force-redirect-url", to);
  const link = new URL(form.dataset.clerkSignInUrl ?? "", location.href);
  expect(link.pathname).toBe("/sign-in");
  expect(new URLSearchParams(link.hash.split("?")[1]).get("redirect_url")).toBe(
    to,
  );
});

test("auth-v1-oauth-015 A sibling path under consent stays a regular form return", async () => {
  const to = "https://app.vm7.ai/oauth-consent/other";
  await visitOauthPage("/sign-in?" + oauthReturning(to));
  await expect(screen.findByTestId("clerk-sign-in")).resolves.toHaveAttribute(
    "data-clerk-force-redirect-url",
    to,
  );
  expect(mockedClerk.redirectWithAuth).not.toHaveBeenCalled();
});

test.each([
  ["017", "sign-in"],
  ["018", "sign-up"],
] as const)(
  "auth-v1-oauth-%s An active session leaves %s for the SDK-decorated consent page",
  async (_id, mode) => {
    const to = oauthConsentDestination(oauthDevHost);
    const decorated = to + "&session_marker=issued-by-clerk";
    mockedClerk.buildUrlWithAuth.mockImplementation((uri) => {
      return uri + "&session_marker=issued-by-clerk";
    });
    await startPage({
      context,
      host: oauthDevHost,
      path: "/" + mode + "?" + oauthReturning(to),
      auth: { user: oauthUser },
    });
    await waitFor(() => {
      expect(window.location.href).toBe(decorated);
    });
    expect(mockedClerk.redirectWithAuth.mock.calls).toStrictEqual([[to]]);
    expect(screen.queryByTestId("clerk-" + mode)).toBeNull();
  },
);

test.each([
  ["019", "/sign-in/tasks/choose-organization", ""],
  ["020", "/sign-in/factor-two", ""],
  ["022", "/sign-in", "&__clerk_ticket=invite-mira"],
  ["023", "/sign-in", "&prompt=login"],
] as const)(
  "auth-v1-oauth-%s Clerk retains the requested interactive step %s%s",
  async (_id, path, extra) => {
    await visitOauthPage(
      path +
        "?" +
        oauthReturning(oauthConsentDestination(oauthDevHost)) +
        extra,
      { user: oauthUser },
    );
    await expect(screen.findByTestId("clerk-sign-in")).resolves.toBeVisible();
    expect(mockedClerk.redirectWithAuth).not.toHaveBeenCalled();
  },
);

test.each([
  ["025", "prompt", "login"],
  ["027", "max_age", "0"],
] as const)(
  "auth-v1-oauth-%s A signed-out consent request with %s=%s shows sign-in",
  async (_id, key, value) => {
    const to = new URL(oauthConsentDestination(oauthDevHost));
    to.searchParams.set(key, value);
    await visitOauthPage("/sign-in?" + oauthReturning(to.href));
    await expect(screen.findByTestId("clerk-sign-in")).resolves.toBeVisible();
    expect(mockedClerk.redirectWithAuth).not.toHaveBeenCalled();
  },
);

test("auth-v1-oauth-029 A pending organization task keeps the user at sign-in", async () => {
  await visitOauthPage(
    "/sign-in?" + oauthReturning(oauthConsentDestination(oauthDevHost)),
    {
      user: {
        ...oauthUser,
        clientSessions: [
          {
            id: "mira-pending",
            status: "pending",
            currentTask: { key: "choose-organization" },
          },
        ],
      },
    },
  );
  await expect(screen.findByTestId("clerk-sign-in")).resolves.toBeVisible();
  expect(mockedClerk.redirectWithAuth).not.toHaveBeenCalled();
});

test("auth-v1-page-006 The nested organization task renders its base sign-in form alone", async () => {
  await openForm("/sign-in/tasks/choose-organization");
  const form = await screen.findByTestId("clerk-sign-in");
  expect(within(form).getByText("/sign-in")).toBeVisible();
  expect(screen.queryByTestId("clerk-google-one-tap")).toBeNull();
  expect(document.title).toBe("Sign in | Okou");
});

test("auth-v1-page-011 Trusted skeleton navigation survives sign-in, One Tap and registration", async () => {
  const target = "https://app.okou.ai/_/skeleton";
  context.mocks.browser.matchMedia(false);
  await openForm("/sign-in?" + new URLSearchParams({ redirect_url: target }));
  const form = await screen.findByTestId("clerk-sign-in");
  expect(form).toHaveAttribute("data-clerk-force-redirect-url", target);
  expect(form).toHaveAttribute("data-clerk-sign-up-force-redirect-url", target);
  expect(screen.getByTestId("clerk-google-one-tap")).toHaveAttribute(
    "data-sign-in-force-redirect-url",
    target,
  );
  expect(document.title).toBe("Sign in | Okou");
  expect(screen.getByLabelText("Go to Okou home")).toHaveAttribute("href", "/");
});

test("auth-v1-page-015 Address verification keeps the theme on a sibling-site signup return", async () => {
  const target = "https://www.okou.ai/connector/success?vm0_theme=light";
  await openForm(
    "/sign-up/verify-email-address?" +
      new URLSearchParams({ redirect_url: target }),
  );
  await expect(screen.findByTestId("clerk-sign-up")).resolves.toHaveAttribute(
    "data-clerk-force-redirect-url",
    target,
  );
});

test("A Clerk UI load failure reports the error without a partial auth form", async () => {
  const clerk = context.mocks.clerk();
  // Clerk's core script waits on the first gate; the hosted UI script that the
  // sign-in route requests later waits on the second.
  const core = clerk.resourcePending();
  const page = await startPage({ context, path: "/sign-in", auth: null });
  const ui = clerk.resourcePending();
  core.resolve();
  await waitFor(() => {
    expect(clerk.uiRequests).not.toStrictEqual([]);
  });

  clerk.resourceUnavailable(new Error("Clerk UI script failed to load"));
  ui.resolve();

  await page.content;
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Oops! Something went sideways",
  );
  expect(screen.queryByTestId("clerk-sign-in")).not.toBeInTheDocument();
  expect(bootstrapSkeleton()).toHaveAttribute("aria-hidden", "true");
});

test("Leaving hosted auth restores the existing app zoom policy", async () => {
  const { meta, appPolicy } = installDeployedViewport();
  expect(appPolicy).toMatch(/user-scalable=no/u);

  await setupPage({ context, path: "/sign-in", auth: null });
  await expect(screen.findByTestId("app-sign-in")).resolves.toBeVisible();
  expect(pinchPrevented()).toBeFalsy();
  expect(controlWheelPrevented()).toBeFalsy();

  pushBrowserPath("/sign-up");

  await expect(screen.findByTestId("app-sign-up")).resolves.toBeVisible();
  expect(meta.content).not.toMatch(/maximum-scale|user-scalable/u);
  expect(pinchPrevented()).toBeFalsy();
  expect(controlWheelPrevented()).toBeFalsy();

  pushBrowserPath("/_/error");

  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Oops! Something went sideways",
  );
  expect(meta.content).toBe(appPolicy);
  expect(pinchPrevented()).toBeTruthy();
  expect(controlWheelPrevented()).toBeTruthy();
});

test("A nested sign-in route retains its state on the canonical Okou app", async () => {
  const returnUrl = "https://app.okou.ai/workflows";
  const search = new URLSearchParams({
    __clerk_status: "verified",
    redirect_url: returnUrl,
  });
  const path = `/sign-in/factor-one?${search}#second-factor`;

  await setupPage({ context, path, host: "app.okou.ai", auth: null });

  await expect(screen.findByTestId("app-sign-in")).resolves.toBeVisible();
  const signIn = screen.getByTestId("clerk-sign-in");
  expect(signIn).toHaveAttribute("data-clerk-force-redirect-url", returnUrl);
  expect(window.location.href).toBe(`https://app.okou.ai${path}`);
  expect(new URL(window.location.href).searchParams.get("redirect_url")).toBe(
    returnUrl,
  );
});

test.each([
  [
    "integration-continuation-016",
    "/settings/email",
    "message=inbox-fixture&expires=2080000000&signature=" +
      signature +
      "&message=followup",
    "#thread",
  ],
  [
    "integration-continuation-017",
    "/settings/agentphone",
    "handle=%2B12025550101&agent=agent-local&ts=1810000000&sig=" +
      signature +
      "&channel=sms&channel=voice",
    "#account",
  ],
  [
    "integration-continuation-018",
    "/connectors/slack/callback",
    "integration=slack&status=connected&team=TLOCAL&team=TSECOND",
    "#installation",
  ],
  [
    "integration-continuation-023",
    "/SetTings/TeleGram/",
    "tgUser=12345&bot=67890&ts=1810000000&sig=" +
      signature +
      "&tgUserName=localuser",
    "#telegram",
  ],
  [
    "prefill-login-return",
    "/onboarding",
    "prefill=c7897d85-46e8-452a-ba78-c22f1053e0af",
    "",
  ],
] as const)(
  "%s Signing up from a protected %s link preserves its complete public return address",
  async (_id, path, query, hash) => {
    const entry = path + "?" + query + hash;
    const departure = createTestRuntime(context);
    installPlatformLifecycle(departure.signal);
    await startPage({
      context: departure,
      host: appHost,
      path: entry,
      auth: null,
    });
    await waitFor(() => {
      return expect(location.pathname).toBe("/sign-in");
    });
    const address = location.href;
    cleanup();
    vi.mocked(history.replaceState).mockRestore();
    departure.dispose();
    const arrival = createTestRuntime(context);
    installPlatformLifecycle(arrival.signal);
    await setupPage({
      context: arrival,
      path: address,
      host: appHost,
      auth: null,
    });
    const signIn = await screen.findByTestId("clerk-sign-in");
    const expected = new URL(entry, "https://" + appHost);
    expect(formDestination(signIn).href).toBe(expected.href);
    await clerkChooses(
      "/sign-in/create/verify-email-address" + location.search,
    );
    expect(location.pathname).toBe("/sign-in/create/verify-email-address");
    const registration = await screen.findByTestId("clerk-sign-in");
    expect(registration).toHaveAttribute("data-clerk-with-sign-up", "true");
    expect(registration).toHaveAttribute(
      "data-clerk-sign-up-force-redirect-url",
      expected.href,
    );
  },
);

test("An active session continues to developer onboarding without signing up again", async () => {
  await startPage({
    context,
    host: appHost,
    path: developerSignup,
    auth: { user: { id: "member-erin", fullName: "Erin Ward" } },
  });
  await waitFor(() => {
    expect(window.location.href).toBe(developerTarget);
  });
});

test("Signed-out developers keep the onboarding destination through sign-up", async () => {
  await visitReturnPage(developerSignup);
  const form = await screen.findByTestId("clerk-sign-up");
  expect(formDestination(form).href).toBe(developerTarget);
});

test("An active session continues to developer onboarding even with tracking query parameters", async () => {
  const trackedTarget = `${developerTarget}&utm_source=chatgpt.com#start`;
  await startPage({
    context,
    host: appHost,
    path:
      "/sign-up?" +
      new URLSearchParams({
        redirect_url: trackedTarget,
        utm_source: "chatgpt.com",
      }),
    auth: { user: { id: "member-erin", fullName: "Erin Ward" } },
  });
  await waitFor(() => {
    expect(window.location.href).toBe(trackedTarget);
  });
});

test.each([
  ["an ordinary signup", "/sign-up"],
  ["a developer invitation", developerSignup + "&__clerk_ticket=invite-test"],
  ["an invitation", "/sign-up?__clerk_ticket=invite-test"],
  [
    "a sibling-site return",
    "/sign-up?" +
      new URLSearchParams({
        redirect_url: "https://www.okou.ai/en/gift?redeemCode=WELCOME",
      }),
  ],
])(
  "Sign-up keeps %s interactive even with an active session",
  async (_label, path) => {
    await setupPage({
      context,
      host: appHost,
      path,
      auth: { user: { id: "member-erin", fullName: "Erin Ward" } },
    });
    await expect(
      screen.findByTestId("clerk-sign-up"),
    ).resolves.toBeInTheDocument();
  },
);

test("auth-v1-page-007 Clerk's password step and browser Back preserve both strategy parameters and each fragment", async () => {
  await visitReturnPage("/sign-in?screen=identifier#start");
  await screen.findByTestId("clerk-sign-in");
  const assign = context.mocks.browser.locationAssign();
  const external = await clerkChooses(
    "/sign-in/factor-one?strategy=password&strategy=passkey#challenge",
  );
  expect(location.pathname).toBe("/sign-in/factor-one");
  expect(new URLSearchParams(location.search).getAll("strategy")).toStrictEqual(
    ["password", "passkey"],
  );
  expect(location.hash).toBe("#challenge");
  expect(screen.getByTestId("clerk-sign-in")).toBeInTheDocument();
  expect(assign.calls).toStrictEqual([]);
  expect(external).not.toHaveBeenCalled();
  act(() => {
    return history.back();
  });
  await waitFor(() => {
    return expect(location.pathname + location.search + location.hash).toBe(
      "/sign-in?screen=identifier#start",
    );
  });
  expect(screen.getByTestId("clerk-sign-in")).toBeInTheDocument();
});

test("auth-v1-page-001 An unavailable invitation still opens branded sign-up", async () => {
  const lookedUp = context.mocks.deferred<string>();
  context.mocks.api(friendReferralsContract.visit, ({ body, respond }) => {
    lookedUp.resolve(body.code);
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Invitation no longer active" },
    });
  });
  await visitReturnPage("/sign-up?friend_referral=A7K2P9");
  await expect(lookedUp.promise).resolves.toBe("a7k2p9");
  await expect(screen.findByTestId("clerk-sign-up")).resolves.toBeVisible();
  expect(document.title).toBe("Sign up | Okou");
});

test("auth-v1-page-002 Signup retains the return link while setting a secure host-only invitation cookie for thirty days", async () => {
  const destination = "https://app.okou.ai/onboarding?source=friend";
  const returned = "signed-local-visit-A7";
  const store = vi.spyOn(document, "cookie", "set");
  const code = context.mocks.deferred<string>();
  context.mocks.api(friendReferralsContract.visit, ({ respond, body }) => {
    code.resolve(body.code);
    return respond(200, { token: returned });
  });
  await visitReturnPage(
    "/sign-up?friend_referral=A7K2P9&redirect_url=" +
      encodeURIComponent(destination) +
      "#start",
  );
  await expect(code.promise).resolves.toBe("a7k2p9");
  const form = await screen.findByTestId("clerk-sign-up");
  expect(formDestination(form).href).toBe(destination);
  const raw = store.mock.calls
    .map(([value]) => {
      return value;
    })
    .find((x) => {
      return x.startsWith(friendReferralCookie + "=" + returned);
    });
  expect(raw).toBeDefined();
  const attributes = raw!.split(";").map((s) => {
    return s.trim().toLowerCase();
  });
  expect(attributes).toStrictEqual(
    expect.arrayContaining([
      "path=/",
      "max-age=2592000",
      "samesite=lax",
      "secure",
    ]),
  );
  expect(
    attributes.some((a) => {
      return a.startsWith("domain=");
    }),
  ).toBeFalsy();
  expect(document.cookie).toContain(friendReferralCookie + "=" + returned);
  expect(
    new URLSearchParams(location.search).get("friend_referral"),
  ).toBeNull();
  expect(new URLSearchParams(location.search).get("redirect_url")).toBe(
    destination,
  );
  expect(location.hash).toBe("#start");
});

test.each([
  ["auth-v1-page-003", "registered"],
  ["auth-v1-page-004", "ineligible"],
] as const)(
  "%s The invitation survives Clerk verification and is consumed on the authenticated %s result",
  async (_id, status) => {
    const signed = "signed-visit-" + status;
    const hold = context.mocks.deferred<void>(),
      submission = context.mocks.deferred<string>();
    context.mocks.api(friendReferralsContract.visit, ({ respond }) => {
      return respond(200, { token: signed });
    });
    context.mocks.api(
      friendReferralsContract.register,
      async ({ body, respond }) => {
        if (!submission.settled()) {
          submission.resolve(body.token);
        }
        await hold.promise;
        return respond(200, { status });
      },
    );
    const initial = createTestRuntime(context);
    installPlatformLifecycle(initial.signal);
    await setupPage({
      context: initial,
      host: appHost,
      path: "/sign-up?friend_referral=A7K2P9",
      auth: null,
    });
    await screen.findByTestId("clerk-sign-up");
    await clerkChooses("/sign-up/verify-email-address");
    await waitFor(() => {
      return expect(location.pathname).toBe("/sign-up/verify-email-address");
    });
    expect(document.cookie).toContain(friendReferralCookie + "=" + signed);
    cleanup();
    vi.mocked(history.replaceState).mockRestore();
    initial.dispose();
    const authenticated = createTestRuntime(context);
    installPlatformLifecycle(authenticated.signal);
    try {
      const app = await startPage({
        context: authenticated,
        host: appHost,
        path: "/",
      });
      await expect(submission.promise).resolves.toBe(signed);
      expect(document.cookie).toContain(friendReferralCookie + "=" + signed);
      hold.resolve();
      await app.ready;
      await waitFor(() => {
        return expect(document.cookie).not.toContain(
          friendReferralCookie + "=",
        );
      });
    } finally {
      if (!hold.settled()) {
        hold.resolve();
      }
    }
  },
);

test("auth-v1-page-005 Hosted sign-in exposes both Clerk return targets, One Tap, branding and its loaded UI", async () => {
  context.mocks.browser.matchMedia((q) => {
    return q.includes("min-width");
  });
  const sdk = context.mocks.clerk();
  await visitReturnPage("/sign-in");
  const form = await screen.findByTestId("clerk-sign-in"),
    tap = await screen.findByTestId("clerk-google-one-tap");
  expect(form).toBeVisible();
  expect(form.dataset.clerkSignInUrl).toBe("/sign-in");
  expect(form).toHaveAttribute("data-clerk-with-sign-up", "true");
  expect(form).toHaveAttribute(
    "data-clerk-sign-up-force-redirect-url",
    "https://app.okou.ai/onboarding",
  );
  expect(formDestination(form).href).toBe("https://app.okou.ai/");
  expect(tap).toHaveAttribute(
    "data-sign-in-force-redirect-url",
    "https://app.okou.ai",
  );
  expect(tap).toHaveAttribute(
    "data-sign-up-force-redirect-url",
    "https://app.okou.ai",
  );
  expect(screen.getByAltText("Okou")).toBeVisible();
  expect(document.title).toBe("Sign in | Okou");
  expect(document.getElementById("app-bootstrap-skeleton")).toHaveAttribute(
    "aria-hidden",
    "true",
  );
  expect(
    sdk.uiRequests.some((src) => {
      return src.includes("clerk");
    }),
  ).toBeTruthy();
});

test.each([
  ["integration-continuation-034", "/sign-in"],
  ["integration-continuation-036", "/sign-in/tasks/choose-organization"],
] as const)(
  "%s Discord preserves only public callback context when routing to %s",
  async (_id, destination) => {
    const records = browserRecords();
    const auth =
      destination === "/sign-in"
        ? null
        : {
            user: { id: "visiting-member", fullName: "Studio member" },
            organization: {
              activeOrg: null,
              memberships: [{ id: "org_studio" }, { id: "org_guest" }],
            },
          };
    await startPage({
      context,
      host: "app.okou.ai",
      path: discordEntryPath,
      auth,
    });
    await waitFor(() => {
      return expect(location.pathname).toBe(destination);
    });
    const outer = new URL(location.href);
    const back = outer.searchParams.get("redirect_url");
    expect(back).toBeTruthy();
    const target = new URL(back!);
    expect(target.origin).toBe("https://app.okou.ai");
    expect(target.pathname + target.search).toBe(discordPendingPath);
    expect(target.hash).toBe("");
    expect(outer.href).not.toContain(discordProof);
    expect(outer.hash).toBe("");
    expect(records()).not.toContain(discordProof);
  },
);

test("integration-continuation-038 A replacement user opening the sanitized callback sees the interrupted result and can return to Works", async () => {
  const leaving = createTestRuntime(context);
  installPlatformLifecycle(leaving.signal);
  await startPage({
    context: leaving,
    host: "app.okou.ai",
    auth: null,
    path: discordEntryPath,
  });
  await waitFor(() => {
    return expect(location.pathname).toBe("/sign-in");
  });
  const redirect = new URL(location.href).searchParams.get("redirect_url");
  expect(redirect).toBeTruthy();
  cleanup();
  vi.mocked(history.replaceState).mockRestore();
  leaving.dispose();
  const replacement = createTestRuntime(context);
  installPlatformLifecycle(replacement.signal);
  statusService(replacement, () => {
    return { isAvailable: true, isConnected: false };
  });
  await setupPage({
    context: replacement,
    host: "app.okou.ai",
    auth: harbor.auth,
    path: redirect!,
  });
  await screen.findByText("Connection failed");
  await screen.findByText("This authorization was interrupted or refreshed.");
  await expect(
    findFastControl("link", "Back to settings"),
  ).resolves.toHaveAttribute("href", "/works");
  expect(location.hash).toBe("");
});

test.each(continuationDestinations)(
  "integration-continuation-%s The chooser carries %s through to the hosted sign-in form",
  async (_id, _name, destination) => {
    const entry = destination + "#workspace-access";
    const expected = new URL(entry, "https://" + continuationHost).href;
    const { next, form } = await followOrganizationRedirect(entry);
    expect(next.searchParams.get("redirect_url")).toBe(expected);
    expect(form).toHaveAttribute("data-clerk-force-redirect-url", expected);
  },
);

test("integration-continuation-031 Works opens organization selection without a return destination", async () => {
  const { next, form } = await followOrganizationRedirect("/works");
  expect(next.searchParams.has("redirect_url")).toBeFalsy();
  expect(form).toHaveAttribute(
    "data-clerk-force-redirect-url",
    "https://" + continuationHost,
  );
});

test("integration-continuation-039 An external Telegram-looking return leaves the chooser pointing home", async () => {
  const query = new URLSearchParams({
    redirect_url: "https://external.example/settings/telegram?context=mobile",
  });
  await setupPage({
    context,
    host: continuationHost,
    auth: null,
    path: "/sign-in/tasks/choose-organization?" + query,
  });
  await expect(screen.findByTestId("clerk-sign-in")).resolves.toHaveAttribute(
    "data-clerk-force-redirect-url",
    "https://app.okou.ai",
  );
});

test("auth-oauth-consent-001 Local sign-in continues to the same port's consent request", async () => {
  const { request, options } = localConsentLogin(localConsentTenant);
  await startPage(options);
  await waitFor(() => {
    return expect(location.href).toBe(request.href);
  });
  expect(mockedClerk.redirectWithAuth).toHaveBeenCalledWith(request.href);
});

test("auth-oauth-consent-003 A storefront consent destination leaves the member at the local sign-in form", async () => {
  const { options } = localConsentLogin("www.vm7.ai:8443");
  await setupPage(options);
  await expect(screen.findByTestId("clerk-sign-in")).resolves.toBeVisible();
  expect(location.host).toBe(localConsentTenant);
  expect(location.pathname).toBe("/sign-in");
  expect(mockedClerk.redirectWithAuth).not.toHaveBeenCalled();
});
