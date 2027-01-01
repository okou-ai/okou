import { claudeCodeDeviceAuthContract } from "@okouai/api-contracts/contracts/claude-code-device-auth";
import { codexDeviceAuthContract } from "@okouai/api-contracts/contracts/codex-device-auth";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { AUTO_SELECTED_MODEL } from "@okouai/core/auto-run-model";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { mockSubscriptionRunModel } from "../../../mocks/handlers/api-run-models.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { accountModels } from "./chat-account-model-fixture.ts";
import {
  composerModelTrigger,
  findComposerEditor,
} from "./chat-composer-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { buildProvider } from "./chat-model-builders.ts";
import {
  closeModelPanel,
  findModelOption,
  openModelPanel,
  queryModelOption,
} from "./chat-model-panel-test-helpers.ts";
import {
  createChatRunFixtures,
  findEnabledButton,
  queryButton,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import {
  personalAccount,
  providerGroup,
  serveClaudeLogin,
  serveCodexLogin,
} from "./personal-account-settings-fixtures.ts";
import { installConnectedPersonalSubscriptions } from "./personal-subscription-fixtures.ts";

const context = testContext();

async function models() {
  await setupPage({ context, path: "/?settings=model" });
}

test("auto-model-accounts-001 each empty provider opens its own authorization and accepts cancellation", async () => {
  serveClaudeLogin(context);
  serveCodexLogin(context);
  await models();
  for (const [provider, title] of [
    ["Claude", "Connect Claude"],
    ["ChatGPT (Codex)", "Connect Codex"],
  ] as const) {
    const section = await providerGroup(provider);
    await section.findByText("No accounts connected.");
    const other = await providerGroup(
      provider === "Claude" ? "ChatGPT (Codex)" : "Claude",
    );
    const refresh = context.mocks.deferred<void>();
    let reads = 0;
    context.mocks.api(
      thirdPartySubscriptionsMainContract.list,
      async ({ respond }) => {
        reads++;
        await refresh.promise;
        return respond(200, { subscriptions: [] });
      },
    );
    const connect = section.button("Connect account");
    expect(connect).toBeEnabled();
    click(connect);
    const login = await screen.findByRole("dialog", { name: title });
    if (provider === "Claude") {
      await findAction("link", "Open Claude approval page", login);
    } else {
      await within(login).findByText("PLAN-8261");
    }
    const cancel = context.mocks.deferred<void>();
    const contract =
      provider === "Claude"
        ? claudeCodeDeviceAuthContract
        : codexDeviceAuthContract;
    context.mocks.api(contract.cancel, async ({ respond }) => {
      await cancel.promise;
      return respond(200, { status: "cancelled" });
    });
    click(getAction("button", "Close", login));
    await waitFor(() => {
      return expect(login).not.toBeInTheDocument();
    });
    expect(connect).toBeDisabled();
    expect(other.button("Connect account")).toBeEnabled();
    expect(reads).toBe(0);
    cancel.resolve();
    // Codex can have completed a poll. Claude never submitted a code.
    const polls = provider === "ChatGPT (Codex)";
    await waitFor(() => {
      expect(reads).toBe(polls ? 1 : 0);
      expect(connect).toHaveProperty("disabled", polls);
    });
    expect(other.button("Connect account")).toBeEnabled();
    refresh.resolve();
    await waitFor(() => {
      expect(connect).toBeEnabled();
    });
    expect(reads).toBe(polls ? 1 : 0);
  }
});

test("a late Claude rejection leaves the reopened approval form clean and ready to retry", async () => {
  serveClaudeLogin(context);
  const submitting = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    claudeCodeDeviceAuthContract.complete,
    async ({ body, respond }) => {
      if (body.authorizationCode === "old-code") {
        submitting.resolve();
        await release.promise;
      }
      return respond(400, {
        error: { code: "BAD_REQUEST", message: "Approval code rejected" },
      });
    },
  );
  await models();
  const section = await providerGroup("Claude");
  await section.findByText("No accounts connected.");
  click(section.button("Connect account"));
  const first = await screen.findByRole("dialog", { name: "Connect Claude" });
  await fill(await within(first).findByRole("textbox"), "old-code");
  click(getAction("button", "Connect", first));
  await submitting.promise;
  click(getAction("button", "Close", first));
  await waitFor(() => {
    expect(first).not.toBeInTheDocument();
    expect(section.button("Connect account")).toBeEnabled();
  });
  click(section.button("Connect account"));
  const next = await screen.findByRole("dialog", { name: "Connect Claude" });
  const code = await within(next).findByRole("textbox");
  expect(code).toHaveValue("");
  release.resolve();
  const connect = await findAction("button", "Connect", next);
  expect(within(next).queryByRole("alert")).toBeNull();
  await fill(code, "replacement-code");
  click(connect);
  await within(next).findByText("Approval code rejected");
  await fill(code, "corrected-code");
  expect(within(next).queryByRole("alert")).toBeNull();
  expect(getAction("button", "Connect", next)).toBeEnabled();
});

test("auto-model-accounts-002 the confirmed list publishes the Claude identity after authorization", async () => {
  const member = personalAccount("Claude");
  const release = context.mocks.deferred<void>();
  const reading = context.mocks.deferred<void>();
  let authorized = false;
  serveClaudeLogin(context);
  context.mocks.api(
    claudeCodeDeviceAuthContract.complete,
    ({ respond, body }) => {
      authorized = body.authorizationCode === "user-proof";
      return respond(200, {
        created: true,
        status: "complete",
        provider: member,
      });
    },
  );
  context.mocks.api(
    thirdPartySubscriptionsMainContract.list,
    async ({ respond }) => {
      if (authorized) {
        if (!reading.settled()) {
          reading.resolve();
        }
        await release.promise;
      }
      return respond(200, { subscriptions: authorized ? [member] : [] });
    },
  );
  await models();
  const section = await providerGroup("Claude");
  await section.findByText("No accounts connected.");
  click(section.button("Connect account"));
  const dialog = await screen.findByRole("dialog", { name: "Connect Claude" });
  await fill(await within(dialog).findByRole("textbox"), "user-proof");
  click(getAction("button", "Connect", dialog));
  await reading.promise;
  expect(screen.queryByText("member1@example.test")).toBeNull();
  release.resolve();
  await screen.findByText("member1@example.test");
  const confirmed = await providerGroup("Claude");
  expect(confirmed.getByText("member1@example.test")).toBeVisible();
  expect(confirmed.getByText("Connected")).toBeVisible();
  expect(confirmed.queryByText("Connect account")).toBeNull();
  const other = await providerGroup("ChatGPT (Codex)");
  expect(other.getByText("No accounts connected.")).toBeVisible();
  expect(other.button("Connect account")).toBeEnabled();
});

test("auto-model-accounts-005 the Codex section directly displays the device code", async () => {
  serveCodexLogin(context);
  await models();
  const section = await providerGroup("ChatGPT (Codex)");
  await section.findByText("No accounts connected.");
  click(section.button("Connect account"));
  const dialog = await screen.findByRole("dialog", { name: "Connect Codex" });
  await expect(within(dialog).findByText("PLAN-8261")).resolves.toBeVisible();
});

test("auto-model-accounts-006 a full Claude group leaves room to connect a ChatGPT account", async () => {
  context.mocks.data.personalModelProviders(
    Array.from({ length: 10 }, (_, i) => {
      return personalAccount("Claude", i + 1, {
        hideAccountIdentity: true,
        accountEmail: null,
      });
    }),
  );
  await models();
  const full = await providerGroup("Claude");
  await full.findByLabelText("Use: Account 10");
  expect(full.button("Connect account")).toBeDisabled();
  const empty = await providerGroup("ChatGPT (Codex)");
  expect(empty.getByText("No accounts connected.")).toBeVisible();
  expect(empty.button("Connect account")).toBeEnabled();
});

const sol = "gpt-6.1-sol";
test("chat-codex-execution-004 the saved Ultra effort falls back to the maximum the route offers", async () => {
  const { rows } = accountModels(context, [sol], null);
  context.mocks.data.availableRunModels(
    rows.map((row) => {
      return {
        ...row,
        subscriptionOptions: {
          ...row.subscriptionOptions!,
          efforts: ["low", "medium", "high", "xhigh", "max"],
        },
      };
    }),
  );
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    selectedModel: sol,
    reasoningEffort: "ultra",
  });
  await setupPage({ context, path: RUN_PATH });
  const panel = await openModelPanel("GPT 6.1 Sol, Max");
  const slider = within(panel).getByRole("slider");
  expect(slider).toHaveAttribute("aria-valuetext", "Max");
  expect(within(panel).queryByText("Ultra")).toBeNull();
  slider.focus();
  await userEvent.keyboard("{End}");
  expect(slider).toHaveAttribute("aria-valuetext", "Max");
});

async function newChatChoices() {
  await setupPage({ context, path: "/" });
  const panel = await openModelPanel("Okou");
  await within(panel).findByText("GPT 6 Luna");
  return queryAllByRoleFast("radio", panel).map((option) => {
    return option.textContent?.trim();
  });
}

test("chat-composer-model-catalog-001 orders eligible choices by their catalog entries", async () => {
  createChatRunFixtures(context).installRunChat({ selectedModel: null });
  installConnectedPersonalSubscriptions(context);
  const available = ["gpt-6-luna", "claude-fable-5", "claude-sonnet-5"].map(
    (model) => {
      return mockSubscriptionRunModel(model, { modelLabel: model });
    },
  );
  context.mocks.data.availableRunModels(available);
  await expect(newChatChoices()).resolves.toStrictEqual([
    "Okou",
    "Claude Sonnet 5",
    "GPT 6 Luna",
  ]);
});

test("chat-composer-model-catalog-002 shows the canonical Auto preference beside the available subscription", async () => {
  const luna = "gpt-6-luna";
  context.mocks.api(modelsV2Contract.list, ({ respond }) => {
    return respond(200, {
      preference: {
        selectedModel: AUTO_SELECTED_MODEL,
        modelSettings: {},
        serviceTier: null,
        selectedImageModel: null,
      },
      models: [
        {
          id: AUTO_SELECTED_MODEL,
          name: "Okou",
          shortName: "Okou",
          provider: "built-in",
        },
        {
          id: luna,
          name: "GPT 6 Luna",
          shortName: "GPT 6 Luna",
          provider: "codex",
        },
      ],
    });
  });
  createChatRunFixtures(context).installRunChat();
  installConnectedPersonalSubscriptions(context);
  await expect(newChatChoices()).resolves.toStrictEqual(["Okou", "GPT 6 Luna"]);
});

const account = buildProvider({
  type: "codex-oauth-token",
  framework: "codex",
  id: "0207463a-8a96-4f33-a03f-f59846061a4d",
  isActive: true,
});

const approvalUrl = "https://auth.example.test/device";

function deviceSession(code: string) {
  return {
    sessionToken: "local-device-session",
    scope: "personal" as const,
    type: "codex" as const,
    status: "pending" as const,
    verificationCode: code,
    browserUrl: approvalUrl,
    interval: 5,
    expiresIn: 600,
  };
}

test("chat-composer-model-recovery-001 restores the drafted chat after approving the Codex device code", async () => {
  createChatRunFixtures(context).installRunChat({
    selectedModel: "gpt-5.6-luna",
  });
  context.mocks.data.personalModelProviders([]);
  context.mocks.data.availableRunModels([
    mockSubscriptionRunModel("gpt-5.6-luna", {
      availability: "reconnect_required",
    }),
  ]);
  const approve = context.mocks.deferred<void>();
  context.mocks.api(codexDeviceAuthContract.start, ({ respond }) => {
    return respond(200, deviceSession("ABCD-EFGH"));
  });
  let pending = true;
  context.mocks.api(codexDeviceAuthContract.complete, async ({ respond }) => {
    if (pending) {
      pending = false;
      return respond(200, { status: "pending", errorMessage: null });
    }
    await approve.promise;
    context.mocks.data.personalModelProviders([account]);
    context.mocks.data.availableRunModels([
      mockSubscriptionRunModel("gpt-5.6-luna", { modelProviderId: account.id }),
    ]);
    context.mocks.ably.trigger("runModelsChanged");
    return respond(200, {
      status: "complete",
      provider: account,
      created: true,
    });
  });
  await setupPage({ context, path: "/" });
  await composerModelTrigger("GPT 5.6 Luna");
  await fill(screen.getByRole("textbox", { name: "Message" }), "Hello.");
  const send = await screen.findByLabelText("Send");
  expect(send).toBeDisabled();
  click(send);
  click(await findEnabledButton("Configure model"));
  const dialog = await screen.findByRole("dialog", { name: "Connect Codex" });
  await within(dialog).findByText("ABCD-EFGH");
  expect(
    queryAllByRoleFast("link", dialog).find((link) => {
      return link.textContent === "Open approval page";
    }),
  ).toHaveAttribute("href", approvalUrl);
  const clipboard = context.mocks.browser.clipboardWriteText();
  click(await findEnabledButton("Copy to clipboard", dialog));
  await waitFor(() => {
    return expect(clipboard.writes).toContain("ABCD-EFGH");
  });
  approve.resolve();
  await screen.findByText("ChatGPT connected");
  await findEnabledButton("Send");
  expect(queryButton("Configure model")).not.toBeInTheDocument();
});

test("chat-composer-model-recovery-003 starts device authorization for the active matching subscription", async () => {
  const inactive = {
    ...account,
    id: "14be7243-4a6b-49e4-8084-4055c0acdd78",
    accountEmail: "previous@example.test",
    isActive: false,
  };
  const active = {
    ...account,
    accountEmail: "current@example.test",
    needsReconnect: true,
  };
  createChatRunFixtures(context).installRunChat({
    selectedModel: "gpt-5.6-sol",
  });
  context.mocks.data.personalModelProviders([inactive, active]);
  context.mocks.data.availableRunModels([
    mockSubscriptionRunModel("gpt-5.6-sol", {
      modelProviderId: active.id,
      availability: "reconnect_required",
    }),
  ]);
  context.mocks.api(codexDeviceAuthContract.start, ({ body, respond }) => {
    return respond(
      200,
      deviceSession(
        body.mode === "reconnect" && body.modelProviderId === active.id
          ? "ACTIVE-PAIR"
          : "OTHER-PAIR",
      ),
    );
  });
  context.mocks.api(codexDeviceAuthContract.complete, ({ never }) => {
    return never();
  });
  await setupPage({ context, path: "/" });
  await composerModelTrigger("GPT 5.6 Sol");
  click(await findEnabledButton("Configure model"));
  const dialog = await screen.findByRole("dialog", {
    name: "Re-connect Codex",
  });
  await within(dialog).findByText("ACTIVE-PAIR");
  expect(dialog).not.toHaveTextContent("previous@example.test");
});

const opus = "claude-opus-5",
  sonnet = "claude-sonnet-5";
test("chat-composer-model-resolution-001 choosing Sonnet updates the existing chat picker", async () => {
  accountModels(context, [opus, sonnet], null);
  mockChatLifecycle(context, { threadId: RUN_THREAD_ID, selectedModel: opus });
  await setupPage({ context, path: RUN_PATH });
  const panel = await openModelPanel("Claude Opus 5");
  click(await findModelOption("Claude Sonnet 5", panel));
  await composerModelTrigger("Claude Sonnet 5");
  await expect(
    findModelOption("Claude Sonnet 5", panel),
  ).resolves.toBeChecked();
});

test("chat-composer-model-resolution-003 an unavailable saved model is repaired to Auto before sending", async () => {
  const repair = context.mocks.deferred<unknown>(),
    sent = context.mocks.deferred<unknown>();
  accountModels(context, ["gpt-6-sol"], null);
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    selectedModel: "deepseek-v4.1-flash",
    onModelSelectionUpdate: (b) => {
      return repair.resolve(b);
    },
    onSendRequest: (b) => {
      return sent.resolve(b);
    },
  });
  await setupPage({ context, path: RUN_PATH });
  const panel = await openModelPanel("Okou");
  await findModelOption("GPT 6 Sol", panel);
  expect(queryModelOption(/DeepSeek/i, panel)).toBeNull();
  await closeModelPanel();
  await fill(await findComposerEditor(), "Review the route");
  click(await findFastControl("button", "Send"));
  await expect(repair.promise).resolves.toMatchObject({ modelSelection: null });
  const send = await sent.promise;
  expect(send).not.toHaveProperty("model", expect.any(String));
});

test.each([
  ["004", null],
  ["005", "auto"],
] as const)(
  "chat-composer-model-resolution-%s sending with Auto selected leaves the saved choice alone",
  async (_id, value) => {
    const repair = context.mocks.deferred<unknown>();
    accountModels(context, ["gpt-6-sol"], null);
    mockChatLifecycle(context, {
      threadId: RUN_THREAD_ID,
      selectedModel: value,
      onModelSelectionUpdate: (b) => {
        return repair.resolve(b);
      },
    });
    await setupPage({ context, path: RUN_PATH });
    await composerModelTrigger("Okou");
    await fill(await findComposerEditor(), "Sort these notes");
    click(await findFastControl("button", "Send"));
    await expect(
      screen.findByText("Sort these notes", {
        selector: '[data-role="user"] *',
      }),
    ).resolves.toBeInTheDocument();
    expect(repair.settled()).toBeFalsy();
  },
);

test("chat-composer-model-resolution-007 sending in the existing Opus conversation uses its stored model", async () => {
  const sent = context.mocks.deferred<unknown>();
  accountModels(context, [opus], null);
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    selectedModel: opus,
    onSendRequest: (b) => {
      return sent.resolve(b);
    },
  });
  await setupPage({ context, path: RUN_PATH });
  await composerModelTrigger("Claude Opus 5");
  await fill(await findComposerEditor(), "Summarize the notes");
  click(await findFastControl("button", "Send"));
  const body = await sent.promise;
  expect(body).toHaveProperty("threadId", RUN_THREAD_ID);
  expect(body).not.toHaveProperty("model", expect.any(String));
});
