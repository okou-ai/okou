import { RUN_THREAD_ID, RUN_PATH } from "./chat-capability-test-helpers.ts";
import {
  mockAuthorization,
  mockReview,
  reviewId,
} from "./chat-action-fixture.ts";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { verifySession } from "../../../test/mocks/clerk-react.ts";
import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { connectorOAuthCompletionContract } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import {
  connectorAccountsContract,
  type PendingConnectorAuthorization,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { walletCallbackContract } from "@okouai/api-contracts/contracts/wallet";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import { test, expect, vi } from "vitest";
import { setupPage, startPage, click } from "../../../__tests__/page-helper.ts";
import { desktop } from "./desktop-chat-test-helpers.ts";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { acme, design } from "./switcher-directory-fixture.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { initSentry } from "../../../lib/sentry.ts";
import {
  browserAuthMethod,
  catalogConnector,
} from "./chat-capability-connector-test-helpers.ts";
import { findNamedLink } from "./chat-attachment-test-helpers.ts";
import { mockPublicConnectorStatus } from "./connector-page-test-helpers.ts";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import {
  findButton,
  findEnabledButton,
  queryButton,
} from "./chat-run-test-fixtures.ts";

const context = testContext();

const attemptId = "b86a89e2-052a-4c88-ae3e-1d71aa1631d2";
const ticket = "a".repeat(43);

function stageBrowserReturn() {
  context.mocks.api(
    connectorOAuthCompletionContract.submitReturn,
    ({ respond }) => {
      return respond(200, { attemptId, ticket });
    },
  );
}

function stageGitHub() {
  context.mocks.api(
    connectorOAuthCompletionContract.submitReturn,
    ({ body, respond }) => {
      expect(body).toStrictEqual({
        target: { kind: "builtin", connectorSlug: "github" },
        query: { code: "port-code", state: "review" },
      });
      return respond(200, { attemptId, ticket });
    },
  );
}

test("sign-in continues the same tab without sending provider credentials or the ticket to Clerk", async () => {
  stageGitHub();
  await startPage({
    context,
    auth: null,
    host: "app.okou.ai",
    path: "/connectors/github/callback?state=review&code=port-code",
  });
  await waitFor(() => {
    expect(location.pathname).toBe("/sign-in");
  });
  expect(new URL(location.href).searchParams.get("redirect_url")).toBe(
    "https://app.okou.ai/connectors/oauth/return",
  );
});

test.each([
  ["android", "app.okou.ai"],
  ["ios", "staging-app.omby.ai"],
] as const)(
  "%s returns to the verified app without signing in or claiming success",
  async (platform, host) => {
    const navigation = context.mocks.browser.locationAssign();
    await setupPage({
      context,
      auth: null,
      host,
      path: `/connectors/oauth/return#attemptId=${attemptId}&ticket=${ticket}&platform=${platform}`,
    });
    const destination = `https://${host}/native/connector-authorization?attemptId=${attemptId}${platform === "android" ? "&platform=android" : ""}#ticket=${ticket}`;
    await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
      "href",
      destination,
    );
    expect(navigation.calls).toStrictEqual([destination]);
    expect(location.hash).toBe("");
    expect(screen.queryByText("Connected")).not.toBeInTheDocument();
  },
);

test.each([
  ["app.okou.ai", "ai.okou.desktop"],
  ["staging-app.omby.ai", "ai.okou.desktop.dev"],
] as const)(
  "a signed-out browser hands only a one-time Desktop ticket back from %s",
  async (host, scheme) => {
    const navigation = context.mocks.browser.locationAssign();
    context.mocks.api(
      connectorOAuthCompletionContract.submitReturn,
      ({ body, respond }) => {
        expect(body.query).toStrictEqual({
          code: "port-code",
          state: "review",
        });
        return respond(200, { attemptId, ticket, desktopReturn: true });
      },
    );
    await setupPage({
      context,
      auth: null,
      host,
      path: "/connectors/github/callback?state=review&code=port-code",
    });
    const destination =
      scheme + "://connector-authorization/" + attemptId + "#ticket=" + ticket;
    await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
      "href",
      destination,
    );
    expect(navigation.calls).toStrictEqual([destination]);
    expect(location.search + location.hash).toBe("");
    expect(screen.queryByText("Connected")).toBeNull();
  },
);

test("Desktop can cancel a browser connection without opening a popup or waiting for a receipt", async () => {
  const authorizationUrl = "https://stripe.example.test/approval";
  const provider = context.mocks.deferred<null>();
  const open = vi.fn<(id: string, url: string) => Promise<string | null>>(
    () => {
      return provider.promise;
    },
  );
  const cancel = vi.fn<(id: string) => void>(() => {
    provider.resolve(null);
  });
  desktop(undefined, undefined, { open, cancel });
  const popup = context.mocks.browser.open(null);
  mockPublicConnectorStatus(context, [
    catalogConnector({
      slug: "stripe",
      label: "Stripe",
      method: browserAuthMethod(),
    }),
  ]);
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ request, respond }) => {
      expect(request.headers.get("X-Okou-Connector-Return")).toBe("desktop");
      return respond(200, { authorizationUrl, oauthAttemptId: attemptId });
    },
  );
  await setupPage({ context, path: "/connectors" });
  click(await findButton("Connect Stripe"));
  await waitFor(() => {
    expect(open).toHaveBeenCalledWith(attemptId, authorizationUrl);
  });
  expect(popup.calls).toStrictEqual([]);
  click(await findButton("Cancel"));
  await expect(
    findEnabledButton("Connect Stripe"),
  ).resolves.toBeInTheDocument();
  expect(cancel).toHaveBeenCalledWith(attemptId);
});

const originalToken = "original-token";

async function switchBackToOriginalAccount(path: string, parameters: string) {
  const clerk = context.mocks.clerk();
  const reload = vi.spyOn(window.location, "reload");
  const host = "app.okou.ai";
  const cleanUrl = `https://${host}${path}`;
  const user = { id: "original-user", fullName: "Original User" };
  const session = { id: "original-session", token: originalToken };
  const organization = {
    activeOrg: design,
    memberships: [{ id: "membership-design", organization: design }],
  };
  await setupPage({
    context: createTestRuntime(context),
    host,
    path: path + parameters,
  });
  click(await findButton("Switch account"));
  await waitFor(() => {
    expect(mockedClerk.openSignIn.mock.lastCall?.[0]).toMatchObject({
      fallbackRedirectUrl: cleanUrl,
      forceRedirectUrl: cleanUrl,
    });
  });
  clerk.user(user, session);
  clerk.organization(organization);
  clerk.stateChanged();
  expect(location.href).toBe(cleanUrl);
  expect(reload).toHaveBeenCalledOnce();
  cleanup();
  await setupPage({
    context,
    host,
    path,
    auth: { user, session, organization },
  });
}

test("switching accounts across workspaces resumes the same browser return", async () => {
  context.mocks.api(
    connectorOAuthCompletionContract.complete,
    ({ body, request, respond }) => {
      expect(body).toStrictEqual({ kind: "return", attemptId, ticket });
      const token = request.headers.get("authorization");
      return token === `Bearer ${originalToken}`
        ? respond(200, { status: "success", username: "octocat" })
        : respond(400, {
            error: { code: "BAD_REQUEST", message: "Wrong session" },
          });
    },
  );
  await switchBackToOriginalAccount(
    "/connectors/oauth/return",
    `#attemptId=${attemptId}&ticket=${ticket}`,
  );
  await screen.findByText(/^Connected as octocat\./);
});

test("switching to the original workspace reloads the same return without exposing the ticket", async () => {
  const memberships = [acme, design].map((organization) => {
    return { id: `membership-${organization.id}`, organization };
  });
  const clerk = context.mocks.clerk();
  const reload = vi.spyOn(window.location, "reload");
  mockedClerk.setActive.mockImplementation(({ organization }) => {
    expect(organization).toBe(design.id);
    clerk.organization({ activeOrg: design, memberships });
    clerk.stateChanged();
    return Promise.resolve();
  });
  const user = { id: "user_member", fullName: "Member" };
  const requests: string[] = [];
  context.mocks.api(
    connectorOAuthCompletionContract.complete,
    ({ body, request, respond }) => {
      expect(request.credentials).toBe("include");
      expect(body).toStrictEqual({ kind: "return", attemptId, ticket });
      const workspace = request.headers.get("authorization") ?? "";
      requests.push(workspace);
      return workspace === `Bearer ${design.id}`
        ? respond(200, { status: "success", username: "octocat" })
        : respond(400, {
            error: { code: "BAD_REQUEST", message: "Wrong session" },
          });
    },
  );
  const host = "app.okou.ai";
  const path = "/connectors/oauth/return";
  await setupPage({
    context: createTestRuntime(context),
    host,
    path: `${path}#attemptId=${attemptId}&ticket=${ticket}`,
    auth: {
      user,
      session: { token: acme.id },
      organization: { activeOrg: acme, memberships },
    },
  });
  await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
    "href",
    "/",
  );
  click(await findButton("Switch workspace"));
  click(within(await screen.findByRole("menu")).getByText(design.name));
  await waitFor(() => {
    expect(reload).toHaveBeenCalledOnce();
  });
  expect(location.href).toBe(`https://${host}${path}`);
  // Simulate a fresh document with the same tab's session storage.
  cleanup();
  await setupPage({
    context,
    host,
    path,
    auth: {
      user,
      session: { token: design.id },
      organization: { activeOrg: design, memberships },
    },
  });
  await screen.findByText(/^Connected as octocat\./);
  expect(requests).toStrictEqual([`Bearer ${acme.id}`, `Bearer ${design.id}`]);
});

test("an invalid managed Feishu callback cannot reuse another pending return in the same tab", async () => {
  const requests: string[] = [];
  context.mocks.api(
    connectorOAuthCompletionContract.complete,
    ({ body, respond }) => {
      requests.push(body.attemptId);
      return respond(400, {
        error: { code: "BAD_REQUEST", message: "Wrong session" },
      });
    },
  );
  context.mocks.api(
    connectorOAuthCompletionContract.submitReturn,
    ({ respond }) => {
      return respond(400, {
        error: { code: "BAD_REQUEST", message: "Invalid state" },
      });
    },
  );
  await setupPage({
    context: createTestRuntime(context),
    path: `/connectors/oauth/return#attemptId=${attemptId}&ticket=${ticket}`,
  });
  await findButton("Switch account");
  cleanup();
  await setupPage({
    context,
    path: "/connectors/feishu/callback?code=new&state=invalid",
  });
  expect(requests).toStrictEqual([attemptId]);
  await screen.findByText(/Invalid connector callback URL/u);
  await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
    "href",
    "/",
  );
});

function githubAuthorization(): PendingConnectorAuthorization {
  return {
    connector: "GitHub",
    target: { kind: "builtin", connectorSlug: "github" },
    authMethod: "oauth",
    family: "builtin",
    account: { intent: "add" },
    source: "cli",
    scopes: ["read:user"],
  };
}

test("identity verification keeps the action available until a fresh click opens the provider", async () => {
  const first = context.mocks.browser.authWindow();
  context.mocks.browser.open(first);
  context.mocks.api(connectorAccountsContract.inspect, ({ respond }) => {
    return respond(200, {
      results: [],
      pendingAuthorization: githubAuthorization(),
    });
  });
  let required = true;
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required });
  });
  verifySession.mockImplementationOnce(() => {
    required = false;
    return Promise.resolve();
  });
  const url = "https://github.example.test/approval";
  let decisions = 0;
  context.mocks.api(chatActionsContract.decide, ({ respond }) => {
    decisions++;
    return respond(202, { url });
  });
  await setupPage({ context, path: mockAuthorization(context, attemptId) });
  const previous = location.href;
  click(await findEnabledButton("Connect"));
  const open = await findEnabledButton("Open GitHub");
  expect(first.closed).toBeTruthy();
  expect(decisions).toBe(0);
  const popup = context.mocks.browser.authWindow();
  context.mocks.browser.open(popup);
  click(open);
  await waitFor(() => {
    expect(popup.location.href).toBe(url);
  });
  expect(decisions).toBe(1);
  expect(location.href).toBe(previous);
});

test("after switching accounts the preview still requires an explicit click for the reserved account and method", async () => {
  const navigation = context.mocks.browser.locationAssign();
  context.mocks.api(
    connectorAccountsContract.inspect,
    ({ body, request, respond }) => {
      expect(body).toStrictEqual({ selections: [], oauthAttemptId: attemptId });
      const token = request.headers.get("authorization");
      if (token !== `Bearer ${originalToken}`) {
        return respond(200, { results: [] });
      }
      return respond(200, {
        results: [],
        pendingAuthorization: githubAuthorization(),
      });
    },
  );
  const popup = context.mocks.browser.authWindow();
  const opened = context.mocks.browser.open(popup);
  const authorizationUrl = "https://github.example.test/approval";
  context.mocks.api(chatActionsContract.decide, ({ params, body, respond }) => {
    expect(params.actionId).toBe(reviewId);
    expect(body).toStrictEqual({ choice: "open" });
    return respond(202, { url: authorizationUrl });
  });
  await switchBackToOriginalAccount(mockAuthorization(context, attemptId), "");
  await screen.findByText("read:user");
  expect(opened.calls).toStrictEqual([]);
  const previous = location.href;
  click(await findEnabledButton("Connect"));
  await waitFor(() => {
    expect(popup.location.href).toBe(authorizationUrl);
  });
  expect(popup.opener).toBeNull();
  expect(navigation.calls).toStrictEqual([]);
  expect(location.href).toBe(previous);
  await screen.findByText(/GitHub opens in a new window/u);
});

test("a saved callback with an explicit icon retains its published URL", async () => {
  const url = "https://static.vm0.io/test-fixtures/connectors/github.svg";
  const query = new URLSearchParams({
    iconUrl: url,
    iconInvertInDarkMode: "false",
  });
  await setupPage({
    context,
    auth: null,
    host: "app.okou.ai",
    path: `/connectors/github/callback/success?${query}`,
  });
  expect(screen.getByAltText("")).toHaveAttribute("src", url);
});

test("connector-callbacks-007 a completed Mercury connection identifies its banking providers", async () => {
  await setupPage({
    context,
    auth: null,
    host: "app.okou.ai",
    path: "/connectors/mercury/callback/success?username=cargo-finance",
  });
  await screen.findByRole("heading", { name: "Mercury connected" });
  await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
    "href",
    "/",
  );
  const disclosure = await screen.findByRole("region", {
    name: "Mercury banking disclosure",
  });
  await expect(
    findNamedLink("Powered by Mercury", disclosure),
  ).resolves.toHaveAttribute("href", "https://mercury.com");
  expect(disclosure).toHaveTextContent(
    "Mercury is a fintech company, not an FDIC-insured bank. Banking services provided through Choice Financial Group and Column N.A., Members FDIC.",
  );
});

test.each([
  ["code", "wallet-code", "success", "Link connected"],
  ["error", "access_denied", "error", "Couldn’t connect Link"],
] as const)(
  "the Link wallet sends only its own %s callback fields",
  async (key, value, status, heading) => {
    const state = "w".repeat(43);
    const requests: Record<string, string>[] = [];
    context.mocks.api(
      walletCallbackContract.callback,
      ({ request, respond }) => {
        expect(request.headers.get("authorization")).toBe("Bearer test-token");
        requests.push(Object.fromEntries(new URL(request.url).searchParams));
        return status === "success"
          ? respond(200, { status, username: null })
          : respond(200, {
              status,
              message: "Link wallet authorization was not completed",
            });
      },
    );
    await setupPage({
      context,
      host: "app.okou.ai",
      path: `/connectors/link/callback?state=${state}&${key}=${value}&scope=wallet`,
    });
    await screen.findByRole("heading", { name: heading });
    expect(requests).toStrictEqual([
      { state, [key]: value, responseMode: "json" },
    ]);
    expect(location.pathname).toBe(`/connectors/link/callback/${status}`);
    expect(location.search).not.toContain(state);
    expect(location.search).not.toContain(value);
  },
);

test("an incomplete Link return shows the callback error", async () => {
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/connectors/link/callback?code=wallet-code",
  });
  await screen.findByRole("heading", { name: "Couldn’t connect Link" });
  expect(
    screen.getByText(/Invalid connector callback URL/u),
  ).toBeInTheDocument();
  expect(location.pathname).toBe("/connectors/link/callback/error");
});

test("connector-callbacks-005 a refreshed Link receipt identifies the wallet while services are pending", async () => {
  context.mocks.api(connectorCatalogContract.get, ({ never }) => {
    return never();
  });
  context.mocks.api(walletCallbackContract.callback, ({ never }) => {
    return never();
  });
  const page = await startPage({
    context,
    auth: null,
    host: "app.okou.ai",
    path: "/connectors/link/callback/success",
  });
  await page.content;
  await screen.findByRole("heading", { name: "Link connected" });
  await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
    "href",
    "/",
  );
  expect(screen.getByRole("img", { name: "Link" })).toBeInTheDocument();
});

test("connector-callbacks-008 a denied Notion callback replaces the provider query with a recoverable error", async () => {
  context.mocks.api(
    connectorOAuthCompletionContract.submitReturn,
    ({ body, respond }) => {
      expect(body).toStrictEqual({
        target: { kind: "builtin", connectorSlug: "notion" },
        query: { state: "notion-reply", error: "access_denied" },
      });
      return respond(200, { attemptId, ticket });
    },
  );
  context.mocks.api(
    connectorOAuthCompletionContract.complete,
    ({ respond }) => {
      return respond(200, {
        status: "error",
        message: "Connector authorization cancelled",
      });
    },
  );
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/connectors/notion/callback?error=access_denied&state=notion-reply",
  });
  await screen.findByRole("heading", { name: "Couldn’t connect Notion" });
  expect(
    screen.getByText("Connector authorization cancelled"),
  ).toBeInTheDocument();
  await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
    "href",
    "/",
  );
  await expect(findNamedLink("Reconnect")).resolves.toHaveAttribute(
    "href",
    "/connectors?keywords=notion",
  );
  const result = new URL(window.location.href);
  expect(result.pathname).toBe("/connectors/notion/callback/error");
  expect(result.searchParams.has("error")).toBeFalsy();
  expect(result.searchParams.has("state")).toBeFalsy();
});

test("connector-callbacks-002 GitHub publishes its account only after authenticated completion", async () => {
  stageGitHub();
  context.mocks.api(
    connectorOAuthCompletionContract.complete,
    ({ body, respond }) => {
      expect(body).toStrictEqual({ kind: "return", attemptId, ticket });
      return respond(200, { status: "success", username: "octocat" });
    },
  );
  await setupPage({
    context,
    path: "/connectors/github/callback?state=review&code=port-code",
    host: "app.okou.ai",
  });
  await screen.findByRole("heading", { name: "GitHub connected" });
  expect(screen.getByText(/^Connected as octocat\./)).toBeInTheDocument();
  expect(screen.getByAltText("")).toHaveAttribute(
    "src",
    "https://api.okou.ai/api/connector-catalog/github/icon",
  );
  expect(location.pathname).toBe("/connectors/github/callback/success");
  const query = new URLSearchParams(location.search);
  expect(query.has("code")).toBeFalsy();
  expect(query.has("state")).toBeFalsy();
});

test("a cancelled browser confirmation returns to the initiating iOS app", async () => {
  const destination = `ai.okou.ios://connector-authorization/${attemptId}`;
  const navigation = context.mocks.browser.locationAssign();
  stageBrowserReturn();
  context.mocks.api(
    connectorOAuthCompletionContract.complete,
    ({ respond }) => {
      return respond(200, {
        status: "error",
        message: "Connector authorization cancelled",
        nativeAppReturn: {
          platform: "ios",
          attemptId,
          httpsHost: "app.okou.ai",
        },
      });
    },
  );
  await setupPage({
    context,
    path: "/connectors/strava/callback?error=access_denied&state=native-denied",
  });
  await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
    "href",
    destination,
  );
  expect(
    screen.getByText(
      /Connector authorization cancelled.*Return to Okou to try again/u,
    ),
  ).toBeInTheDocument();
  expect(location.pathname).toBe("/connectors/strava/callback/error");
  await waitFor(() => {
    expect(navigation.calls).toStrictEqual([destination]);
  });
});

test("a Google Search Console browser confirmation returns the saved attempt to iOS", async () => {
  const host = "app.okou.ai";
  const destination = "ai.okou.ios://connector-authorization/" + attemptId;
  const navigation = context.mocks.browser.locationAssign();
  const grant = context.mocks.deferred<void>();
  context.mocks.api(
    connectorOAuthCompletionContract.submitReturn,
    async ({ body, respond }) => {
      await grant.promise;
      expect(body.query).toStrictEqual({
        code: "console-grant",
        state: "browser-state",
        scope: "read",
      });
      return respond(200, { attemptId, ticket });
    },
  );
  context.mocks.api(
    connectorOAuthCompletionContract.complete,
    ({ respond }) => {
      return respond(200, {
        status: "success",
        username: null,
        nativeAppReturn: { platform: "ios", attemptId, httpsHost: host },
      });
    },
  );
  const page = await startPage({
    context,
    host,
    path: "/connectors/google-search-console/callback?code=console-grant&state=browser-state&scope=read",
  });
  await page.content;
  const image = screen.getByAltText("");
  expect(image).toHaveAttribute(
    "src",
    "https://api.okou.ai/api/connector-catalog/google-search-console/icon",
  );
  expect(image).toHaveAttribute("loading", "eager");
  expect(image).toHaveAttribute("referrerpolicy", "no-referrer");
  grant.resolve();
  await page.ready;
  const link = await findNamedLink("Return to Okou");
  expect(link).toHaveAttribute("href", destination);
  expect(
    screen.getByText("Your account has been connected. Returning to Okou…"),
  ).toBeInTheDocument();
  const saved = new URL(window.location.href);
  expect(saved.searchParams.get("nativeAppAttemptId")).toBe(attemptId);
  expect(saved.searchParams.get("nativeAppHttpsHost")).toBe(host);
  expect(saved.searchParams.has("code")).toBeFalsy();
  expect(saved.searchParams.has("state")).toBeFalsy();
  await waitFor(() => {
    expect(navigation.calls).toStrictEqual([destination]);
  });
});

test.each([
  [null, "error"],
  ["staging-app.omby.ai", "error"],
  ["app.okou.ai", "success"],
] as const)(
  "A saved Strava result reopens iOS over %s with status %s",
  async (host, status) => {
    const attempt = "b9a238d5-0fb4-43ec-9cd2-d8d5547911a9";
    const destination = "ai.okou.ios://connector-authorization/" + attempt;
    const navigation = context.mocks.browser.locationAssign();
    await setupPage({
      context,
      auth: null,
      path:
        `/connectors/strava/callback/${status}?message=Access+denied&nativeAppAttemptId=` +
        attempt +
        (host ? "&nativeAppHttpsHost=" + host : ""),
    });
    expect(screen.getByAltText("")).toHaveAttribute(
      "src",
      expect.stringContaining("/api/connector-catalog/strava/icon"),
    );
    const link = await findNamedLink("Return to Okou");
    expect(link).toHaveAttribute("href", destination);
    expect(
      screen.getByRole("heading", {
        name:
          status === "error" ? "Couldn’t connect Strava" : "Strava connected",
      }),
    ).toBeInTheDocument();
    await waitFor(() => {
      expect(navigation.calls).toStrictEqual([destination]);
    });
  },
);

test.each([
  ["android", false, "app.okou.ai"],
  ["android", true, "app.okou.ai"],
  ["ios", false, "staging-app.omby.ai"],
  ["ios", true, "app.okou.ai"],
] as const)(
  "returns the ticket to %s without completing in the browser (signed in = %s, host = %s)",
  async (platform, signedIn, host) => {
    const navigation = context.mocks.browser.locationAssign();
    context.mocks.api(
      connectorOAuthCompletionContract.submitReturn,
      ({ body, respond }) => {
        expect(body).toStrictEqual({
          target: { kind: "builtin", connectorSlug: "github" },
          query: { code: "mobile-grant", state: "mobile-state" },
        });
        return respond(200, {
          attemptId,
          ticket,
          nativeAppReturn: { platform, attemptId, httpsHost: host },
        });
      },
    );
    await setupPage({
      context,
      auth: signedIn ? undefined : null,
      host,
      path: "/connectors/github/callback?code=mobile-grant&state=mobile-state",
    });
    const destination = `https://${host}/native/connector-authorization?attemptId=${attemptId}${platform === "android" ? "&platform=android" : ""}#ticket=${ticket}`;
    await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
      "href",
      destination,
    );
    expect(navigation.calls).toStrictEqual([destination]);
    expect(location.href).toBe(`https://${host}/connectors/oauth/return`);
    expect(
      screen.getByText("Open the app where you started to finish connecting."),
    ).toBeInTheDocument();
  },
);

test("a saved Android callback result reopens Android via nativeAppPlatform", async () => {
  const attempt = "b9a238d5-0fb4-43ec-9cd2-d8d5547911a9";
  const destination = `ai.okou.android://connector-authorization/${attempt}`;
  const navigation = context.mocks.browser.locationAssign();
  await setupPage({
    context,
    auth: null,
    path: `/connectors/strava/callback/error?message=Access+denied&nativeAppPlatform=android&nativeAppAttemptId=${attempt}&nativeAppHttpsHost=app.okou.ai`,
  });
  await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
    "href",
    destination,
  );
  await waitFor(() => {
    expect(navigation.calls).toStrictEqual([destination]);
  });
});

test("connector-oauth-receipts-001 closing the pending Stripe authorization returns to a usable connection action", async () => {
  const telemetry = context.mocks.sentry();
  initSentry();
  mockPublicConnectorStatus(context, [
    catalogConnector({
      slug: "stripe",
      label: "Stripe",
      method: browserAuthMethod(),
    }),
  ]);
  const popup = context.mocks.browser.authWindow();
  Object.defineProperty(popup, "location", { value: { href: "about:blank" } });
  context.mocks.browser.open(popup);
  const attempt = crypto.randomUUID();
  const authorizationUrl = "https://stripe.example.test/approval";
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ body, request, respond }) => {
      expect(request.credentials).toBe("include");
      expect(body.completion).toStrictEqual({ mode: "web" });
      return respond(200, { authorizationUrl, oauthAttemptId: attempt });
    },
  );
  const finalLookup = context.mocks.deferred<void>();
  context.mocks.api(
    connectorAccountsContract.oauthCompletion,
    ({ params, query, respond }) => {
      if (
        params.attemptId === attempt &&
        query.kind === "builtin" &&
        query.connectorSlug === "stripe"
      ) {
        finalLookup.resolve();
      }
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Receipt not available yet" },
      });
    },
  );
  await setupPage({ context, path: "/connectors" });
  click(await findButton("Connect Stripe"));

  await waitFor(() => {
    expect(popup.location.href).toBe(authorizationUrl);
  });
  expect(queryButton("Connect Stripe")).toBeDisabled();
  popup.close();
  await finalLookup.promise;
  await expect(
    findEnabledButton("Connect Stripe"),
  ).resolves.toBeInTheDocument();
  expect(
    telemetry.reports.filter((item) => {
      return item.type === "exception";
    }),
  ).toStrictEqual([]);
});

test("connector-redirect-pages-001 identifies Mercury and its partner banks to signed-out visitors", async () => {
  await setupPage({
    context,
    auth: null,
    path: "/connectors/mercury/redirecting?label=Mercury",
  });
  await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
    "href",
    "/",
  );
  const disclosure = await screen.findByRole("region", {
    name: "Mercury banking disclosure",
  });
  expect(disclosure).toHaveTextContent(
    "Mercury is a fintech company, not an FDIC-insured bank. Banking services provided through Choice Financial Group and Column N.A., Members FDIC.",
  );
  const provider = within(disclosure).getByText("Powered by Mercury", {
    selector: "a[href]",
  });
  expect(provider).toHaveAttribute("href", "https://mercury.com");
  expect(
    screen.getByRole("heading", { name: "Redirecting to Mercury…" }),
  ).toBeInTheDocument();
});

test("Delegated reconnect names the exact account and reviews changed scopes before confirmation", async () => {
  const target = { kind: "builtin", connectorSlug: "github" } as const;
  const personal = connectorAccountFixture(target, {
    displayName: "Personal",
    isDefault: false,
    scopeMismatch: true,
  });
  const navigation = context.mocks.browser.locationAssign();
  context.mocks.api(connectorAccountsContract.inspect, ({ respond }) => {
    return respond(200, {
      results: [],
      pendingAuthorization: {
        connector: "GitHub",
        target,
        authMethod: "oauth",
        family: "builtin",
        account: { intent: "reconnect", connectionId: personal.id },
        source: "cli",
        scopes: ["read:org"],
      },
    });
  });
  context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
    return respond(200, personal);
  });
  context.mocks.api(connectorAccountsContract.scopeDiff, ({ respond }) => {
    return respond(200, {
      currentScopes: ["read:org"],
      storedScopes: ["repo"],
      addedScopes: ["read:org"],
      removedScopes: ["repo"],
    });
  });
  await setupPage({
    context,
    path: mockAuthorization(context, attemptId),
  });
  await screen.findByText("Personal");
  expect(screen.getByText("repo")).toBeInTheDocument();
  expect(screen.getByText("New permissions")).toBeInTheDocument();
  expect(screen.queryByText(personal.id)).toBeNull();
  await findEnabledButton("Reconnect");
  expect(navigation.calls).toStrictEqual([]);
});

test.each([
  ["builtin", null, null],
  ["custom", null, null],
  ["builtin", "expired", "Connection session expired. Start again to retry."],
  ["builtin", "failed", "Failed to open authorization window"],
] as const)(
  "Desktop %s authorization ending with %s offers a fresh connection and a return to the source chat",
  async (family, result, message) => {
    const open = vi
      .fn<(id: string, url: string) => Promise<string | null>>()
      .mockResolvedValueOnce(result);
    desktop(undefined, undefined, {
      open,
      cancel: vi.fn<(id: string) => void>(),
    });
    const custom = family === "custom";
    const connector = custom ? "Acme API" : "Google Sheets";
    context.mocks.api(connectorAccountsContract.inspect, ({ respond }) => {
      return respond(200, {
        results: [],
        pendingAuthorization: {
          connector,
          target: custom
            ? {
                kind: "custom",
                customConnectorId: "d0000000-0000-4000-a000-000000000d04",
              }
            : { kind: "builtin", connectorSlug: "google-sheets" },
          authMethod: "oauth",
          family,
          account: { intent: "add" },
          source: "cli",
          scopes: custom ? [] : ["spreadsheets"],
        },
      });
    });
    context.mocks.api(
      chatActionsContract.decide,
      ({ params, body, respond }) => {
        expect(params.actionId).toBe(reviewId);
        expect(body).toStrictEqual({ choice: "open" });
        return respond(202, { url: "https://example.test/approval" });
      },
    );
    await setupPage({
      context,
      path: mockReview(
        context,
        { actionType: "connector.authorize", arguments: { attemptId } },
        reviewId,
        { threadId: RUN_THREAD_ID },
      ),
    });
    await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
      "href",
      RUN_PATH,
    );
    click(await findEnabledButton("Connect"));
    await screen.findByRole("heading", {
      name:
        message === null
          ? "Connection request cancelled"
          : `Couldn’t connect ${connector}`,
    });
    const description =
      message === null
        ? screen.getByText(connector)
        : screen.getByRole("alert");
    expect(description).toHaveTextContent(message ?? connector);
    const retry = await findNamedLink("Reconnect");
    expect(retry).toHaveAttribute("target", "_blank");
    expect(retry).toHaveAttribute("rel", "noopener noreferrer");
    expect(retry).toHaveAttribute(
      "href",
      custom
        ? "/connectors?scope=custom"
        : "/connectors?keywords=google-sheets",
    );
    await expect(findNamedLink("Return to Okou")).resolves.toHaveAttribute(
      "href",
      RUN_PATH,
    );
  },
);
