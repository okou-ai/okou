// @vitest-environment-options {"url":"https://app.okou.ai"}
import { screen, waitFor, within } from "@testing-library/react";
import { beforeEach, expect, test } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import type { PresentationInspection } from "@okouai/api-contracts/contracts/presentation-inspection";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { setMockFeatureSwitches } from "../../../mocks/handlers/api-feature-switches.helpers.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { publicArtifactUrl } from "./chat-attachment-test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findButton,
  findEnabledButton,
  findLink,
  findWorkHistoryToggle,
  promptEvent,
  queryButton,
  RUN_PATH,
  sendText,
} from "./chat-run-test-fixtures.ts";
import { mockThreadFollowups } from "./chat-test-helpers.ts";

const context = testContext();
beforeEach(() => {
  context.mocks.posthog();
});
const staffOrgId = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";
const { installRunChat } = createChatRunFixtures(context);
const firstRunId = "fb2e1767-b285-4019-9a5b-a24d88d78c5a";
const secondRunId = "e9ca7317-f05b-452e-a181-66cbedf40c25";
const answer = "Your editable PowerPoint is ready.";
const deckLink = `[Download presentation](${publicArtifactUrl("deck.pptx")})`;
const deliveredAnswer = `${answer}\n\n${deckLink}`;
const labels = [
  "Add speaker notes",
  "Add animations",
  "Convert to video",
] as const;

function expectedPrompt(label: string) {
  return label === "Convert to video"
    ? "Turn this PPTX into a narrated video. Do not generate subtitles or captions unless I explicitly ask for them. Use the language I specified for narration or, if I didn’t specify one, the language of our conversation so far. Check the speaker notes and this chat for a usable script. If you find one, use it for the narration and sync each slide to it. Otherwise, ask if I want you to write a slide-by-slide script and wait for me to approve it before making the video."
    : label;
}

function staffAuth() {
  return {
    user: { id: "test-user-123", fullName: "Test User" },
    organization: {
      activeOrg: { id: staffOrgId, name: "Lab workspace" },
      memberships: [{ id: staffOrgId }],
    },
  };
}

const askEventId = "5c7d2e10-3b4f-4a8e-9d61-2f0e8c4b7a93";
const secondAskEventId = "8b1f4c2a-6d3e-4f7a-9c05-1e2d3f4a5b6c";

/** The thread's own follow-up for the completed input `userEventId`. */
function mockGeneralFollowup(userEventId = askEventId) {
  mockThreadFollowups(context, {
    [userEventId]: { kind: "talk", prompt: "Create a handout" },
  });
}

function firstTurn(text = deliveredAnswer) {
  return [
    promptEvent({
      id: askEventId,
      seqId: 1,
      runId: firstRunId,
      text: "Make a presentation.",
    }),
    assistantEvent({ id: "reply", seqId: 2, runId: firstRunId, text }),
    completedEvent({ id: "done", seqId: 3, runId: firstRunId }),
  ];
}

async function openPresentation() {
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: true,
  });
  installRunChat({ chatEvents: firstTurn() });
  await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
  return screen.findByRole("group", { name: "Keep going" });
}

test("offers one ordered suggestion row from the final PPTX links", async () => {
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: true,
  });
  const links = `[Download presentation](${publicArtifactUrl("deck.PPTX")}?download=1#slides)\n\n[Alternate presentation](${publicArtifactUrl("alternate.PPTX")})`;
  installRunChat({ chatEvents: firstTurn(`${answer}\n\n${links}`) });
  mockGeneralFollowup();
  await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
  const body = await screen.findByText(answer);
  const footer = await screen.findByRole("group", { name: "Keep going" });
  expect(body.closest('[data-role="assistant"]')).toContainElement(footer);
  expect(
    body.compareDocumentPosition(footer) & Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  expect(
    queryAllByRoleFast("button", footer).map((button) => {
      return button.textContent?.trim();
    }),
  ).toStrictEqual(labels);
  expect(screen.getAllByRole("group", { name: "Keep going" })).toHaveLength(1);
});

test.each([
  {
    name: "notes on any slide",
    notes: true,
    animations: false,
    expected: [labels[1], labels[2]],
    expectedActions: ["animation", "video"],
  },
  {
    name: "element animations",
    notes: false,
    animations: true,
    expected: [labels[0], labels[2]],
    expectedActions: ["notes", "video"],
  },
  {
    name: "notes and element animations",
    notes: true,
    animations: true,
    expected: [labels[2]],
    expectedActions: ["video"],
  },
  {
    name: "neither notes nor element animations",
    notes: false,
    animations: false,
    expected: [...labels],
    expectedActions: ["notes", "animation", "video"],
  },
])(
  "offers only the remaining actions for a PPTX with $name",
  async ({ notes, animations, expected, expectedActions }) => {
    const analytics = context.mocks.posthog();
    setMockFeatureSwitches({
      [FeatureSwitchKey.PresentationDeliveryActions]: true,
    });
    installRunChat({ chatEvents: firstTurn() });
    const inspection: PresentationInspection = {
      hasSpeakerNotes: notes,
      hasElementAnimations: animations,
    };
    context.mocks.api(
      artifactReferencesContract.byUrl,
      ({ query, respond }) => {
        return respond(200, {
          url: query.url,
          filename: "deck.pptx",
          contentType:
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
          preview: { kind: "file", fileUrl: query.url },
          presentationInspection: inspection,
        });
      },
    );
    await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
    const footer = await screen.findByRole("group", { name: "Keep going" });
    await waitFor(() => {
      expect(
        queryAllByRoleFast("button", footer).map((button) => {
          return button.textContent?.trim();
        }),
      ).toStrictEqual(expected);
    });
    click(await findButton(expected[0]!));
    expect(screen.getByRole("textbox", { name: "Message" })).toHaveTextContent(
      expectedPrompt(expected[0]!),
    );
    expect(
      analytics.events
        .filter((event) => {
          return (
            event.name === "chat_recommended_followups_shown" &&
            event.properties?.followup_layout === "presentation-actions"
          );
        })
        .map((event) => {
          return event.properties?.presentation_actions;
        }),
    ).toStrictEqual([expectedActions]);
    expect(
      analytics.events
        .filter((event) => {
          return event.name === "chat_recommended_followup_selected";
        })
        .map((event) => {
          return event.properties;
        }),
    ).toStrictEqual([
      expect.objectContaining({
        assistant_message_id: "reply",
        followup_layout: "presentation-actions",
        followup_index: 0,
        followup_count: expectedActions.length,
        presentation_action: expectedActions[0],
      }),
    ]);
  },
);

test("shows only the resolved actions after inspection", async () => {
  const analytics = context.mocks.posthog();
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: true,
  });
  installRunChat({ chatEvents: firstTurn() });
  const inspection = context.mocks.deferred<void>();
  context.mocks.api(
    artifactReferencesContract.byUrl,
    async ({ query, respond }) => {
      await inspection.promise;
      return respond(200, {
        url: query.url,
        filename: "deck.pptx",
        contentType:
          "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        preview: { kind: "file", fileUrl: query.url },
        presentationInspection: {
          hasSpeakerNotes: true,
          hasElementAnimations: true,
        },
      });
    },
  );
  await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
  await screen.findByText(/Keep going/);
  await expect(findLink("Download presentation")).resolves.toBeInTheDocument();
  expect(screen.queryByRole("group", { name: "Keep going" })).toBeNull();
  // While the inspection runs, the full default set holds the row's frame.
  const reserved = (await screen.findByText(labels[0])).closest(
    '[aria-hidden="true"]',
  );
  expect(reserved?.textContent).toBe(labels.join(""));
  expect(
    analytics.events.filter((event) => {
      return (
        event.name === "chat_recommended_followups_shown" &&
        event.properties?.followup_layout === "presentation-actions"
      );
    }),
  ).toStrictEqual([]);

  inspection.resolve();
  const footer = await screen.findByRole("group", { name: "Keep going" });
  expect(
    queryAllByRoleFast("button", footer).map((button) => {
      return button.textContent?.trim();
    }),
  ).toStrictEqual([labels[2]]);
  // The reservation stays mounted, so the row keeps the height it opened with.
  expect(reserved).toBeInTheDocument();
  expect(
    analytics.events
      .filter((event) => {
        return (
          event.name === "chat_recommended_followups_shown" &&
          event.properties?.followup_layout === "presentation-actions"
        );
      })
      .map((event) => {
        return event.properties?.presentation_actions;
      }),
  ).toStrictEqual([["video"]]);
});

test("keeps advisory requests editable when the inspection read fails", async () => {
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: true,
  });
  installRunChat({ chatEvents: firstTurn() });
  context.mocks.api(artifactReferencesContract.byUrl, ({ respond }) => {
    return respond(500, {
      error: {
        code: "INTERNAL_SERVER_ERROR",
        message: "Inspection unavailable",
      },
    });
  });
  await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
  const composer = screen.getByRole("textbox", { name: "Message" });
  await fill(composer, "Keep my draft.");
  const footer = await screen.findByRole("group", { name: "Keep going" });
  expect(
    queryAllByRoleFast("button", footer).map((button) => {
      return button.textContent?.trim();
    }),
  ).toStrictEqual(labels);
  click(await findButton(labels[0]));
  expect(composer).toHaveTextContent("Keep my draft.");
  expect(composer).toHaveTextContent(labels[0]);
  expect(screen.getAllByText("Make a presentation.")).toHaveLength(1);
});

test("retains actions needed by any of the delivered PPTX files", async () => {
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: true,
  });
  const alternate = publicArtifactUrl("alternate.pptx");
  installRunChat({
    chatEvents: firstTurn(`${deliveredAnswer}\n\n[Alternate](${alternate})`),
  });
  context.mocks.api(artifactReferencesContract.byUrl, ({ query, respond }) => {
    const hasContent = query.url !== alternate;
    return respond(200, {
      url: query.url,
      filename: hasContent ? "deck.pptx" : "alternate.pptx",
      contentType:
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
      preview: { kind: "file", fileUrl: query.url },
      presentationInspection: {
        hasSpeakerNotes: hasContent,
        hasElementAnimations: hasContent,
      },
    });
  });
  await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
  const footer = await screen.findByRole("group", { name: "Keep going" });
  expect(
    queryAllByRoleFast("button", footer).map((button) => {
      return button.textContent?.trim();
    }),
  ).toStrictEqual(labels);
});

test("inserts editable plain requests without submitting or replacing an existing draft", async () => {
  const analytics = context.mocks.posthog();
  const footer = await openPresentation();
  const composer = screen.getByRole("textbox", { name: "Message" });
  for (const label of labels) {
    const prompt = expectedPrompt(label);
    await fill(composer, "");
    click(await findButton(label));
    expect(composer.textContent?.trim()).toBe(prompt);
    click(await findButton(label));
    expect(composer.textContent?.trim()).toBe(prompt);
    expect(footer).toBeInTheDocument();
  }
  await fill(composer, "Keep my existing sentence.");
  click(await findButton(labels[0]));
  expect(composer).toHaveTextContent("Keep my existing sentence.");
  expect(composer).toHaveTextContent(labels[0]);
  expect(screen.getAllByText("Make a presentation.")).toHaveLength(1);
  expect(footer).toBeInTheDocument();
  expect(
    analytics.events
      .filter((event) => {
        return event.name === "chat_recommended_followup_selected";
      })
      .map((event) => {
        return event.properties?.presentation_action;
      }),
  ).toStrictEqual([
    "notes",
    "notes",
    "animation",
    "animation",
    "video",
    "video",
    "notes",
  ]);
  expect(
    analytics.events
      .filter((event) => {
        return (
          event.name === "chat_recommended_followups_shown" &&
          event.properties?.followup_layout === "presentation-actions"
        );
      })
      .map((event) => {
        return event.properties?.presentation_actions;
      }),
  ).toStrictEqual([["notes", "animation", "video"]]);
});

test("hides suggestions on an unacknowledged user message and offers them for the next PPTX reply", async () => {
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: true,
  });
  const acknowledgement = context.mocks.deferred<void>();
  const service = installRunChat({
    chatEvents: firstTurn(),
    sendGate: acknowledgement.promise,
  });
  await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
  await findButton(labels[0]);
  await sendText("Change the title.");
  await screen.findByText("Thinking...");
  expect(
    screen.getByText("Change the title.", { selector: '[data-role="user"] *' }),
  ).toBeInTheDocument();
  expect(queryButton(labels[0])).toBeNull();
  await expect(findLink("Download presentation")).resolves.toBeInTheDocument();
  acknowledgement.resolve();
  await findEnabledButton("Stop");
  service.completeRun(
    `The title is updated.\n\n[Updated presentation](${publicArtifactUrl("updated.pptx")})`,
  );
  const footer = await screen.findByRole("group", { name: "Keep going" });
  expect(within(footer).getByText(labels[0])).toBeInTheDocument();
  expect(screen.getAllByRole("group", { name: "Keep going" })).toHaveLength(1);
});

test("uses only the final answer even when the earlier PPTX work is expanded", async () => {
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: true,
  });
  const summary = "I need your feedback before delivering a presentation.";
  installRunChat({
    chatEvents: [
      promptEvent({
        id: askEventId,
        seqId: 1,
        runId: firstRunId,
        text: "Make a presentation.",
      }),
      assistantEvent({
        id: "work",
        seqId: 2,
        runId: firstRunId,
        text: deliveredAnswer,
      }),
      assistantEvent({
        id: "final",
        seqId: 3,
        runId: firstRunId,
        text: summary,
      }),
      completedEvent({ id: "done", seqId: 4, runId: firstRunId }),
    ],
  });
  mockGeneralFollowup();
  await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
  await screen.findByText("Create a handout");
  expect(screen.getByText(summary)).toBeInTheDocument();
  expect(queryButton(labels[0])).toBeNull();
  click(await findWorkHistoryToggle("collapsed"));
  await expect(findLink("Download presentation")).resolves.toBeInTheDocument();
  expect(queryButton(labels[0])).toBeNull();
});

test("does not retain an older presentation's suggestions after a newer text-only answer", async () => {
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: true,
  });
  installRunChat({
    chatEvents: [
      ...firstTurn(),
      promptEvent({
        id: secondAskEventId,
        seqId: 4,
        runId: secondRunId,
        text: "Explain the conclusion.",
      }),
      assistantEvent({
        id: "reply2",
        seqId: 5,
        runId: secondRunId,
        text: "The conclusion is to simplify.",
      }),
      completedEvent({ id: "done2", seqId: 6, runId: secondRunId }),
    ],
  });
  mockGeneralFollowup(secondAskEventId);
  await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
  await screen.findByText("Create a handout");
  expect(
    screen.getByText("The conclusion is to simplify."),
  ).toBeInTheDocument();
  await expect(findLink("Download presentation")).resolves.toBeInTheDocument();
  expect(queryButton(labels[0])).toBeNull();
});

test.each([
  {
    name: "HTML slides",
    body: `[Slides](${publicArtifactUrl("slides.html")})`,
  },
  { name: "a video", body: `[Video](${publicArtifactUrl("slides.mp4")})` },
  { name: "a code example", body: `\`\`\`markdown\n${deckLink}\n\`\`\`` },
  {
    name: "an ordinary external link",
    body: "[A reference](https://example.com/reference.pptx)",
  },
])(
  "keeps ordinary suggestions for $name rather than a delivered PPTX",
  async ({ body }) => {
    setMockFeatureSwitches({
      [FeatureSwitchKey.PresentationDeliveryActions]: true,
    });
    installRunChat({ chatEvents: firstTurn(body) });
    mockGeneralFollowup();
    await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
    await screen.findByText("Create a handout");
    expect(queryButton(labels[0])).toBeNull();
  },
);

test("preserves ordinary suggestions when presentation delivery actions are off", async () => {
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: false,
  });
  installRunChat({ chatEvents: firstTurn() });
  mockGeneralFollowup();
  await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
  await screen.findByText("Create a handout");
  expect(queryButton(labels[0])).toBeNull();
});

test("offers presentation delivery actions to customers who opt in", async () => {
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: true,
  });
  installRunChat({ chatEvents: firstTurn() });
  await setupPage({ context, path: RUN_PATH });
  await expect(findButton(labels[0])).resolves.toBeInTheDocument();
});

test("offers suggestions only after the PPTX response finishes", async () => {
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: true,
  });
  const service = installRunChat({
    activeRunIds: [firstRunId],
    chatEvents: firstTurn().slice(0, 2),
  });
  await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
  await screen.findByText("Thinking...");
  await expect(findLink("Download presentation")).resolves.toBeInTheDocument();
  expect(queryButton(labels[0])).toBeNull();
  service.completeRun(deliveredAnswer);
  await expect(findButton(labels[0])).resolves.toBeInTheDocument();
});
