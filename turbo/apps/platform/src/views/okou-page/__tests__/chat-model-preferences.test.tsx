import { codexDeviceAuthContract } from "@okouai/api-contracts/contracts/codex-device-auth";
import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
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
} from "./chat-model-panel-test-helpers.ts";
import {
  completedEvent,
  promptEvent,
  sendText,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { luna, sol as historySol } from "./model-recovery-account-fixtures.ts";

const context = testContext();

const panelSol = "gpt-5.6-sol",
  sonnet = "claude-sonnet-5";

test("chat-composer-model-panel-005 the scrolling model list leaves the effort and usage controls outside it", async () => {
  accountModels(context, [panelSol, sonnet], panelSol);
  await setupPage({ context, path: "/" });
  const panel = await openModelPanel("GPT 5.6 Sol");
  const list = within(panel).getByRole("radiogroup", { name: "Chat models" });
  for (const label of ["GPT 5.6 Sol", "Claude Sonnet 5"]) {
    await expect(findModelOption(label, list)).resolves.toBeEnabled();
  }
  const viewport = list.closest<HTMLElement>(
    '[data-slot="scroll-area-viewport"]',
  );
  if (!viewport) {
    throw new Error("Missing model list viewport");
  }
  expect(viewport).toContainElement(list);
  expect(viewport).not.toHaveAttribute("tabindex");
  expect(viewport).not.toContainElement(
    within(panel).getByRole("slider", { name: "Effort" }),
  );
  const user = userEvent.setup({ delay: null });
  await user.click(viewport);
  expect(viewport).not.toHaveFocus();
  for (const label of [
    "Lower usage",
    "Higher usage",
    "2.5× subscription usage",
  ]) {
    expect(within(panel).getByText(label)).toBeInTheDocument();
  }
});

test("chat-composer-model-panel-006 lowering effort, enabling Fast and choosing Claude keeps the model panel open", async () => {
  accountModels(context, [panelSol, sonnet], panelSol, {
    [panelSol]: { effort: "max" },
  });
  await setupPage({ context, path: "/" });
  const panel = await openModelPanel("GPT 5.6 Sol, Max");
  const controls = within(panel);
  const effort = controls.getByRole("slider");
  effort.focus();
  await userEvent.keyboard("{Home}");
  await composerModelTrigger("GPT 5.6 Sol, Low");
  click(controls.getByRole("switch", { name: "Fast mode" }));
  await composerModelTrigger("GPT 5.6 Sol, Low, Fast");
  click(await findModelOption("Claude Sonnet 5", panel));
  await composerModelTrigger("Claude Sonnet 5, High");
  expect(controls.getByRole("slider")).toHaveAttribute(
    "aria-valuetext",
    "High",
  );
  expect(controls.queryByRole("switch", { name: "Fast mode" })).toBeNull();
  expect(panel).toBeInTheDocument();
});

test("chat-composer-model-panel-007 returning to the default model removes its temporary notice", async () => {
  accountModels(context, ["gpt-6-astra", "gpt-6.1-sol"], "gpt-6-astra");
  await setupPage({ context, path: "/" });
  const panel = await openModelPanel("GPT 6 Astra");
  const future = () => {
    return screen.queryByText("Use this for future chats");
  };
  expect(future()).toBeNull();
  click(await findModelOption("GPT 6.1 Sol", panel));
  await screen.findByText("Use this for future chats");
  expect(within(panel).getByRole("slider")).toBeEnabled();
  expect(
    within(panel).getByRole("switch", { name: "Fast mode" }),
  ).toBeEnabled();
  const original = await findModelOption("GPT 6 Astra", panel);
  click(original);
  await waitFor(() => {
    expect(original).toBeChecked();
    expect(future()).toBeNull();
  });
  await closeModelPanel();
  await expect(composerModelTrigger("GPT 6 Astra")).resolves.toHaveFocus();
});

test("chat-composer-model-panel-010 selecting Ultrafast shows its Codex allowance impact", async () => {
  const { rows } = accountModels(context, ["gpt-6.1-sol"], "gpt-6.1-sol");
  context.mocks.data.availableRunModels(
    rows.map((row) => {
      return {
        ...row,
        subscriptionOptions: {
          ...row.subscriptionOptions!,
          ultrafastAvailable: true,
        },
      };
    }),
  );
  await setupPage({
    context,
    path: "/",
  });
  const panel = await openModelPanel("GPT 6.1 Sol");
  const ui = within(panel);
  for (const name of ["Standard", "Fast", "Ultrafast"]) {
    expect(ui.getByText(name)).toBeInTheDocument();
  }
  click(ui.getByText("Ultrafast"));
  await ui.findByText("Uses more of your Codex allowance.");
  await expect(
    findFastControl("radio", "Ultrafast", panel),
  ).resolves.toBeChecked();
  await closeModelPanel();
  const notice = await screen.findByRole("group", {
    name: "Model for this chat",
  });
  expect(
    within(notice).getByText("GPT 6.1 Sol · Ultrafast"),
  ).toBeInTheDocument();
  expect(screen.queryByText("Use this for future chats")).toBeNull();
});

test("chat-composer-model-panel-003 the model panel groups linked models and lists unlinked plan actions", async () => {
  const { codex } = accountModels(context, ["gpt-6-astra"], null);
  context.mocks.data.personalModelProviders([codex]);
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.SubscriptionLinkingEntry]: true },
  });
  const panel = await openModelPanel("Okou");
  const ui = within(panel);
  expect(ui.getByText(/ChatGPT plan/i)).toBeInTheDocument();
  await findModelOption("GPT 6 Astra", panel);
  expect(ui.getByText(/Claude plan/i)).toBeInTheDocument();
  expect(ui.getByText(/Google AI plan/i)).toBeInTheDocument();
  for (const provider of ["Claude", "Google AI"]) {
    expect(
      ui.getByLabelText(provider, { selector: "button" }),
    ).toHaveTextContent("Connect");
  }
  expect(
    ui.queryByLabelText("ChatGPT (Codex)", { selector: "button" }),
  ).toBeNull();
});

test("the composer trigger displays shortName while the panel list keeps the full model name", async () => {
  context.mocks.api(modelControlsContract.models, ({ respond }) => {
    return respond(200, {
      preference: {
        selectedModel: "gemini-4-neon",
        serviceTier: null,
        modelSettings: { "gemini-4-neon": { effort: "high" } },
        selectedImageModel: null,
      },
      models: [
        { id: "auto", name: "Okou", shortName: "Okou", provider: "built-in" },
        {
          id: "gemini-4-neon",
          name: "Gemini 4 Neon",
          shortName: "Neon",
          provider: "antigravity",
          efforts: ["low", "medium", "high", "xhigh"],
          defaultEffort: "medium",
        },
      ],
    });
  });
  await setupPage({ context, path: "/" });
  const trigger = await composerModelTrigger("Gemini 4 Neon, High");
  expect(trigger).toHaveTextContent("Neon");
  expect(trigger).toHaveTextContent("· High");
  expect(trigger).not.toHaveTextContent("Gemini 4 Neon");
  const panel = await openModelPanel("Gemini 4 Neon, High");
  await expect(findModelOption("Gemini 4 Neon", panel)).resolves.toBeChecked();
});

test("chat-member-model-route-003 the current Max and Fast settings show both effort and usage guidance", async () => {
  accountModels(
    context,
    ["gpt-5.6-sol"],
    "gpt-5.6-sol",
    { "gpt-5.6-sol": { effort: "max" } },
    "priority",
  );
  await setupPage({ context, path: "/" });
  const ui = within(await openModelPanel("GPT 5.6 Sol, Max, Fast"));
  expect(ui.getByRole("slider")).toHaveAttribute("aria-valuetext", "Max");
  expect(ui.getByRole("switch", { name: "Fast mode" })).toBeChecked();
  for (const label of [
    "Lower usage",
    "Higher usage",
    "2.5× subscription usage",
  ]) {
    expect(ui.getByText(label)).toBeInTheDocument();
  }
});

test.each([
  ["004", false],
  ["005", true],
] as const)(
  "chat-member-model-route-%s Codex reconnect addresses the account now attached to this model",
  async (_id, switchAccount) => {
    const sol = "gpt-5.6-sol";
    const { codex, rows } = accountModels(context, [sol], sol);
    const next = buildProvider({
      ...codex,
      id: "ae000000-0000-4000-a000-000000076002",
    });
    let current = codex;
    function updateCatalog() {
      context.mocks.data.personalModelProviders([
        {
          ...current,
          needsReconnect: true,
          lastRefreshErrorCode: "refresh_token_expired",
        },
      ]);
      context.mocks.data.availableRunModels(
        rows.map((row) => {
          return {
            ...row,
            modelProviderId: current.id,
            memberEffective: {
              ...row.memberEffective,
              availability: "reconnect_required",
            },
          };
        }),
      );
    }
    if (!switchAccount) {
      updateCatalog();
    }
    const target = context.mocks.deferred<unknown>();
    const code = switchAccount ? "NEXT-3424" : "C342-4000";
    context.mocks.api(codexDeviceAuthContract.start, ({ body, respond }) => {
      target.resolve(body);
      return respond(200, {
        sessionToken: "local-fixture",
        type: "codex",
        status: "pending",
        scope: "personal",
        browserUrl: "https://login.example.test/device",
        verificationCode: code,
        expiresIn: 600,
        interval: 5,
      });
    });
    context.mocks.api(codexDeviceAuthContract.complete, ({ respond }) => {
      return respond(200, { status: "pending", errorMessage: null });
    });
    await setupPage({ context, path: "/" });
    const editor = await findComposerEditor();
    if (switchAccount) {
      await composerModelTrigger("GPT 5.6 Sol");
      current = next;
      updateCatalog();
    }
    const text = switchAccount
      ? "Preserve this draft during reconnect"
      : "Do not send until reconnected.";
    await fill(editor, text);
    if (switchAccount) {
      context.mocks.ably.trigger("runModelsChanged", {});
    }
    const configure = await findFastControl("button", "Configure model");
    await expect(findFastControl("button", "Send")).resolves.toBeDisabled();
    click(configure);
    await screen.findByText(code);
    await expect(target.promise).resolves.toStrictEqual({
      scope: "personal",
      mode: "reconnect",
      modelProviderId: current.id,
    });
    expect(editor).toHaveTextContent(text);
  },
);

async function openComposer(fast = false) {
  const sol = "gpt-5.6-sol";
  accountModels(
    context,
    [sol],
    sol,
    { [sol]: { effort: "low" } },
    fast ? "priority" : null,
  );
  await setupPage({ context, path: "/" });
  const label = fast ? "GPT 5.6 Sol, Low, Fast" : "GPT 5.6 Sol, Low";
  await composerModelTrigger(label);
  return label;
}

async function holdRefresh() {
  const gate = context.mocks.deferred<void>(),
    arrived = context.mocks.deferred<void>();
  context.mocks.api(modelControlsContract.models, async ({ respond }) => {
    arrived.resolve();
    await gate.promise;
    return respond(500, {
      error: {
        code: "INTERNAL_ERROR",
        message: "Routing refresh unavailable",
      },
    });
  });
  context.mocks.ably.trigger("runModelsChanged", {});
  await arrived.promise;
  return async () => {
    gate.resolve();
    await screen.findByText("Routing refresh unavailable");
  };
}

test("chat-model-projection-refresh-002 the unsent draft survives a pending and a rejected model refresh", async () => {
  await openComposer();
  const editor = await findComposerEditor();
  await fill(editor, "Keep this unsent draft");
  const deliver = await holdRefresh();
  expect(editor).toHaveTextContent("Keep this unsent draft");
  await deliver();
  expect(editor).toHaveTextContent("Keep this unsent draft");
});

test("chat-model-projection-refresh-003 the Low model selection remains during refresh and after its error", async () => {
  const label = await openComposer();
  const deliver = await holdRefresh();
  await expect(composerModelTrigger(label)).resolves.toBeInTheDocument();
  await deliver();
  await expect(composerModelTrigger(label)).resolves.toBeInTheDocument();
});

test("chat-model-projection-refresh-004 the failed refresh preserves Fast mode in the model panel", async () => {
  const label = await openComposer(true);
  const deliver = await holdRefresh();
  await deliver();
  const panel = await openModelPanel(label);
  await expect(
    within(panel).findByRole("switch", { name: "Fast mode" }),
  ).resolves.toBeChecked();
});

test("chat-run-models-036 A new conversation sends its visible message with Claude Sonnet 5 attribution", async () => {
  const selected = "claude-sonnet-5",
    text = "Preserve this model attribution.";
  accountModels(context, [selected], selected);
  const sent = context.mocks.deferred<unknown>();
  mockChatLifecycle(context, {
    onSendRequest: (b) => {
      return sent.resolve(b.userMessage?.parts);
    },
  });
  await setupPage({ context, path: "/" });
  await composerModelTrigger("Claude Sonnet 5");
  await sendText(text);
  await expect(sent.promise).resolves.toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({ type: "text", text }),
      expect.objectContaining({ type: "model", selectedModel: selected }),
    ]),
  );
  await waitFor(() => {
    return expect(location.pathname).toMatch(/^\/chats\//);
  });
  await expect(screen.findByText(text)).resolves.toBeVisible();
});

test("chat-run-models-039 Four completed runs show one model transition followed by Fast on and Fast off", async () => {
  const thread = crypto.randomUUID();
  accountModels(context, [historySol, luna], luna);
  const selections = [
    { model: historySol, fast: false },
    { model: luna, fast: false },
    { model: luna, fast: true },
    { model: luna, fast: false },
  ];
  const rows = selections.flatMap(({ model, fast }, index) => {
    const runId = crypto.randomUUID(),
      seqId = 2 * index + 1;
    return [
      promptEvent({
        id: crypto.randomUUID(),
        runId,
        seqId,
        text: "Research step " + (index + 1),
        model,
        serviceTier: fast ? "priority" : null,
      }),
      completedEvent({ id: crypto.randomUUID(), runId, seqId: seqId + 1 }),
    ];
  });
  mockChatLifecycle(context, {
    threadId: thread,
    selectedModel: luna,
    chatEvents: rows,
  });
  await setupPage({ context, path: "/chats/" + thread });
  await screen.findByText("Research step 4");
  const viewport = screen
    .getByText("Research step 4")
    .closest<HTMLElement>("[data-scroll-container]")!;
  Object.defineProperty(viewport, "clientHeight", {
    configurable: true,
    value: 600,
  });
  Object.defineProperty(viewport, "scrollHeight", {
    configurable: true,
    value: 1600,
  });
  viewport.scrollTop = 180;
  fireEvent.scroll(viewport);
  fireEvent.wheel(viewport, { deltaY: -200 });
  viewport.scrollTop = 0;
  fireEvent.scroll(viewport);
  await screen.findByText("Research step 1");
  await screen.findByText("Model changed to GPT 5.6 Luna");
  const transitions = screen.getAllByText(
    /^(Model changed to |Fast mode (on|off)$)/,
  );
  expect(
    transitions.map((line) => {
      return line.textContent;
    }),
  ).toStrictEqual([
    "Model changed to GPT 5.6 Luna",
    "Fast mode on",
    "Fast mode off",
  ]);
});

test("chat-run-models-035 A follow-up to an active Fast run retains its speed without setting a separate model", async () => {
  const thread = crypto.randomUUID(),
    runId = crypto.randomUUID(),
    queued = context.mocks.deferred<{
      selection: unknown;
      parts: unknown;
      options: unknown;
    }>();
  accountModels(context, [historySol], historySol, {}, "priority");
  mockChatLifecycle(context, {
    threadId: thread,
    activeRunIds: [runId],
    selectedModel: historySol,
    codexServiceTier: "fast",
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        runId,
        seqId: 1,
        text: "Start the investigation",
        model: historySol,
        serviceTier: "priority",
      }),
    ],
    onQueuedEventAppend: (b) => {
      return queued.resolve({
        selection: b.modelSelection,
        parts: b.userMessage?.parts,
        options: b.runOptions,
      });
    },
  });
  await setupPage({ context, path: "/chats/" + thread });
  await screen.findByText("Start the investigation");
  await sendText("Also inspect the July report");
  const delivery = await queued.promise;
  expect(delivery.selection).toBeUndefined();
  expect(delivery.parts).toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({
        type: "text",
        text: "Also inspect the July report",
      }),
    ]),
  );
  expect(delivery.parts).not.toStrictEqual(
    expect.arrayContaining([expect.objectContaining({ type: "model" })]),
  );
  await expect(
    screen.findByText("Also inspect the July report"),
  ).resolves.toBeVisible();
  expect(delivery.options).toMatchObject({ codexServiceTier: "fast" });
  expect(screen.queryByText(/^Model changed to/)).toBeNull();
});
