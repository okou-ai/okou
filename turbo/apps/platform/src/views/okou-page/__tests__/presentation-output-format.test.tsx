import { readStoredDraftMessage } from "@okouai/api-contracts/validators/chat-threads";
import {
  DEFAULT_DRAFT_SYNC,
  draftSyncFor,
  nextDraftReceipt,
} from "../../../mocks/handlers/api-chat-threads.ts";
import { cleanup, screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  billingStatusContract,
  billingUsagePackCatalogContract,
  billingUsagePackCheckoutContract,
} from "@okouai/api-contracts/contracts/billing";
import {
  composerDraftContract,
  type ComposerDraftRequest,
} from "@okouai/api-contracts/contracts/composer-draft";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  billingPlanCapabilities,
  defaultBillingStatus,
} from "../../../mocks/handlers/api-billing.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";
import {
  captureTemplateSubmission,
  deck,
  presentationPart,
} from "./template-submission-fixtures.ts";

const context = testContext();
const workspaceId = "org_presentation";
function workspaceAuth() {
  return {
    user: { id: "test-user-123", fullName: "Test User" },
    organization: {
      activeOrg: { id: workspaceId, name: "Presentation workspace" },
      memberships: [{ id: workspaceId }],
    },
  };
}

function mockFreePlan() {
  context.mocks.api(billingStatusContract.get, ({ respond }) => {
    return respond(200, {
      ...defaultBillingStatus(),
      ...billingPlanCapabilities("limited-free-1"),
      tier: "limited-free-1",
      credits: 500,
      hasSubscription: false,
      onboardingPaymentPending: false,
    });
  });
}
const presentationMode =
  "Presentation mode: produce new content as a presentation; handle questions and revision requests as asked.";

function button(name: string, container: ParentNode = document.body) {
  const found = queryAllByRoleFast("button", container).find((candidate) => {
    return (
      (candidate.getAttribute("aria-label") ??
        candidate.textContent?.trim()) === name
    );
  });
  if (!found) {
    throw new Error(`Expected button ${name}`);
  }
  return found;
}

async function selectPresentation() {
  const discovery = await screen.findByRole("group", {
    name: "Explore Okou capabilities",
  });
  click(button("Presentation", discovery));
  await screen.findByRole("combobox", { name: "Slide count" });
}

async function openChart() {
  await clickComposerAddMenuItem("Create");
  const types = await screen.findByRole("tablist", { name: "Create" });
  const chart = queryAllByRoleFast("tab", types).find((candidate) => {
    return candidate.textContent?.trim() === "Chart";
  });
  if (!chart) {
    throw new Error("Expected Chart type");
  }
  click(chart);
  return await screen.findByRole("region", { name: "Chart options" });
}

test.each([null, "html", "pptx"] as const)(
  "A topic-only brief with member preference %s keeps the Presentation intent and the eight-slide default",
  async (presentationFormat) => {
    context.mocks.data.userPreferences({ presentationFormat });
    const submission = captureTemplateSubmission(context);
    await setupPage({ context, path: "/" });
    const editor = await findComposerEditor();
    await selectPresentation();
    expect(
      screen.getByRole("combobox", { name: "Slide count" }),
    ).toHaveTextContent("8 slides");
    const prompt = "Q3 board update";
    await fill(editor, prompt);
    click(button("Send"));

    const { userMessage } = await submission.promise;
    expect(userMessage?.parts).toStrictEqual([
      { type: "additional_info", text: presentationMode },
      { type: "text", text: prompt },
    ]);
  },
);

test.each([
  {
    preference: null,
    initial: "Web slides",
    option: "PowerPoint",
    format: "pptx",
  },
  {
    preference: "pptx",
    initial: "PowerPoint",
    option: "Web slides",
    format: "html",
  },
] as const)(
  "The format dropdown attaches $format to the submitted message",
  async ({ preference, initial, option, format }) => {
    context.mocks.data.userPreferences({ presentationFormat: preference });
    const submission = captureTemplateSubmission(context);
    await setupPage({
      context,
      path: "/",
    });
    await selectPresentation();
    const trigger = await screen.findByRole("combobox", {
      name: "Output format",
    });
    await waitFor(() => {
      return expect(trigger).toHaveTextContent(initial);
    });
    click(trigger);
    await expect(
      screen.findByRole("option", { name: initial, selected: true }),
    ).resolves.toBeInTheDocument();
    click(screen.getByRole("option", { name: option }));
    await waitFor(() => {
      expect(trigger).toHaveTextContent(option);
    });
    const prompt = "Prepare the launch deck";
    await fill(await findComposerEditor(), prompt);
    click(button("Send"));
    expect((await submission.promise).userMessage?.parts).toStrictEqual([
      {
        type: "additional_info",
        text: `${presentationMode}\n\nUser-selected presentation format: ${format}`,
      },
      { type: "text", text: prompt },
    ]);
  },
);

test("A format switch overrides the saved preference on an attached presentation template", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const submission = captureTemplateSubmission(context);
  await setupPage({ context, path: "/" });
  await selectPresentation();
  await fill(await findComposerEditor(), "Prepare a launch deck");
  click(
    button(
      "Use template " + deck.title,
      screen.getByRole("group", { name: "Presentation templates" }),
    ),
  );
  const trigger = screen.getByRole("combobox", { name: "Output format" });
  await waitFor(() => {
    return expect(trigger).toHaveTextContent("PowerPoint");
  });
  click(trigger);
  click(screen.getByRole("option", { name: "Web slides" }));
  click(button("Send"));
  expect((await submission.promise).userMessage?.parts).toContainEqual({
    ...presentationPart(),
    template: {
      ...presentationPart().template,
      selection: {
        ...presentationPart().template.selection,
        outputFormat: "html",
      },
    },
  });
});

test("A template attached to a question keeps the question with mode context instead of a create instruction", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const submission = captureTemplateSubmission(context);
  await setupPage({ context, path: "/" });
  await selectPresentation();
  const prompt = "What prompt did you receive? Do not generate a presentation.";
  await fill(await findComposerEditor(), prompt);
  const shelf = screen.getByRole("group", { name: "Presentation templates" });
  click(button("Use template " + deck.title, shelf));
  click(button("Send"));

  expect((await submission.promise).userMessage?.parts).toStrictEqual([
    { type: "additional_info", text: presentationMode },
    { type: "text", text: prompt },
    presentationPart(),
  ]);
});

test.each([
  { option: "20–24 slides", setting: "20-24" },
  {
    option: "Auto",
    setting: "Auto (choose the number of slides based on the content)",
  },
])(
  "An explicit $option selection is included directly in the prompt",
  async ({ option, setting }) => {
    context.mocks.data.userPreferences({ presentationFormat: "pptx" });
    const submission = captureTemplateSubmission(context);
    await setupPage({ context, path: "/", auth: workspaceAuth() });
    await selectPresentation();
    click(screen.getByRole("combobox", { name: "Slide count" }));
    click(await screen.findByRole("option", { name: option }));
    await waitFor(() => {
      expect(
        screen.getByRole("combobox", { name: "Slide count" }),
      ).toHaveTextContent(option);
    });
    const prompt = "Prepare the launch deck";
    await fill(await findComposerEditor(), prompt);
    click(button("Send"));

    expect((await submission.promise).userMessage?.parts).toStrictEqual([
      {
        type: "additional_info",
        text: `${presentationMode}\nSlide count: ${setting}`,
      },
      { type: "text", text: prompt },
    ]);
  },
);

test.each([
  { label: "12–16 slides" },
  { label: "16–20 slides" },
  { label: "20–24 slides" },
])(
  "A free user selecting $label sees the plan dialog without losing the draft",
  async ({ label }) => {
    mockFreePlan();
    await setupPage({
      context,
      path: "/",
      host: "app.okou.ai",
      auth: workspaceAuth(),
    });
    await selectPresentation();
    const editor = await findComposerEditor();
    const prompt = "Prepare a 20-page launch deck";
    await fill(editor, prompt);
    const trigger = screen.getByRole("combobox", { name: "Slide count" });
    click(trigger);
    click(await screen.findByRole("option", { name: "8–12 slides" }));
    click(trigger);
    const restricted = await screen.findByRole("option", {
      name: `${label} Pro`,
    });
    expect(
      screen.queryByRole("dialog", { name: "Choose a plan" }),
    ).not.toBeInTheDocument();

    click(restricted);
    const plans = await screen.findByRole("dialog", { name: "Choose a plan" });
    click(button("Close", plans));
    await waitFor(() => {
      expect(plans).not.toBeInTheDocument();
    });
    expect(trigger).toHaveTextContent("8–12 slides");
    expect(editor).toHaveTextContent(prompt);
    click(trigger);
    click(await screen.findByRole("option", { name: "Auto" }));
    expect(trigger).toHaveTextContent("Auto");
  },
);

test("Returning from the slide count upgrade restores the unsent draft and previous range", async () => {
  mockFreePlan();
  context.mocks.data.org({
    id: workspaceId,
    name: "Presentation workspace",
    role: "admin",
  });
  context.mocks.api(billingUsagePackCatalogContract.get, ({ respond }) => {
    return respond(200, {
      teamBasePriceUsd: 160,
      usagePacks: [
        {
          usagePackUsd: 20,
          priceUsd: 20,
          purchasedCredits: 2000,
          bonusCredits: 200,
          totalCredits: 2200,
        },
      ],
    });
  });
  let draftUserMessage: ComposerDraftRequest["draftUserMessage"] = null;
  let draftSync: {
    epoch: number;
    revision: number;
    ydoc: string;
    signature: string;
  } = { ...DEFAULT_DRAFT_SYNC };
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, {
      ...readStoredDraftMessage(draftUserMessage),
      draftAttachments: null,
      sync: draftSync,
    });
  });
  context.mocks.api(composerDraftContract.sync, ({ body, respond }) => {
    draftUserMessage = body.draftUserMessage;
    const receipt = nextDraftReceipt(body.sync, body.sent);
    draftSync = receipt.sync;
    return respond(200, receipt);
  });
  const checkoutUrl = "https://checkout.stripe.com/c/pay/presentation-test";
  let cancelUrl: URL | undefined;
  context.mocks.api(
    billingUsagePackCheckoutContract.create,
    ({ body, respond }) => {
      cancelUrl = new URL(body.cancelUrl);
      expect(cancelUrl.searchParams.get("billing_entry_point")).toBe(
        "presentation_slide_count",
      );
      return respond(200, { url: checkoutUrl });
    },
  );
  const original = createTestRuntime(context);
  const host = "app.okou.ai";
  const auth = workspaceAuth();
  await setupPage({ context: original, path: "/", host, auth });
  await selectPresentation();
  const prompt = "Prepare the product launch deck";
  await fill(await findComposerEditor(), prompt);
  await waitFor(() => {
    expect(draftUserMessage).toMatchObject({
      parts: [{ type: "text", text: prompt }],
    });
  });

  const count = screen.getByRole("combobox", { name: "Slide count" });
  click(count);
  click(await screen.findByRole("option", { name: "8–12 slides" }));
  click(count);
  click(await screen.findByRole("option", { name: "12–16 slides Pro" }));

  const plans = await screen.findByRole("dialog", { name: "Choose a plan" });
  const pro = await within(plans).findByRole("article", { name: "Pro plan" });
  click(button("Start with Pro", pro));
  const summary = await within(plans).findByRole("region", {
    name: "Order summary",
  });
  const checkout = button("Upgrade to Pro", summary);
  await waitFor(() => {
    expect(checkout).toBeEnabled();
  });
  click(checkout);
  await waitFor(() => {
    expect(window.location.href).toBe(checkoutUrl);
  });
  if (!cancelUrl) {
    throw new Error("Expected a Stripe cancellation URL");
  }

  // A redirect replaces the page while the browser keeps its session storage.
  cleanup();
  await setupPage({
    context: createTestRuntime(context),
    path: `${cancelUrl.pathname}${cancelUrl.search}`,
    host,
    auth,
  });
  await expect(
    screen.findByRole("combobox", { name: "Slide count" }),
  ).resolves.toHaveTextContent("8–12 slides");
  await expect(findComposerEditor()).resolves.toHaveTextContent(prompt);
  expect(
    screen.queryByRole("dialog", { name: "Choose a plan" }),
  ).not.toBeInTheDocument();
  original.dispose();
});

test.each(["html", "pptx"] as const)(
  "A restored explicit %s template selection keeps its format when sent",
  async (outputFormat) => {
    context.mocks.data.userPreferences({
      presentationFormat: outputFormat === "html" ? "pptx" : "html",
    });
    const part = presentationPart();
    const explicit = {
      ...part,
      template: {
        ...part.template,
        selection: { ...part.template.selection, outputFormat },
      },
    };
    const prompt = "Prepare the quarterly deck";
    context.mocks.api(composerDraftContract.get, ({ respond }) => {
      const draft = {
        draftUserMessage: {
          version: 1 as const,
          parts: [explicit, { type: "text" as const, text: prompt }],
        },
        draftAttachments: null,
      };
      return respond(200, { ...draft, sync: draftSyncFor(draft) });
    });
    const submission = captureTemplateSubmission(context);
    await setupPage({ context, path: "/" });
    const editor = await findComposerEditor();
    await waitFor(() => {
      expect(editor).toHaveTextContent(deck.title);
    });
    await selectPresentation();
    click(button("Send"));
    expect((await submission.promise).userMessage?.parts).toStrictEqual([
      { type: "additional_info", text: presentationMode },
      explicit,
      { type: "text", text: prompt },
    ]);
  },
);

test("A restored feedback template keeps its explicit format with a different member default", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const part = presentationPart();
  const feedback = {
    type: "feedback" as const,
    quote: "Revise the launch deck.",
    note: [
      { type: "text" as const, text: "Use " },
      {
        ...part,
        template: {
          ...part.template,
          selection: {
            ...part.template.selection,
            outputFormat: "html" as const,
          },
        },
      },
      { type: "text" as const, text: " for this revision." },
    ],
  };
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    const draft = {
      draftUserMessage: { version: 1 as const, parts: [feedback] },
      draftAttachments: null,
    };
    return respond(200, { ...draft, sync: draftSyncFor(draft) });
  });
  const submission = captureTemplateSubmission(context);
  await setupPage({ context, path: "/" });
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor).toHaveTextContent(feedback.quote);
  });
  await selectPresentation();
  click(button("Send"));
  expect((await submission.promise).userMessage?.parts).toContainEqual(
    feedback,
  );
});

test.each(["html", "pptx"] as const)(
  "Chart presentation output preserves the selected category and chart with a saved %s default",
  async (presentationFormat) => {
    context.mocks.data.userPreferences({ presentationFormat });
    const submission = captureTemplateSubmission(context);
    await setupPage({ context, path: "/" });
    const editor = await findComposerEditor();
    const chart = await openChart();
    const outputs = within(chart).getByRole("group", { name: "Output format" });
    click(button("Presentation", outputs));
    click(button("Bar chart", chart));
    const prompt = "Explain our quarterly results";
    await fill(editor, prompt);
    click(button("Send"));
    const { userMessage } = await submission.promise;
    expect(userMessage?.parts).toStrictEqual([
      {
        type: "additional_info",
        text: [
          "# Visualization",
          "The user wants a visualized result for this run.",
          "- Preferred output format: presentation",
          "- Preferred chart types: bar",
          "Chart selections are preferences, not requirements. Never invent or alter data to force a preferred chart; use another suitable visual treatment when the data does not support one.",
          "Where this run's message asks for a different output or visual treatment, the message wins.",
          "",
          "# Visualization Selection",
          "These are the preferences the user explicitly selected in the composer:",
          "- User-selected output format: presentation",
          "- User-selected chart types: bar",
        ].join("\n"),
      },
      { type: "text", text: prompt },
    ]);
  },
);

test.each(["Website", "Report"] as const)(
  "A saved presentation default preserves the Chart %s output choice",
  async (output) => {
    context.mocks.data.userPreferences({ presentationFormat: "pptx" });
    const submission = captureTemplateSubmission(context);
    await setupPage({ context, path: "/" });
    const editor = await findComposerEditor();
    const chart = await openChart();
    const outputs = within(chart).getByRole("group", { name: "Output format" });
    click(button(output, outputs));
    expect(button(output, outputs)).toHaveAttribute("aria-pressed", "true");
    await fill(editor, "Make a dashboard");
    click(button("Send"));
    const instructions = (await submission.promise).userMessage?.parts.find(
      (part) => {
        return part.type === "additional_info";
      },
    );
    expect(instructions?.text).toContain(
      `- Preferred output format: ${output.toLowerCase()}`,
    );
    expect(instructions?.text).toContain(
      `- User-selected output format: ${output.toLowerCase()}`,
    );
  },
);

test("An untagged message submits only the user's request with a saved presentation default", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const submission = captureTemplateSubmission(context);
  await setupPage({ context, path: "/" });
  const prompt = "哈哈哈";
  await fill(await findComposerEditor(), prompt);
  click(button("Send"));
  const body = await submission.promise;
  expect(body.userMessage?.parts).toStrictEqual([
    { type: "text", text: prompt },
  ]);
  expect(body.prompt).toBe(prompt);
});

test("A chosen template keeps its slide range with a saved presentation format", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const submission = captureTemplateSubmission(context);
  await setupPage({
    context,
    path: "/",
  });
  await selectPresentation();
  click(screen.getByRole("combobox", { name: "Slide count" }));
  click(await screen.findByRole("option", { name: "8–12 slides" }));
  const text = "Prepare the intertidal field report";
  await fill(await findComposerEditor(), text);
  const shelf = screen.getByRole("group", { name: "Presentation templates" });
  click(button("Use template " + deck.title, shelf));
  click(button("Send"));
  const parts = (await submission.promise).userMessage?.parts;
  expect(parts).toContainEqual({ type: "text", text });
  expect(
    parts?.find((part) => {
      return part.type === "template";
    }),
  ).toStrictEqual(presentationPart());
  expect(parts).toContainEqual({
    type: "additional_info",
    text: `${presentationMode}\nSlide count: 8-12`,
  });
});
