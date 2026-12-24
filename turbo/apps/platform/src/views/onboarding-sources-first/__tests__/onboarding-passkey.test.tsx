import { ClerkWebAuthnError } from "@clerk/shared/error";
import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";
import {
  findAction,
  getAction,
} from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";

const context = testContext();
type CreatePasskey = () => Promise<{ id: string }>;
const setup = "Set up a passkey";
const ready = "Let’s start your first task";

async function openCapabilities({
  admin = false,
  enabled = true,
  policyError = false,
  stall = false,
  existing = false,
  supported = true,
  webAuthn = true,
  createPasskey = () => {
    return Promise.resolve({ id: "new-key" });
  },
} = {}) {
  context.mocks.data.onboardingStatus({
    isAdmin: admin,
    hasOrg: true,
    needsOnboarding: true,
    onboardingComplete: false,
  });
  const stalled = stall ? context.mocks.deferred<AbortSignal>() : undefined;
  context.mocks.api(
    orgContract.reverification,
    ({ request, never, respond }) => {
      if (stalled) {
        stalled.resolve(request.signal);
        return never();
      }
      if (policyError) {
        return respond(403, {
          error: { code: "FORBIDDEN", message: "Policy unavailable" },
        });
      }
      return respond(200, { enabled, required: false });
    },
  );
  // Happy DOM reports automation, which Clerk treats as unsupported.
  vi.spyOn(navigator, "webdriver", "get").mockReturnValue(false);
  vi.stubGlobal(
    "PublicKeyCredential",
    webAuthn
      ? class {
          static isUserVerifyingPlatformAuthenticatorAvailable() {
            return Promise.resolve(supported);
          }
        }
      : undefined,
  );
  await setupPage({
    context,
    path: "/onboarding/capabilities",
    auth: {
      user: {
        id: "new-member",
        fullName: "New Member",
        passkeys: existing ? [{ id: "existing-key" }] : [],
        createPasskey,
      },
    },
  });
  return stalled?.promise;
}

async function openPasskeyOffer(createPasskey?: CreatePasskey) {
  await openCapabilities({ createPasskey });
  await screen.findAllByLabelText("Step 5 of 7");
  click(getAction("button", "Continue"));
}

test("continuing to the first task cancels a stalled optional policy check", async () => {
  const policy = await openCapabilities({ stall: true });
  click(await findAction("button", "Continue"));
  await expect(
    screen.findByRole("heading", { name: ready }),
  ).resolves.toBeInTheDocument();
  expect(policy?.aborted).toBeTruthy();
});

test.each([
  ["verification is off", { enabled: false }],
  ["the policy is unavailable", { policyError: true }],
  ["the browser lacks WebAuthn", { webAuthn: false }],
  ["the member already has a passkey", { existing: true }],
  ["the device has no platform authenticator", { supported: false }],
  ["the user is an administrator", { admin: true }],
] as const)(
  "goes directly to the first task when %s",
  async (_name, options) => {
    await openCapabilities(options);
    click(await findAction("button", "Continue"));
    await expect(
      screen.findByRole("heading", { name: ready }),
    ).resolves.toBeInTheDocument();
  },
);

test("a newly verified member can go back or skip without opening Clerk", async () => {
  const createPasskey = vi.fn<CreatePasskey>(() => {
    return Promise.resolve({ id: "passkey" });
  });
  await openPasskeyOffer(createPasskey);
  await screen.findByRole("heading", { name: "Verify with a passkey" });
  expect(
    screen.getByText(/^Your admin requires you to verify your identity/u),
  ).toBeInTheDocument();
  expect(screen.getAllByLabelText("Step 6 of 7").length).toBeGreaterThan(0);
  click(getAction("button", "Back"));
  click(await findAction("button", "Continue"));
  click(await findAction("button", "Maybe later"));
  await screen.findByRole("heading", { name: ready });
  expect(screen.getAllByLabelText("Step 7 of 7").length).toBeGreaterThan(0);
  click(getAction("button", "Back"));
  await waitFor(() => {
    expect(getAction("button", "Continue")).toBeEnabled();
  });
  click(getAction("button", "Continue"));
  await screen.findByRole("heading", { name: ready });
  expect(createPasskey).not.toHaveBeenCalled();
});

test("on a phone the administrator's verification policy still leaves passkey setup optional", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query === "(width < 640px)";
  });
  await openPasskeyOffer();
  await screen.findByText(
    /^Your admin requires verification for sensitive actions/u,
  );
  expect(getAction("button", setup)).toBeEnabled();
  click(getAction("button", "Maybe later"));
  await screen.findByRole("heading", { name: "Start your first task" });
});

test("Clerk starts on a member click and only confirmed setup advances to the first task", async () => {
  const native = createDeferredPromise<{ id: string }>(context.signal);
  const createPasskey = vi.fn<CreatePasskey>(() => {
    return native.promise;
  });
  await openPasskeyOffer(createPasskey);
  const action = await findAction("button", setup);
  expect(createPasskey).not.toHaveBeenCalled();
  click(action);
  await waitFor(() => {
    expect(createPasskey).toHaveBeenCalledOnce();
  });
  expect(getAction("button", "Maybe later")).toBeDisabled();
  expect(
    screen.queryByRole("heading", { name: "Passkey added" }),
  ).not.toBeInTheDocument();
  native.resolve({ id: "registered" });
  await waitFor(() => {
    expect(screen.getByRole("status")).toHaveTextContent("Passkey added");
    expect(
      screen.getByRole("heading", { name: "Passkey added" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("heading", { name: "Verify with a passkey" }),
    ).not.toBeInTheDocument();
  });
  await screen.findByRole("heading", { name: ready });
});

test("dismissing the native prompt allows retry and a failed retry still allows skipping", async () => {
  const createPasskey = vi
    .fn<CreatePasskey>()
    .mockRejectedValueOnce(
      new ClerkWebAuthnError("Cancelled", {
        code: "passkey_registration_cancelled",
      }),
    )
    .mockRejectedValueOnce(
      new ClerkWebAuthnError("Failed", { code: "passkey_registration_failed" }),
    );
  await openPasskeyOffer(createPasskey);
  click(await findAction("button", setup));
  await waitFor(() => {
    expect(createPasskey).toHaveBeenCalledOnce();
    expect(getAction("button", "Maybe later")).toBeEnabled();
  });
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  click(getAction("button", setup));
  await screen.findByRole("alert");
  click(getAction("button", "Maybe later"));
  await screen.findByRole("heading", { name: ready });
});

test("an onboarded member cannot reopen the setup step by visiting capabilities", async () => {
  context.mocks.data.onboardingStatus({
    isAdmin: false,
    needsOnboarding: false,
    onboardingComplete: true,
  });
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    return respond(200, { enabled: true, required: true });
  });
  await setupPage({
    context,
    path: "/onboarding/capabilities",
  });
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname).toBe("/");
});
