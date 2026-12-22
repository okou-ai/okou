import type { OnboardingDraftPayload } from "@okouai/api-contracts/validators/onboarding";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import {
  onboardingDraftContract,
  onboardingStatusContract,
} from "@okouai/api-contracts/contracts/onboarding";
import { cleanup, screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { setupPage, fill } from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { textContinuityDraft } from "./chat-continuity-test-helpers.ts";
const context = testContext();
const hash = "c".repeat(64),
  saved = "Existing coastal briefing",
  notice = /We couldn’t restore the linked task/;
const path =
  "/prompt?handoff=" +
  hash +
  "&prompt=Replace+this&model=model-B&template=Document&connector=Gmail&showcase=yes";
function priorDraft() {
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, textContinuityDraft(saved));
  });
}
async function keptDraft() {
  await screen.findByText(notice);
  expect(screen.getAllByText(notice)).toHaveLength(1);
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor.textContent).toBe(saved);
  });
  for (const key of [
    "handoff",
    "prompt",
    "model",
    "template",
    "connector",
    "showcase",
  ]) {
    expect(new URL(location.href).searchParams.has(key)).toBeFalsy();
  }
  await fill(editor, saved + " is editable");
  return editor;
}
test.each([path, path.replace("/prompt?", "/?")])(
  "retired-task-link-001 an unavailable prompt clears link options and leaves the member's saved draft editable",
  async (url) => {
    priorDraft();
    await setupPage({ context, path: url });
    await expect(keptDraft()).resolves.toHaveTextContent(
      saved + " is editable",
    );
  },
);
test("retired-task-link-010 an unavailable task returns an administrator to the ordinary onboarding question", async () => {
  context.mocks.api(onboardingStatusContract.getStatus, ({ respond }) => {
    return respond(200, {
      needsOnboarding: true,
      onboardingComplete: false,
      isAdmin: true,
      hasOrg: false,
    });
  });
  await setupPage({
    context,
    path: "/onboarding?skipOnboarding=true&handoff=" + hash,
  });
  await screen.findByText(notice);
  expect(screen.getAllByText(notice)).toHaveLength(1);
  await expect(
    screen.findByText("What kind of work do you do?"),
  ).resolves.toBeInTheDocument();
  expect(new URL(location.href).searchParams.has("handoff")).toBeFalsy();
});
test("retired-task-link-012 the next app opens an unavailable task with the request saved by the first app", async () => {
  const first = createTestRuntime(context);
  const next = createTestRuntime(context);
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
    isAdmin: true,
  });
  let draft: OnboardingDraftPayload = {
    step: "ready",
    answers: {
      industry: "design",
      experienced: false,
      provider: null,
      startingPromptDraft: "Review the first task",
      startingPromptKey: "edited",
      startingPromptOutput: null,
      recommendationJobId: null,
      recommendationStartedAt: null,
    },
  };
  let rev = crypto.randomUUID();
  const saved = context.mocks.deferred<void>();
  context.mocks.api(onboardingDraftContract.get, ({ respond }) => {
    return respond(200, { draft: { ...draft, revision: rev } });
  });
  context.mocks.api(onboardingDraftContract.save, ({ body, respond }) => {
    draft = { step: body.step, answers: body.answers };
    rev = crypto.randomUUID();
    if (draft.answers.startingPromptDraft === "Keep my onboarding draft") {
      saved.resolve();
    }
    return respond(200, { revision: rev });
  });
  await setupPage({ context: first, path: "/onboarding/ready" });
  await fill(
    await screen.findByLabelText("Your first task"),
    "Keep my onboarding draft",
  );
  await waitFor(() => {
    return expect(saved.settled()).toBeTruthy();
  });
  cleanup();
  first.dispose();

  await setupPage({ context: next, path: "/onboarding?handoff=" + hash });
  await screen.findByText(notice);
  expect(screen.getAllByText(notice)).toHaveLength(1);
  expect(location.pathname).toBe("/onboarding/ready");
  await expect(screen.findByLabelText("Your first task")).resolves.toHaveValue(
    "Keep my onboarding draft",
  );
});
