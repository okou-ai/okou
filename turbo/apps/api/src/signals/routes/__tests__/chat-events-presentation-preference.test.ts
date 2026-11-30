import { randomUUID } from "node:crypto";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import {
  isPresentationPreferenceContext,
  presentationPreferenceContextPart,
  readPresentationPreferenceContext,
} from "@okouai/api-contracts/contracts/presentation-preference-context";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "@okouai/core";
import { describe, expect, it } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { featureSwitchesRoutes } from "../feature-switches";
import { chatEventDisplayText } from "./helpers/chat-event";
import {
  createChatEventsFixture,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { createRouteMocks } from "./helpers/route-test";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";

const context = testContext();
const mocks = createRouteMocks(context);
const {
  api,
  chat,
  misc,
  entitledNativeChatActor,
  sendChatRun,
  queueChatRun,
  runExecution,
  completeChatRunOk,
  failChatRun,
  waitForRunStatus,
  cancelAndCompleteChatRun,
} = createChatEventsFixture(context);

type ChatActor = Parameters<typeof sendChatRun>[0];
type PresentationFormat = "html" | "pptx";

async function setPresentationPreferenceEnabled(
  actor: ChatActor,
  enabled: boolean,
) {
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  const response = await accept(
    setupApp({ context, routes: featureSwitchesRoutes })(
      featureSwitchesContract,
    ).update({
      headers: { authorization: "Bearer clerk-session" },
      body: {
        switches: { [FeatureSwitchKey.PresentationOutputFormat]: enabled },
      },
    }),
    [200],
  );
  expect(response.body.effectiveSwitches).toMatchObject({
    [FeatureSwitchKey.PresentationOutputFormat]: enabled,
  });
}

async function savePresentationPreference(
  actor: ChatActor,
  presentationFormat: PresentationFormat,
) {
  const response = await misc.updatePreferences(
    actor,
    { presentationFormat },
    [200],
  );
  expect(response.body.presentationFormat).toBe(presentationFormat);
}

async function presentationActor(format?: PresentationFormat) {
  const { actor } = await entitledNativeChatActor();
  await setPresentationPreferenceEnabled(actor, true);
  if (format !== undefined) {
    await savePresentationPreference(actor, format);
  }
  return actor;
}

async function acceptedInput(
  actor: ChatActor,
  threadId: string,
  clientEventId: string,
) {
  const { events } = await chat.listThreadEvents(actor, threadId);
  const event = events.find((candidate) => {
    return candidate.id === clientEventId;
  });
  if (event?.eventType !== "input.prompt") {
    throw new Error("Expected the accepted input in the public event stream");
  }
  return event;
}

const PREFERENCE_HEADING = "# Presentation Output Preference";

function composerSlideDefaults(slideCount: string) {
  return [
    "# Presentation Generation Defaults",
    "The user set these for presentations generated in this run:",
    `- Slide count: ${slideCount}`,
    "Where this run's message asks for a different slide count, the message wins.",
  ].join("\n");
}

function systemSlideDefaults(slideCount: string) {
  return [
    "# Presentation Generation Defaults",
    `- Slide count: ${slideCount}`,
    "This setting applies only when the user's message requests a new presentation; it does not request generation or override an explicit slide count.",
  ].join("\n");
}

function presentationMessage(prompt: string, slideCount: string) {
  return {
    version: 1 as const,
    parts: [
      {
        type: "additional_info" as const,
        text: composerSlideDefaults(slideCount),
      },
      { type: "text" as const, text: prompt },
    ],
  };
}

function savedDefault(format: PresentationFormat | null) {
  const label =
    format === null
      ? "unset"
      : format === "pptx"
        ? "PPTX (PowerPoint)"
        : "HTML (web slides)";
  return `${PREFERENCE_HEADING}\nThis input's saved default: ${label}.`;
}

/** A Run states its input's frozen default once, system-side, never as user text. */
function expectRunPreference(
  execution: RunnerExecutionInput,
  format: PresentationFormat | null,
) {
  expect(execution.prompt).not.toContain(PREFERENCE_HEADING);
  expect(execution.appendSystemPrompt).toContain(
    `${savedDefault(format)} Later inputs in this Run restate it only when it changes.`,
  );
  expect(execution.appendSystemPrompt).not.toContain(
    "Okou presentation preference v1:",
  );
}

describe("accepted chat input presentation preference snapshots", () => {
  it("captures a saved PPTX default for an untagged input without changing visible text", async () => {
    const actor = await presentationActor("pptx");
    const clientEventId = randomUUID();
    const prompt = "Prepare a quarterly presentation";
    const run = await sendChatRun(actor, { clientEventId, prompt });

    const input = await acceptedInput(actor, run.threadId, clientEventId);
    expect(readPresentationPreferenceContext(input.userMessage)).toStrictEqual({
      format: "pptx",
    });
    expect(chatEventDisplayText(input)).toBe(prompt);
    const execution = await api.executionInput(run.runId);
    expectRunPreference(execution, "pptx");
    expect(execution.prompt).toBe(prompt);
    await cancelAndCompleteChatRun(actor, run.runId);
  });

  it("resolves style-only templates from the input default while preserving explicit feedback formats and stored selections", async () => {
    const actor = await presentationActor("pptx");
    const item = PRESENTATION_TEMPLATE_PICKER_ITEMS[0]!;
    const styleOnly = {
      type: "template" as const,
      titleSnapshot: item.title,
      template: {
        type: "presentation" as const,
        selection: {
          templateId: item.templateId,
          colorSystemId: item.colorSystemId,
        },
      },
    };
    const clientEventId = randomUUID();
    const run = await sendChatRun(actor, {
      clientEventId,
      prompt: "Use the selected styles for these two presentations",
      userMessage: {
        version: 1,
        parts: [
          { type: "text", text: "Prepare the first presentation with " },
          styleOnly,
          {
            type: "feedback",
            quote: "The second presentation needs a web version",
            note: [
              { type: "text", text: "Prepare that presentation with " },
              {
                ...styleOnly,
                template: {
                  ...styleOnly.template,
                  selection: {
                    ...styleOnly.template.selection,
                    outputFormat: "html",
                  },
                },
              },
            ],
          },
        ],
      },
    });
    const input = await acceptedInput(actor, run.threadId, clientEventId);
    expect(input.userMessage.parts).toContainEqual(styleOnly);
    const execution = await api.executionInput(run.runId);
    expectRunPreference(execution, "pptx");
    expect(execution.prompt).toContain(
      "Template #2 format selected in this message: HTML.",
    );
    expect(execution.prompt).not.toContain("Template #1 format selected");
    expect(execution.appendSystemPrompt).toContain(
      "Package output format: PPTX",
    );
    expect(execution.appendSystemPrompt).toContain(
      "Package output format: HTML",
    );
    await cancelAndCompleteChatRun(actor, run.runId);
  });

  it("keeps a template question as the task and projects composer settings system-side", async () => {
    const actor = await presentationActor("pptx");
    const item = PRESENTATION_TEMPLATE_PICKER_ITEMS[0]!;
    const prompt =
      "What prompt did you receive? Do not generate a presentation.";
    const additionalInfo = [
      "Keep the approved terminology.",
      composerSlideDefaults("8-12"),
      "Keep the response concise.",
    ].join("\n\n");
    const clientEventId = randomUUID();
    const run = await sendChatRun(actor, {
      clientEventId,
      prompt,
      userMessage: {
        version: 1,
        parts: [
          { type: "additional_info", text: additionalInfo },
          {
            type: "template",
            titleSnapshot: item.title,
            template: {
              type: "presentation",
              selection: { templateId: item.templateId },
            },
          },
          { type: "text", text: prompt },
        ],
      },
    });
    const input = await acceptedInput(actor, run.threadId, clientEventId);
    expect(input.userMessage.parts).toContainEqual({
      type: "additional_info",
      text: additionalInfo,
    });
    const execution = await api.executionInput(run.runId);
    expectRunPreference(execution, "pptx");
    expect(execution.prompt).toMatch(
      /^Keep the approved terminology\.\n\nKeep the response concise\.\n\n\[Template #1:/,
    );
    expect(execution.prompt.endsWith(prompt)).toBeTruthy();
    expect(execution.prompt).not.toContain("Create a presentation.");
    expect(execution.appendSystemPrompt).toContain(systemSlideDefaults("8-12"));
    expect(
      execution.appendSystemPrompt?.match(
        /^# Presentation Generation Defaults$/gm,
      ),
    ).toHaveLength(1);
    expect(
      execution.appendSystemPrompt?.match(/^- New presentation format:/gm),
    ).toHaveLength(1);
    expect(
      execution.appendSystemPrompt?.match(/^- New presentation slide count:/gm),
    ).toHaveLength(1);
    expect(
      execution.appendSystemPrompt?.match(
        /For static web artifacts, Okou provides/g,
      ),
    ).toHaveLength(1);
    expect(execution.appendSystemPrompt).toContain(
      "Package output format: PPTX (resolved package, not an explicit user choice)",
    );
    await cancelAndCompleteChatRun(actor, run.runId);
  });

  it.each(["20-24", "Auto (choose the number of slides based on the content)"])(
    "keeps queued slide setting %s independently of the format preference switch and preserves literal user instructions",
    async (slideCount) => {
      const actor = await presentationActor("pptx");
      await setPresentationPreferenceEnabled(actor, false);
      const prompt = "Create a presentation. Use 15 HTML slides for this one.";
      const queued = await queueChatRun(actor, {
        prompt,
        userMessage: presentationMessage(prompt, slideCount),
      });
      const launched = await queued.launch();
      const execution = await api.executionInput(launched.runId);
      expect(execution.prompt).toBe(prompt);
      expect(execution.appendSystemPrompt).toContain(
        systemSlideDefaults(slideCount),
      );
      expect(execution.appendSystemPrompt).not.toContain(PREFERENCE_HEADING);
      await cancelAndCompleteChatRun(actor, launched.runId);
    },
  );

  it("changes and clears per-input slide settings while steering with an unchanged saved format", async () => {
    const actor = await presentationActor("pptx");
    const prompt = "Prepare the first deck";
    const active = await sendChatRun(actor, {
      prompt,
      userMessage: presentationMessage(prompt, "8-12"),
    });
    const { execution, sandboxHeaders } = await runExecution(active.runId);
    expect(execution.appendSystemPrompt).toContain(systemSlideDefaults("8-12"));
    const run = await api.readRun(actor, active.runId);
    if (!run.startedAt) {
      throw new Error("Expected a running presentation task");
    }
    mockNow(Date.parse(run.startedAt) + 115 * 60 * 1000);
    await createWebhookCallbackApi(context).requestAgentHeartbeat(
      { runId: active.runId },
      sandboxHeaders,
      [200],
    );
    await flushWaitUntilForTest();
    const budget = await api.nextSteerableInput(
      execution.sandboxToken,
      active.runId,
    );
    const budgetEvent = (
      await chat.listThreadEvents(actor, active.threadId)
    ).events.find((event) => {
      return event.id === budget.input?.eventId;
    });
    if (budgetEvent?.eventType !== "input.budget") {
      throw new Error("Expected the run's time-budget warning");
    }
    expect(budget.input?.prompt).toBe(chatEventDisplayText(budgetEvent));
    await api.declareSteeredInput(
      execution.sandboxToken,
      active.runId,
      budgetEvent.id,
    );

    const steer = async (text: string, slideCount?: string) => {
      const eventId = randomUUID();
      await chat.requestSendEvent(
        actor,
        {
          threadId: active.threadId,
          clientEventId: eventId,
          prompt: text,
          ...(slideCount === undefined
            ? {}
            : { userMessage: presentationMessage(text, slideCount) }),
        },
        [201],
      );
      const { input } = await api.nextSteerableInput(
        execution.sandboxToken,
        active.runId,
      );
      expect(input?.eventId).toBe(eventId);
      await api.declareSteeredInput(
        execution.sandboxToken,
        active.runId,
        eventId,
      );
      return input?.prompt;
    };

    await expect(steer("Keep the current range", "8-12")).resolves.toBe(
      "Keep the current range",
    );
    await expect(steer("Prepare a longer deck", "20-24")).resolves.toBe(
      `${systemSlideDefaults("20-24")}\n\nPrepare a longer deck`,
    );
    await expect(steer("Answer a question instead")).resolves.toContain(
      "This input has no slide-count setting; do not inherit a previous input's setting.",
    );
    await expect(steer("Continue the discussion")).resolves.toBe(
      "Continue the discussion",
    );
    await cancelAndCompleteChatRun(actor, active.runId);
  });

  it("freezes a queued HTML default through dispatch and captures changed preferences on a later input", async () => {
    const actor = await presentationActor("html");
    const clientEventId = randomUUID();
    const queued = await queueChatRun(actor, {
      clientEventId,
      prompt: "Build the accepted presentation",
    });
    const input = await acceptedInput(
      actor,
      queued.blocker.threadId,
      clientEventId,
    );
    expect(readPresentationPreferenceContext(input.userMessage)).toStrictEqual({
      format: "html",
    });

    await savePresentationPreference(actor, "pptx");
    await setPresentationPreferenceEnabled(actor, false);
    const launched = await queued.launch();
    const { execution, sandboxHeaders } = await runExecution(launched.runId);
    expectRunPreference(execution, "html");
    expect(
      readPresentationPreferenceContext(
        (await acceptedInput(actor, launched.threadId, clientEventId))
          .userMessage,
      ),
    ).toStrictEqual({ format: "html" });
    await completeChatRunOk(launched.runId, sandboxHeaders);
    await waitForRunStatus(actor, launched.runId, "completed");
    await setPresentationPreferenceEnabled(actor, true);

    const nextEventId = randomUUID();
    const next = await sendChatRun(actor, {
      threadId: launched.threadId,
      clientEventId: nextEventId,
      prompt: "Prepare another presentation",
    });
    const nextInput = await acceptedInput(actor, next.threadId, nextEventId);
    expect(
      readPresentationPreferenceContext(nextInput.userMessage),
    ).toStrictEqual({
      format: "pptx",
    });
    expectRunPreference(await api.executionInput(next.runId), "pptx");
    await cancelAndCompleteChatRun(actor, next.runId);
  });

  it("freezes an unchosen default as null instead of adopting a preference saved before launch", async () => {
    const actor = await presentationActor();
    const clientEventId = randomUUID();
    const prompt = "Prepare a presentation with no saved default";
    const queued = await queueChatRun(actor, { clientEventId, prompt });
    const input = await acceptedInput(
      actor,
      queued.blocker.threadId,
      clientEventId,
    );
    expect(readPresentationPreferenceContext(input.userMessage)).toStrictEqual({
      format: null,
    });
    expect(chatEventDisplayText(input)).toBe(prompt);

    await savePresentationPreference(actor, "pptx");
    const launched = await queued.launch();
    const execution = await api.executionInput(launched.runId);
    expect(execution.prompt).toBe(prompt);
    expectRunPreference(execution, null);
    expect(execution.appendSystemPrompt).not.toContain(savedDefault("pptx"));
    await cancelAndCompleteChatRun(actor, launched.runId);
  });

  it("keeps the first accepted clientEventId snapshot across concurrent sends, retries, and steering", async () => {
    const actor = await presentationActor("html");
    const active = await sendChatRun(actor, { prompt: "Start the active run" });
    const { execution } = await runExecution(active.runId);
    expectRunPreference(execution, "html");
    const clientEventId = randomUUID();
    const firstTexts = ["First incoming copy", "Second incoming copy"];
    await Promise.all(
      firstTexts.map((prompt) => {
        return chat.requestSendEvent(
          actor,
          { threadId: active.threadId, clientEventId, prompt },
          [201],
        );
      }),
    );
    const first = await acceptedInput(actor, active.threadId, clientEventId);
    expect(firstTexts).toContain(chatEventDisplayText(first));
    expect(readPresentationPreferenceContext(first.userMessage)).toStrictEqual({
      format: "html",
    });

    await savePresentationPreference(actor, "pptx");
    await chat.requestSendEvent(
      actor,
      {
        threadId: active.threadId,
        clientEventId,
        prompt: "A retry must not replace the winner",
      },
      [201],
    );
    const afterRetry = await chat.listThreadEvents(actor, active.threadId);
    expect(
      afterRetry.events.filter((event) => {
        return event.id === clientEventId;
      }),
    ).toStrictEqual([first]);
    const steered = await api.nextSteerableInput(
      execution.sandboxToken,
      active.runId,
    );
    expect(steered.input?.eventId).toBe(clientEventId);
    // The Run already states this HTML default, so steering carries only text.
    expect(steered.input?.prompt).toBe(chatEventDisplayText(first));
    await expect(
      api.nextSteerableInput(execution.sandboxToken, active.runId),
    ).resolves.toStrictEqual(steered);
    await api.declareSteeredInput(
      execution.sandboxToken,
      active.runId,
      clientEventId,
    );

    const steerNewInput = async (prompt: string) => {
      const eventId = randomUUID();
      await chat.requestSendEvent(
        actor,
        { threadId: active.threadId, clientEventId: eventId, prompt },
        [201],
      );
      const { input } = await api.nextSteerableInput(
        execution.sandboxToken,
        active.runId,
      );
      expect(input?.eventId).toBe(eventId);
      await api.declareSteeredInput(
        execution.sandboxToken,
        active.runId,
        eventId,
      );
      return input?.prompt;
    };
    await expect(
      steerNewInput("A new input sees the changed preference"),
    ).resolves.toBe(
      `${savedDefault("pptx")}\n\nA new input sees the changed preference`,
    );
    await expect(
      steerNewInput("An unchanged default is not repeated"),
    ).resolves.toBe("An unchanged default is not repeated");
    // Compared with the input consumed last, not the Run's first input.
    await savePresentationPreference(actor, "html");
    await expect(steerNewInput("A reverted default is restated")).resolves.toBe(
      `${savedDefault("html")}\n\nA reverted default is restated`,
    );
    await cancelAndCompleteChatRun(actor, active.runId);
  });

  it.each(["failed", "cancelled"] as const)(
    "recovers each original input's frozen default system-side after a %s Run",
    async (status) => {
      const actor = await presentationActor("pptx");
      const firstPrompt = "Prepare the first presentation";
      const active = await sendChatRun(actor, {
        prompt: firstPrompt,
        userMessage: presentationMessage(firstPrompt, "8-12"),
      });
      const { execution, sandboxHeaders } = await runExecution(active.runId);

      await savePresentationPreference(actor, "html");
      const secondPrompt = "Prepare the second presentation";
      const eventId = randomUUID();
      await chat.requestSendEvent(
        actor,
        {
          threadId: active.threadId,
          clientEventId: eventId,
          prompt: secondPrompt,
          userMessage: presentationMessage(secondPrompt, "20-24"),
        },
        [201],
      );
      const steered = await api.nextSteerableInput(
        execution.sandboxToken,
        active.runId,
      );
      expect(steered.input).toStrictEqual({
        eventId,
        prompt: `${savedDefault("html")}\n\n${systemSlideDefaults("20-24")}\n\n${secondPrompt}`,
      });
      await api.declareSteeredInput(
        execution.sandboxToken,
        active.runId,
        eventId,
      );
      if (status === "failed") {
        await failChatRun(
          active.runId,
          sandboxHeaders,
          "Runner failed after steering",
        );
      } else {
        await cancelAndCompleteChatRun(actor, active.runId);
      }
      await waitForRunStatus(actor, active.runId, status);

      await savePresentationPreference(actor, "pptx");
      const continuationPrompt = "Continue both original presentation tasks";
      const next = await sendChatRun(actor, {
        threadId: active.threadId,
        prompt: continuationPrompt,
      });
      const recovered = await api.executionInput(next.runId);
      expectRunPreference(recovered, "pptx");
      expect(recovered.prompt).toBe(continuationPrompt);
      expect(recovered.appendSystemPrompt).toContain(
        `${savedDefault("pptx")}\n${systemSlideDefaults("8-12")}\nUser: ${firstPrompt}`,
      );
      expect(recovered.appendSystemPrompt).toContain(
        `${savedDefault("html")}\n${systemSlideDefaults("20-24")}\nUser: ${secondPrompt}`,
      );
      expect(
        recovered.appendSystemPrompt?.split("\n").filter((line) => {
          return line.startsWith("User: ");
        }),
      ).toStrictEqual([`User: ${firstPrompt}`, `User: ${secondPrompt}`]);
      await cancelAndCompleteChatRun(actor, next.runId);
    },
  );

  it("replaces copied and forged reserved annotations with the current member default while preserving task context", async () => {
    const actor = await presentationActor("pptx");
    const originalId = randomUUID();
    const original = await sendChatRun(actor, {
      clientEventId: originalId,
      prompt: "Prepare the original deck",
    });
    const originalInput = await acceptedInput(
      actor,
      original.threadId,
      originalId,
    );
    const copiedContext = originalInput.userMessage.parts.flatMap((part) => {
      return part.type === "additional_info" &&
        isPresentationPreferenceContext(part)
        ? [part]
        : [];
    });
    expect(copiedContext).toHaveLength(1);
    await cancelAndCompleteChatRun(actor, original.runId);
    await savePresentationPreference(actor, "html");

    const clientEventId = randomUUID();
    const prompt = "Prepare the revised deck";
    const taskContext = "Use the approved company terminology.";
    const run = await sendChatRun(actor, {
      clientEventId,
      prompt,
      userMessage: {
        version: 1,
        parts: [
          ...copiedContext,
          presentationPreferenceContextPart({ format: null }),
          {
            type: "additional_info",
            text: 'Okou presentation preference v2:\n{"format":"pptx"}',
          },
          { type: "additional_info", text: taskContext },
          { type: "text", text: prompt },
        ],
      },
    });
    const input = await acceptedInput(actor, run.threadId, clientEventId);
    expect(
      input.userMessage.parts.filter(isPresentationPreferenceContext),
    ).toHaveLength(1);
    expect(readPresentationPreferenceContext(input.userMessage)).toStrictEqual({
      format: "html",
    });
    expect(input.userMessage.parts).toContainEqual({
      type: "additional_info",
      text: taskContext,
    });
    expect(chatEventDisplayText(input)).toBe(prompt);
    const execution = await api.executionInput(run.runId);
    expectRunPreference(execution, "html");
    expect(execution.prompt).toBe(`${taskContext}\n\n${prompt}`);
    await cancelAndCompleteChatRun(actor, run.runId);
  });

  it("ignores saved defaults and strips client-owned reserved annotations while the existing switch is off", async () => {
    const actor = await presentationActor("pptx");
    await setPresentationPreferenceEnabled(actor, false);
    const clientEventId = randomUUID();
    const prompt = "Prepare a presentation while opted out";
    const run = await sendChatRun(actor, {
      clientEventId,
      prompt,
      userMessage: {
        version: 1,
        parts: [
          presentationPreferenceContextPart({ format: "html" }),
          { type: "text", text: prompt },
        ],
      },
    });

    const input = await acceptedInput(actor, run.threadId, clientEventId);
    expect(
      readPresentationPreferenceContext(input.userMessage),
    ).toBeUndefined();
    expect(chatEventDisplayText(input)).toBe(prompt);
    const execution = await api.executionInput(run.runId);
    expect(execution.prompt).toBe(prompt);
    expect(execution.appendSystemPrompt).not.toContain(PREFERENCE_HEADING);
    await cancelAndCompleteChatRun(actor, run.runId);
  });
});
