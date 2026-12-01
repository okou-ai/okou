import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  type PresentationDeliveryAction,
  presentationDeliveryContentSchema,
} from "@okouai/api-contracts/contracts/presentation-delivery";
import {
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { setMockFeatureSwitches } from "../../../mocks/handlers/api-feature-switches.helpers.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  findButton,
  queryButton,
  promptEvent,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";

const context = testContext();
const staffOrgId = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";
const { installRunChat } = createChatRunFixtures(context);
const firstRunId = "fb2e1767-b285-4019-9a5b-a24d88d78c5a";
const secondRunId = "e9ca7317-f05b-452e-a181-66cbedf40c25";
const firstFileId = "0ef7db48-b268-47df-90d3-d7366978fe40";
const secondFileId = "071596b6-cddf-473f-9964-d623a1cae33c";
const firstDeliveryId = "7dc1e2df-edc6-453b-9eaa-f8b61a1e6885";
const secondDeliveryId = "aa33267f-a1cc-4d10-803e-8bf704e113cd";
const answer = "Your editable PowerPoint is ready.";
const editedAnswer = "The speaker notes are ready.";
const labels = [
  "Add speaker notes",
  "Add animations",
  "Convert to video",
] as const;

function staffAuth() {
  return {
    user: { id: "test-user-123", fullName: "Test User" },
    organization: {
      activeOrg: { id: staffOrgId, name: "Lab workspace" },
      memberships: [{ id: staffOrgId }],
    },
  };
}

function generalFollowup() {
  return {
    id: "general-followups",
    runId: firstRunId,
    seqId: 5,
    createdAt: "2026-12-01T10:00:05Z",
    eventType: "output.followups" as const,
    content: null,
    followups: [{ kind: "talk" as const, prompt: "Create a handout" }],
  };
}

function delivery(
  id: string,
  runId: string,
  fileId: string,
  seqId: number,
  previous?: {
    readonly completedActions: PresentationDeliveryAction[];
    readonly sourceEventId: string;
  },
) {
  const content = presentationDeliveryContentSchema.parse({
    version: 1,
    followups: [],
    presentation: {
      fileId,
      filename: "deck.pptx",
      url: `https://app.okou.ai/artifacts/${fileId}.pptx`,
      completedActions: previous?.completedActions ?? [],
      sourceEventId: previous?.sourceEventId,
    },
  });
  return {
    id,
    runId,
    seqId,
    eventType: "output.followups" as const,
    content: JSON.stringify(content),
    createdAt: "2026-12-01T10:00:00Z",
  };
}

function firstTurn(receiptSequence: number) {
  return [
    promptEvent({
      id: "ask",
      seqId: 1,
      runId: firstRunId,
      text: "Make a presentation.",
    }),
    assistantEvent({ id: "reply", seqId: 2, runId: firstRunId, text: answer }),
    delivery(firstDeliveryId, firstRunId, firstFileId, receiptSequence),
  ];
}

test.each([3, 4])(
  "shows fixed, ordered actions at the assistant message footer when delivery arrives at sequence %i",
  async (receiptSequence) => {
    setMockFeatureSwitches({
      [FeatureSwitchKey.PresentationDeliveryActions]: true,
      [FeatureSwitchKey.FollowupPlaceholder]: receiptSequence === 3,
    });
    installRunChat({
      chatEvents: [
        ...firstTurn(receiptSequence),
        completedEvent({
          id: "done",
          seqId: receiptSequence === 3 ? 4 : 3,
          runId: firstRunId,
        }),
        generalFollowup(),
      ],
    });
    await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
    const body = await screen.findByText(answer);
    const turn = body.closest<HTMLElement>('[data-role="assistant"]')!;
    const footer = await within(turn).findByRole("group", {
      name: "deck.pptx",
    });
    expect(
      body.compareDocumentPosition(footer) & Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
    const buttons = queryAllByRoleFast("button", footer);
    expect(
      buttons.map((button) => {
        return button.textContent;
      }),
    ).toStrictEqual(labels);
    expect(screen.queryByText("Create a handout")).toBeNull();
    await userEvent.click(await findButton(labels[0]));
    expect(document.querySelector(".tiptap")).toHaveTextContent(firstFileId);
    expect(document.querySelector(".tiptap")).toHaveTextContent(
      firstDeliveryId,
    );
    expect(screen.getAllByText(answer)).toHaveLength(1);
  },
);

test.each([
  { enabled: false, completed: true, isStaff: true },
  { enabled: true, completed: true, isStaff: false },
  { enabled: true, completed: false, isStaff: true },
])(
  "hides actions with switch $enabled, staff access $isStaff, and completion $completed",
  async ({ enabled, completed, isStaff }) => {
    setMockFeatureSwitches({
      [FeatureSwitchKey.PresentationDeliveryActions]: enabled,
      [FeatureSwitchKey.FollowupPlaceholder]: false,
    });
    installRunChat({
      activeRunIds: completed ? [] : [firstRunId],
      chatEvents: [
        ...firstTurn(3),
        ...(completed
          ? [
              completedEvent({ id: "done", seqId: 4, runId: firstRunId }),
              generalFollowup(),
            ]
          : []),
      ],
    });
    await setupPage({
      context,
      path: RUN_PATH,
      auth: isStaff ? staffAuth() : undefined,
    });
    await screen.findByText(answer);
    if (completed) {
      await findButton("Create a handout");
    }
    expect(queryButton(labels[0])).toBeNull();
  },
);

test("moves remaining actions to the newly published version", async () => {
  setMockFeatureSwitches({
    [FeatureSwitchKey.PresentationDeliveryActions]: true,
  });
  installRunChat({
    chatEvents: [
      ...firstTurn(3),
      completedEvent({ id: "done", seqId: 4, runId: firstRunId }),
      promptEvent({
        id: "ask2",
        seqId: 5,
        runId: secondRunId,
        text: "Add notes.",
      }),
      assistantEvent({
        id: "reply2",
        seqId: 6,
        runId: secondRunId,
        text: editedAnswer,
      }),
      completedEvent({ id: "done2", seqId: 7, runId: secondRunId }),
      delivery(secondDeliveryId, secondRunId, secondFileId, 8, {
        completedActions: ["notes"],
        sourceEventId: firstDeliveryId,
      }),
    ],
  });
  await setupPage({ context, path: RUN_PATH, auth: staffAuth() });
  const body = await screen.findByText(editedAnswer);
  const turn = body.closest<HTMLElement>('[data-role="assistant"]')!;
  const animationButton = await findButton(labels[1]);
  expect(turn).toContainElement(animationButton);
  expect(queryButton(labels[0])).toBeNull();
  const videoButton = await findButton(labels[2]);
  expect(videoButton).toBeVisible();
});
