import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES } from "@okouai/api-contracts/validators/antigravity-device-auth";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";

import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import {
  antigravityAccount,
  providerGroup,
} from "./personal-account-settings-fixtures.ts";
import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";
import { composerModelTrigger } from "./chat-composer-test-helpers.ts";

const context = testContext();
const browserUrl =
  "https://accounts.google.com/o/oauth2/v2/auth?client_id=agy&state=state-1";
const redirect =
  "http://localhost:51121/oauth-callback?state=state-1&code=4/0AeaYSHB-code";

function serveSignIn() {
  const calls = {
    start: [] as { mode?: string; modelProviderId?: string }[],
    complete: [] as string[],
    cancel: 0,
  };
  let connected = false;
  context.mocks.api(
    antigravityDeviceAuthContract.start,
    ({ body, respond }) => {
      calls.start.push(body);
      return respond(200, {
        sessionToken: `session-${calls.start.length}`,
        type: "antigravity",
        status: "pending",
        browserUrl,
        expiresIn: 900,
      });
    },
  );
  context.mocks.api(
    antigravityDeviceAuthContract.complete,
    ({ body, respond }) => {
      calls.complete.push(body.authorizationCode);
      if (body.authorizationCode !== redirect) {
        return respond(400, {
          error: {
            message: "The pasted address belongs to another sign-in",
            code: "BAD_REQUEST",
          },
        });
      }
      connected = true;
      return respond(200, {
        status: "complete",
        created: true,
        provider: antigravityAccount(),
      });
    },
  );
  context.mocks.api(antigravityDeviceAuthContract.cancel, ({ respond }) => {
    calls.cancel += 1;
    return respond(200, { status: "cancelled" });
  });
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(200, {
      modelProviders: connected ? [antigravityAccount()] : [],
    });
  });
  return calls;
}

async function openModels(
  featureSwitches?: Partial<Record<FeatureSwitchKey, boolean>>,
) {
  await setupPage({
    context,
    path: "/?settings=model",
    featureSwitches,
  });
}

test("connects a Google AI account by pasting the redirect address", async () => {
  const calls = serveSignIn();
  await openModels();
  const group = await providerGroup("Google AI");
  await group.findByText("No accounts connected.");
  click(group.button("Connect account"));

  const dialog = await screen.findByRole("dialog", {
    name: "Connect your Gemini plan",
  });
  const signIn = await findAction("link", "Continue with Google", dialog);
  expect(
    within(dialog).getByText("agy login --no-browser"),
  ).toBeInTheDocument();
  expect(
    within(dialog).getByText("signin to okou cloud sandbox"),
  ).toBeInTheDocument();
  expect(signIn).toHaveAttribute("href", browserUrl);
  expect(signIn).toHaveAttribute("rel", "noopener noreferrer");
  expect(calls.start).toStrictEqual([{ mode: "add" }]);

  expect(within(dialog).queryByRole("textbox")).toBeNull();
  expect(signIn).toHaveAttribute("target", "_blank");
  click(within(dialog).getByText("How do I copy the URL?"));
  expect(
    within(dialog).getByText("This site can’t be reached"),
  ).toBeInTheDocument();
  signIn.addEventListener(
    "click",
    (event) => {
      event.preventDefault();
    },
    { once: true },
  );
  click(signIn);
  const address = within(dialog).getByRole("textbox", {
    name: "Address from your browser",
  });
  expect(getAction("link", "Open again", dialog)).toHaveAttribute(
    "href",
    browserUrl,
  );
  await fill(address, browserUrl);
  click(getAction("button", "Connect Gemini", dialog));
  await within(dialog).findByText(
    /Copy the full localhost URL after approving/,
  );
  await fill(address, redirect.replace("state-1", "other"));
  click(getAction("button", "Connect Gemini", dialog));
  await within(dialog).findByText(/This URL belongs to another sign-in/);
  expect(calls.complete).toStrictEqual([]);

  await fill(address, redirect + "&retry=1");
  click(getAction("button", "Connect Gemini", dialog));
  await within(dialog).findByText(
    "The pasted address belongs to another sign-in",
  );

  await fill(address, redirect);
  click(getAction("button", "Connect Gemini", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  const connected = await providerGroup("Google AI");
  await connected.findByText("pilot@gmail.com");
  expect(connected.queryByText("Connect account")).toBeNull();
  expect(calls.cancel).toBe(0);
});

async function startPaste() {
  const calls = serveSignIn();
  await openModels();
  const group = await providerGroup("Google AI");
  click(group.button("Connect account"));
  const dialog = await screen.findByRole("dialog", {
    name: "Connect your Gemini plan",
  });
  click(await findAction("button", "Already copied it? Paste it here", dialog));
  return {
    calls,
    dialog,
    paste: getAction("button", "Paste and connect Gemini", dialog),
  };
}

test("reads the clipboard only on request and submits the matching callback once", async () => {
  const read = vi
    .spyOn(navigator.clipboard, "readText")
    .mockResolvedValueOnce(redirect);
  const { calls, dialog, paste } = await startPaste();
  expect(read).not.toHaveBeenCalled();
  click(paste);
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(read).toHaveBeenCalledTimes(1);
  expect(calls.complete).toStrictEqual([redirect]);
});

test("keeps unrelated clipboard contents out of the field and API", async () => {
  vi.spyOn(navigator.clipboard, "readText").mockResolvedValueOnce(
    "unrelated clipboard text",
  );
  const { calls, dialog, paste } = await startPaste();
  click(paste);
  await within(dialog).findByText(
    /Copy the full localhost URL after approving/,
  );
  expect(within(dialog).getByRole("textbox")).toHaveValue("");
  expect(calls.complete).toStrictEqual([]);
});

test("lets the member paste manually after clipboard access is denied", async () => {
  vi.spyOn(navigator.clipboard, "readText").mockRejectedValueOnce(
    new DOMException("Denied", "NotAllowedError"),
  );
  const { calls, dialog, paste } = await startPaste();
  click(paste);
  await within(dialog).findByText(/Clipboard access is blocked/);
  expect(getAction("button", "Connect Gemini", dialog)).toBeDisabled();
  await fill(within(dialog).getByRole("textbox"), redirect);
  click(getAction("button", "Connect Gemini", dialog));
  await waitFor(() => {
    expect(calls.complete).toStrictEqual([redirect]);
  });
});

test("closing the dialog ignores an outstanding clipboard read", async () => {
  const read = context.mocks.deferred<string>();
  vi.spyOn(navigator.clipboard, "readText").mockReturnValueOnce(read.promise);
  const { calls, dialog, paste } = await startPaste();
  click(paste);
  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    expect(calls.cancel).toBe(1);
  });
  read.resolve(redirect);
  await read.promise;
  expect(calls.complete).toStrictEqual([]);
});

test("with the Builder onboarding switch on, one screen connects a Google AI account", async () => {
  const calls = serveSignIn();
  await openModels({ [FeatureSwitchKey.DeveloperTaskOnboarding]: true });
  const group = await providerGroup("Google AI");
  await group.findByText("No accounts connected.");
  click(group.button("Connect account"));

  const dialog = await screen.findByRole("dialog", {
    name: "Connect your Gemini plan",
  });
  const signIn = await findAction("link", "Open Google approval page", dialog);
  expect(
    within(dialog).getByText("agy login --no-browser"),
  ).toBeInTheDocument();
  expect(
    within(dialog).getByText("signin to okou cloud sandbox"),
  ).toBeInTheDocument();
  expect(signIn).toHaveAttribute("href", browserUrl);
  expect(signIn).toHaveAttribute("rel", "noopener noreferrer");
  expect(calls.start).toStrictEqual([{ mode: "add" }]);

  expect(signIn).toHaveAttribute("target", "_blank");
  const address = within(dialog).getByRole("textbox", {
    name: "Page address",
  });
  expect(address).toHaveAccessibleDescription(
    /Use your Google AI Pro or Ultra account/,
  );
  click(getAction("button", "Connect", dialog));
  await within(dialog).findByText(/That isn’t the full address/);
  await fill(address, browserUrl);
  click(getAction("button", "Connect", dialog));
  await within(dialog).findByText(/That isn’t the full address/);
  await fill(address, redirect.replace("state-1", "other"));
  click(getAction("button", "Connect", dialog));
  await within(dialog).findByText(/This URL belongs to another sign-in/);
  expect(calls.complete).toStrictEqual([]);

  await fill(address, redirect + "&retry=1");
  click(getAction("button", "Connect", dialog));
  await within(dialog).findByText(
    "The pasted address belongs to another sign-in",
  );

  await fill(address, redirect);
  click(getAction("button", "Connect", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  const connected = await providerGroup("Google AI");
  await connected.findByText("pilot@gmail.com");
  expect(connected.queryByText("Connect account")).toBeNull();
  expect(calls.cancel).toBe(0);
});

test("closing before submitting the Google redirect keeps retry available with the account list offline", async () => {
  const calls = serveSignIn();
  await openModels();
  const group = await providerGroup("Google AI");
  click(group.button("Connect account"));
  const dialog = await screen.findByRole("dialog", {
    name: "Connect your Gemini plan",
  });
  await findAction("link", "Continue with Google", dialog);
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(500, {
      error: { code: "INTERNAL_SERVER_ERROR", message: "Accounts unavailable" },
    });
  });
  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    expect(calls.cancel).toBe(1);
    expect(group.button("Connect account")).toBeEnabled();
  });
  expect(dialog).not.toBeInTheDocument();
  click(group.button("Connect account"));
  await expect(
    screen.findByRole("dialog", { name: "Connect your Gemini plan" }),
  ).resolves.toBeInTheDocument();
});

test("the composer shows CLI names and versions for linked and unlinked groups and the Google icon for Gemini", async () => {
  const account = antigravityAccount();
  context.mocks.data.personalModelProviders([account]);
  context.mocks.api(modelControlsContract.models, ({ respond }) => {
    return respond(200, {
      preference: {
        selectedModel: null,
        serviceTier: null,
        modelSettings: {},
        selectedImageModel: null,
      },
      providerClis: {
        codex: { name: "Codex", version: "1.4.0" },
        claude: { name: "Claude Code", version: "2.1.6" },
        antigravity: { name: "Antigravity", version: "1.6.2" },
      },
      models: [
        { id: "auto", name: "Okou", shortName: "Okou", provider: "built-in" },
        {
          id: "gemini-4-neon",
          name: "Gemini 4 Neon",
          shortName: "Gemini 4 Neon",
          provider: "antigravity",
        },
      ],
    });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.SubscriptionLinkingEntry]: true,
    },
  });
  click(await composerModelTrigger("Okou"));
  const panelEl = await screen.findByRole("dialog", { name: "Chat models" });
  const panel = within(panelEl);
  expect(panel.getByText("Antigravity 1.6.2")).toBeInTheDocument();
  expect(panel.getByText("Codex 1.4.0")).toBeInTheDocument();
  expect(panel.getByText("Claude Code 2.1.6")).toBeInTheDocument();

  const geminiRow = queryAllByRoleFast("radio", panelEl).find((row) => {
    return row.textContent?.includes("Gemini 4 Neon");
  });
  if (!geminiRow) {
    throw new Error("Expected Gemini 4 Neon radio option");
  }
  expect(geminiRow.querySelector("img")).toHaveAttribute(
    "src",
    expect.stringContaining("antigravity-"),
  );

  click(geminiRow);
  const trigger = await composerModelTrigger("Gemini 4 Neon");
  const triggerIcons = Array.from(trigger.querySelectorAll("img"));
  expect(triggerIcons.length).toBeGreaterThan(0);
  for (const icon of triggerIcons) {
    expect(icon).toHaveAttribute(
      "src",
      expect.stringContaining("antigravity-"),
    );
  }
});

test("reconnecting a Google AI model from the composer opens the Google AI sign-in dialog", async () => {
  let needsReconnect = true;
  const staleAccount = antigravityAccount({ needsReconnect: true });
  const calls = {
    start: [] as { mode?: string; modelProviderId?: string }[],
  };
  context.mocks.api(
    antigravityDeviceAuthContract.start,
    ({ body, respond }) => {
      calls.start.push(body);
      return respond(200, {
        sessionToken: "session-reconnect-1",
        type: "antigravity",
        status: "pending",
        browserUrl,
        expiresIn: 900,
      });
    },
  );
  context.mocks.api(antigravityDeviceAuthContract.complete, ({ respond }) => {
    needsReconnect = false;
    return respond(200, {
      status: "complete",
      created: false,
      provider: antigravityAccount({ needsReconnect: false }),
    });
  });
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(200, {
      modelProviders: [antigravityAccount({ needsReconnect })],
    });
  });
  context.mocks.api(modelControlsContract.models, ({ respond }) => {
    return respond(200, {
      preference: {
        selectedModel: "gemini-4-neon",
        serviceTier: null,
        modelSettings: {},
        selectedImageModel: null,
      },
      models: [
        { id: "auto", name: "Okou", shortName: "Okou", provider: "built-in" },
        {
          id: "gemini-4-neon",
          name: "Gemini 4 Neon",
          shortName: "Gemini 4 Neon",
          provider: "antigravity",
          ...(needsReconnect ? { availability: "reconnect_required" } : {}),
        },
      ],
    });
  });

  await setupPage({
    context,
    path: "/",
  });

  await composerModelTrigger("Gemini 4 Neon");
  await fill(screen.getByRole("textbox", { name: "Message" }), "Hello.");
  const configure = await findAction("button", "Configure model");
  const send = await screen.findByLabelText("Send");
  expect(send).toBeDisabled();

  click(configure);
  const dialog = await screen.findByRole("dialog", {
    name: "Reconnect Gemini",
  });
  const signIn = await findAction("link", "Continue with Google", dialog);
  expect(signIn).toHaveAttribute("href", browserUrl);
  click(getAction("button", "Already copied it? Paste it here", dialog));
  expect(calls.start).toStrictEqual([
    { mode: "reconnect", modelProviderId: staleAccount.id },
  ]);

  await fill(
    within(dialog).getByRole("textbox", { name: "Address from your browser" }),
    redirect,
  );
  click(getAction("button", "Connect Gemini", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  await expect(
    screen.findByText("Google AI account connected"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(screen.getByLabelText("Send")).toBeEnabled();
  });
  expect(
    queryAllByRoleFast("button").find((button) => {
      return button.textContent?.trim() === "Configure model";
    }),
  ).toBeUndefined();
});

test.each([
  {
    name: "expired terminal 400",
    status: 400 as const,
    code: ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES.SESSION_ENDED,
    message: "Sign-in expired. Start again.",
  },
  {
    name: "missing session 404",
    status: 404 as const,
    code: "NOT_FOUND",
    message: "Sign-in session not found",
  },
  {
    name: "account conflict 409",
    status: 409 as const,
    code: "CONFLICT",
    message:
      "The subscription account changed concurrently. Refresh and try again.",
  },
])(
  "resets the Google AI sign-in session on $name so the member can restart without closing",
  async ({ status, code, message }) => {
    const calls = {
      start: [] as { mode?: string; modelProviderId?: string }[],
      complete: [] as string[],
      cancel: 0,
    };
    let connected = false;
    let failFirst = true;
    context.mocks.api(
      antigravityDeviceAuthContract.start,
      ({ body, respond }) => {
        calls.start.push(body);
        return respond(200, {
          sessionToken: `session-${calls.start.length}`,
          type: "antigravity",
          status: "pending",
          browserUrl,
          expiresIn: 900,
        });
      },
    );
    context.mocks.api(
      antigravityDeviceAuthContract.complete,
      ({ body, respond }) => {
        calls.complete.push(body.sessionToken);
        if (failFirst) {
          failFirst = false;
          return respond(status, { error: { code, message } });
        }
        connected = true;
        return respond(200, {
          status: "complete",
          created: true,
          provider: antigravityAccount(),
        });
      },
    );
    context.mocks.api(antigravityDeviceAuthContract.cancel, ({ respond }) => {
      calls.cancel += 1;
      return respond(200, { status: "cancelled" });
    });
    context.mocks.api(
      personalModelProvidersMainContract.list,
      ({ respond }) => {
        return respond(200, {
          modelProviders: connected ? [antigravityAccount()] : [],
        });
      },
    );

    await openModels();
    const group = await providerGroup("Google AI");
    click(group.button("Connect account"));
    const dialog = await screen.findByRole("dialog", {
      name: "Connect your Gemini plan",
    });
    await findAction("link", "Continue with Google", dialog);
    click(getAction("button", "Already copied it? Paste it here", dialog));
    await fill(
      within(dialog).getByRole("textbox", {
        name: "Address from your browser",
      }),
      redirect,
    );
    click(getAction("button", "Connect Gemini", dialog));

    await expect(
      within(dialog).findByText(message),
    ).resolves.toBeInTheDocument();
    const restart = await findAction("button", "Sign in with Google", dialog);
    expect(
      queryAllByRoleFast("button", dialog).find((button) => {
        return button.textContent?.trim() === "Connect Gemini";
      }),
    ).toBeUndefined();

    click(restart);
    await findAction("link", "Continue with Google", dialog);
    click(getAction("button", "Already copied it? Paste it here", dialog));
    expect(calls.start).toStrictEqual([{ mode: "add" }, { mode: "add" }]);
    const freshAddress = within(dialog).getByRole("textbox", {
      name: "Address from your browser",
    });
    expect(freshAddress).toHaveValue("");
    await fill(freshAddress, redirect);
    click(getAction("button", "Connect Gemini", dialog));

    await waitFor(() => {
      return expect(dialog).not.toBeInTheDocument();
    });
    expect(calls.complete).toStrictEqual(["session-1", "session-2"]);
    expect(calls.cancel).toBe(0);
    const updated = await providerGroup("Google AI");
    await updated.findByText("pilot@gmail.com");
  },
);

test("refreshes the Google AI account list when sign-in completion hits a 409 conflict", async () => {
  let concurrentAccount: ModelProviderResponse | null = null;
  context.mocks.api(antigravityDeviceAuthContract.start, ({ respond }) => {
    return respond(200, {
      sessionToken: "session-conflict",
      type: "antigravity",
      status: "pending",
      browserUrl,
      expiresIn: 900,
    });
  });
  context.mocks.api(antigravityDeviceAuthContract.complete, ({ respond }) => {
    concurrentAccount = antigravityAccount({
      accountEmail: "concurrent@gmail.com",
    });
    return respond(409, {
      error: {
        code: "CONFLICT",
        message:
          "The subscription account changed concurrently. Refresh and try again.",
      },
    });
  });
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(200, {
      modelProviders: concurrentAccount ? [concurrentAccount] : [],
    });
  });

  await openModels();
  const group = await providerGroup("Google AI");
  click(group.button("Connect account"));
  const dialog = await screen.findByRole("dialog", {
    name: "Connect your Gemini plan",
  });
  await findAction("link", "Continue with Google", dialog);
  click(getAction("button", "Already copied it? Paste it here", dialog));
  await fill(
    within(dialog).getByRole("textbox", { name: "Address from your browser" }),
    redirect,
  );
  click(getAction("button", "Connect Gemini", dialog));

  await expect(
    within(dialog).findByText(
      "The subscription account changed concurrently. Refresh and try again.",
    ),
  ).resolves.toBeInTheDocument();
  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  const refreshed = await providerGroup("Google AI");
  await expect(
    refreshed.findByText("concurrent@gmail.com"),
  ).resolves.toBeInTheDocument();
});

test("closing the dialog while completion is in flight reloads Google AI accounts when the server commits", async () => {
  const completeStarted = context.mocks.deferred<void>();
  const completeRelease = context.mocks.deferred<void>();
  const cancel = context.mocks.deferred<void>();
  let connected = false;
  const cancelledTokens: string[] = [];
  context.mocks.api(antigravityDeviceAuthContract.start, ({ respond }) => {
    return respond(200, {
      sessionToken: "session-inflight-complete",
      type: "antigravity",
      status: "pending",
      browserUrl,
      expiresIn: 900,
    });
  });
  context.mocks.api(
    antigravityDeviceAuthContract.complete,
    async ({ respond }) => {
      completeStarted.resolve();
      await completeRelease.promise;
      connected = true;
      return respond(200, {
        status: "complete",
        created: true,
        provider: antigravityAccount(),
      });
    },
  );
  context.mocks.api(
    antigravityDeviceAuthContract.cancel,
    async ({ body, respond }) => {
      cancelledTokens.push(body.sessionToken);
      await cancel.promise;
      return respond(200, { status: "cancelled" });
    },
  );
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(200, {
      modelProviders: connected ? [antigravityAccount()] : [],
    });
  });

  await openModels();
  const group = await providerGroup("Google AI");
  await group.findByText("No accounts connected.");
  click(group.button("Connect account"));
  const dialog = await screen.findByRole("dialog", {
    name: "Connect your Gemini plan",
  });
  await findAction("link", "Continue with Google", dialog);
  click(getAction("button", "Already copied it? Paste it here", dialog));
  await fill(
    within(dialog).getByRole("textbox", { name: "Address from your browser" }),
    redirect,
  );
  click(getAction("button", "Connect Gemini", dialog));
  await completeStarted.promise;

  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  await waitFor(() => {
    expect(cancelledTokens).toStrictEqual(["session-inflight-complete"]);
  });
  expect(group.button("Connect account")).toBeDisabled();
  cancel.resolve();
  completeRelease.resolve();
  const refreshed = await providerGroup("Google AI");
  await expect(
    refreshed.findByText("pilot@gmail.com"),
  ).resolves.toBeInTheDocument();
});

test("closing the dialog while session start is in flight cancels the newly created server session", async () => {
  const startStarted = context.mocks.deferred<void>();
  const startRelease = context.mocks.deferred<void>();
  const cancelledTokens: string[] = [];
  context.mocks.api(
    antigravityDeviceAuthContract.start,
    async ({ respond }) => {
      startStarted.resolve();
      await startRelease.promise;
      return respond(200, {
        sessionToken: "session-orphaned-start",
        type: "antigravity",
        status: "pending",
        browserUrl,
        expiresIn: 900,
      });
    },
  );
  context.mocks.api(
    antigravityDeviceAuthContract.cancel,
    ({ body, respond }) => {
      cancelledTokens.push(body.sessionToken);
      return respond(200, { status: "cancelled" });
    },
  );
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(200, { modelProviders: [] });
  });

  await openModels();
  const group = await providerGroup("Google AI");
  click(group.button("Connect account"));
  const dialog = await screen.findByRole("dialog", {
    name: "Connect your Gemini plan",
  });
  await expect(within(dialog).findByRole("status")).resolves.toHaveTextContent(
    "starting cloud sandbox",
  );
  expect(
    within(dialog).getByText("agy login --no-browser"),
  ).toBeInTheDocument();
  expect(queryAllByRoleFast("link", dialog)).toHaveLength(0);
  await startStarted.promise;

  click(getAction("button", "Close", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  expect(cancelledTokens).toStrictEqual([]);

  startRelease.resolve();
  await waitFor(() => {
    expect(cancelledTokens).toStrictEqual(["session-orphaned-start"]);
  });
  expect(
    screen.queryByRole("dialog", { name: "Connect your Gemini plan" }),
  ).toBeNull();
});

test("editing the address clears an unexpected submit error banner and re-arms error display on retry", async () => {
  let attempt = 0;
  let connected = false;
  context.mocks.api(antigravityDeviceAuthContract.start, ({ respond }) => {
    return respond(200, {
      sessionToken: "session-submit-error",
      type: "antigravity",
      status: "pending",
      browserUrl,
      expiresIn: 900,
    });
  });
  context.mocks.http.post(
    "*/api/model-providers/antigravity/device-auth/sessions/complete",
    () => {
      attempt += 1;
      if (attempt <= 2) {
        return HttpResponse.json(
          { error: { code: "INTERNAL_ERROR", message: "Upstream error" } },
          { status: 500 },
        );
      }
      connected = true;
      return HttpResponse.json({
        status: "complete",
        created: true,
        provider: antigravityAccount(),
      });
    },
  );
  context.mocks.api(personalModelProvidersMainContract.list, ({ respond }) => {
    return respond(200, {
      modelProviders: connected ? [antigravityAccount()] : [],
    });
  });

  await openModels();
  const group = await providerGroup("Google AI");
  click(group.button("Connect account"));
  const dialog = await screen.findByRole("dialog", {
    name: "Connect your Gemini plan",
  });
  await findAction("link", "Continue with Google", dialog);
  click(getAction("button", "Already copied it? Paste it here", dialog));
  const address = within(dialog).getByRole("textbox", {
    name: "Address from your browser",
  });

  await fill(address, redirect);
  click(getAction("button", "Connect Gemini", dialog));
  await expect(within(dialog).findByRole("alert")).resolves.toHaveTextContent(
    "Google sign-in failed. Try again.",
  );

  await fill(address, `${redirect}&retry=1`);
  expect(within(dialog).queryByRole("alert")).toBeNull();

  click(getAction("button", "Connect Gemini", dialog));
  await expect(within(dialog).findByRole("alert")).resolves.toHaveTextContent(
    "Google sign-in failed. Try again.",
  );

  await fill(address, redirect);
  expect(within(dialog).queryByRole("alert")).toBeNull();

  click(getAction("button", "Connect Gemini", dialog));
  await waitFor(() => {
    return expect(dialog).not.toBeInTheDocument();
  });
  const refreshed = await providerGroup("Google AI");
  await expect(
    refreshed.findByText("pilot@gmail.com"),
  ).resolves.toBeInTheDocument();
});
