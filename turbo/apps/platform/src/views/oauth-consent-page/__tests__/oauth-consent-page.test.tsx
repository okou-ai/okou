import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { ClerkRuntimeError } from "@clerk/shared/error";
import { createDeferredPromise } from "../../../signals/utils.ts";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { verifySession } from "../../../test/mocks/clerk-react.ts";
import { cleanup, screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
  startPage,
} from "../../../__tests__/page-helper.ts";
import { findAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import { mockOnboardingDraft } from "../../../__tests__/mock-onboarding-draft.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();
function consentPath(overrides: Record<string, string> = {}) {
  return `/oauth-consent?${new URLSearchParams({
    client_id: "oauth-client-7f3a",
    redirect_uri: "https://partner.example.test/callback",
    response_type: "code",
    scope: "openid profile",
    state: "partner-state-91",
    code_challenge: "y3Q2b0R8fH9xV1sZpL6mN4cT7wE5aK2jU8gB0iD3oFq",
    code_challenge_method: "S256",
    ...overrides,
  })}`;
}
const CONSENT_PATH = consentPath();

test("app.vm7.ai renders the app-hosted OAuth consent request", async () => {
  await setupPage({ context, path: CONSENT_PATH, host: "app.vm7.ai" });

  const consent = await screen.findByTestId("clerk-oauth-consent");
  expect(consent).toHaveAttribute("data-client-id", "oauth-client-7f3a");
  expect(consent).toHaveAttribute("data-clerk-theme", "simple");
  expect(consent).toHaveAttribute("data-clerk-logo-link-url", "/");
  expect(consent).toHaveAttribute(
    "data-clerk-primary-color",
    "hsl(var(--primary))",
  );
  expect(consent).toHaveAttribute(
    "data-clerk-primary-foreground",
    "hsl(var(--primary-foreground))",
  );
  expect(screen.getByTestId("app-auth-layout")).toContainElement(consent);
  expect(screen.getByTestId("app-auth-background")).toBeInTheDocument();
  expect(
    queryAllByRoleFast("button").find((button) => {
      return button.getAttribute("aria-label") === "Toggle theme";
    }),
  ).toBeDefined();
  expect(window.location.href).toBe(`https://app.vm7.ai${CONSENT_PATH}`);
});

test("A signed-out consent request returns through app sign-in", async () => {
  const navigation = context.mocks.browser.locationAssign();

  await startPage({
    context,
    path: CONSENT_PATH,
    host: "app.vm7.ai",
    auth: null,
  });

  const destination = await waitFor(() => {
    const assigned = navigation.calls.at(-1);
    expect(assigned).toBeDefined();
    return new URL(assigned as string);
  });
  expect(`${destination.origin}${destination.pathname}`).toBe(
    "https://app.vm7.ai/sign-in",
  );
  expect(
    new URLSearchParams(destination.hash.split("?")[1]).get("redirect_url"),
  ).toBe(`https://app.vm7.ai${CONSENT_PATH}`);
  expect(screen.queryByTestId("clerk-oauth-consent")).not.toBeInTheDocument();
});

test("a server rejection keeps hosted consent closed", async () => {
  context.mocks.api(orgContract.verifyConsent, ({ respond }) => {
    return respond(403, {
      error: {
        code: "REVERIFICATION_REQUIRED",
        message: "Verify your identity to continue",
      },
    });
  });
  await setupPage({ context, path: CONSENT_PATH, host: "app.vm7.ai" });
  await expect(screen.findByRole("alert")).resolves.toBeInTheDocument();
  expect(screen.queryByTestId("clerk-oauth-consent")).not.toBeInTheDocument();
});

test("cancelled verification keeps third-party consent closed", async () => {
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  verifySession.mockRejectedValueOnce(
    new ClerkRuntimeError("User cancelled attempted verification", {
      code: "reverification_cancelled",
    }),
  );
  await setupPage({ context, path: CONSENT_PATH, host: "app.vm7.ai" });
  await expect(screen.findByRole("alert")).resolves.toBeInTheDocument();
  expect(screen.queryByTestId("clerk-oauth-consent")).not.toBeInTheDocument();
});

test("a direct visit waits for verification in the mounted auth shell before showing consent", async () => {
  const challenge = createDeferredPromise<void>(context.signal);
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  verifySession.mockReturnValueOnce(challenge.promise);
  const page = await startPage({
    context,
    path: CONSENT_PATH,
    host: "app.vm7.ai",
  });
  await waitFor(() => {
    expect(verifySession).toHaveBeenCalledWith();
    expect(screen.getByTestId("app-auth-layout")).toBeInTheDocument();
  });
  expect(screen.queryByTestId("clerk-oauth-consent")).not.toBeInTheDocument();
  challenge.resolve();
  await page.ready;
  const consent = await screen.findByTestId("clerk-oauth-consent");
  expect(consent).toHaveAttribute("data-client-id", "oauth-client-7f3a");
  expect(window.location.href).toBe(`https://app.vm7.ai${CONSENT_PATH}`);
});

test("leaving the consent request aborts the verification and never opens hosted consent", async () => {
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(orgContract.verifyConsent, async ({ request, respond }) => {
    started.resolve(request.signal);
    await release.promise;
    return respond(200, { ok: true });
  });
  await startPage({ context, path: CONSENT_PATH, host: "app.vm7.ai" });
  const signal = await started.promise;
  try {
    expect(signal.aborted).toBeFalsy();
    expect(screen.queryByTestId("clerk-oauth-consent")).not.toBeInTheDocument();
    window.history.pushState(null, "", "/");
    window.dispatchEvent(new PopStateEvent("popstate"));
    await waitFor(() => {
      expect(signal.aborted).toBeTruthy();
      expect(screen.queryByTestId("app-oauth-consent")).toBeNull();
    });
  } finally {
    release.resolve();
  }
  expect(screen.queryByTestId("clerk-oauth-consent")).not.toBeInTheDocument();
});

const mcpPath = consentPath({
  prompt: "consent",
  resource: "https://api.okou.ai/mcp",
});

test("a new MCP user finishes developer setup before reviewing the original authorization", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  const saved = mockOnboardingDraft(context);
  await setupPage({ context, host: "app.okou.ai", path: mcpPath });
  click(await screen.findByText("Okou credits"));
  expect(location.search).not.toContain("partner-state-91");
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Connect your computer" });
  await waitFor(() => {
    expect(saved()?.step).toBe("ready");
  });
  const path = location.pathname + location.search;
  cleanup();
  await setupPage({
    context: createTestRuntime(context),
    host: "app.okou.ai",
    path,
  });
  await screen.findByRole("heading", { name: "Connect your computer" });
  click(await findAction("button", "Continue"));
  const consent = await screen.findByTestId("clerk-oauth-consent");
  expect(consent).toHaveAttribute("data-client-id", "oauth-client-7f3a");
  expect(location.pathname + location.search).toBe(mcpPath);
});

test.each([
  ["short MCP URL", consentPath({ resource: "https://okou.ai/mcp" })],
  [
    "MCP scopes without a resource",
    consentPath({ scope: "openid okou:chat:read okou:connector:request" }),
  ],
])("a new user starts developer setup with %s", async (_, path) => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  await setupPage({ context, host: "app.okou.ai", path });
  await expect(
    screen.findByRole("heading", {
      name: "How would you like to start with Okou?",
    }),
  ).resolves.toBeInTheDocument();
});

test.each([
  ["a returning MCP user", mcpPath, false, true],
  ["a new user with developer setup disabled", mcpPath, true, false],
  ["a new user authorizing a different app", CONSENT_PATH, true, true],
  [
    "a user requesting a different resource",
    consentPath({
      resource: "https://partner.example.test/mcp",
      scope: "openid okou:chat:read okou:connector:request",
    }),
    true,
    true,
  ],
] as const)(
  "%s goes straight to consent",
  async (_, path, needsOnboarding, enabled) => {
    context.mocks.data.onboardingStatus({
      needsOnboarding,
      onboardingComplete: !needsOnboarding,
    });
    await setupPage({
      context,
      host: "app.okou.ai",
      path,
      featureSwitches: { [FeatureSwitchKey.DeveloperOnboarding]: enabled },
    });
    await expect(
      screen.findByTestId("clerk-oauth-consent"),
    ).resolves.toBeInTheDocument();
    expect(location.pathname + location.search).toBe(path);
  },
);
