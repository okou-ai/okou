import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import { voiceIoTranscribeContract } from "@okouai/api-contracts/contracts/voice-io-transcribe";
import { act, screen, waitFor } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { mockClerkSessionTransitioning } from "../../../__tests__/mock-auth.ts";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { buildMockV2ModelsResponse } from "../../../mocks/handlers/api-models.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { accountModels } from "./chat-account-model-fixture.ts";
import {
  composerModelTrigger,
  queryComposerModelTrigger,
} from "./chat-composer-test-helpers.ts";
import {
  findModelOption,
  openModelPanel,
  queryModelOption,
} from "./chat-model-panel-test-helpers.ts";
import {
  findEnabledButton,
  RUN_PATH,
  RUN_THREAD_ID,
} from "./chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";

const context = testContext();

test.each(["/", RUN_PATH])(
  "Signing out during a pending identity read on %s clears the model without reporting an audio storage failure",
  async (path) => {
    const clerk = context.mocks.clerk();
    accountModels(context, ["claude-opus-5"], "claude-opus-5");
    mockChatLifecycle(context, {
      threadId: RUN_THREAD_ID,
      selectedModel: "claude-opus-5",
    });
    context.mocks.browser.voiceInput({ rms: 0.2 });
    await setupPage({ context, path });
    await composerModelTrigger("Claude Opus 5");
    await findEnabledButton("Voice input");

    act(() => {
      mockClerkSessionTransitioning(true);
      clerk.user(null, null);
      clerk.organization({ activeOrg: null });
      mockClerkSessionTransitioning(false);
    });

    await waitFor(() => {
      expect(queryComposerModelTrigger("Claude Opus 5")).toBeNull();
    });
    expect(screen.queryByText(/Audio could not be saved/)).toBeNull();
  },
);

test("A workspace switch hides the saved recording and ignores the previous workspace's late model list", async () => {
  const clerk = context.mocks.clerk();
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const replied = context.mocks.deferred<void>();
  let switched = false;
  accountModels(context, ["claude-opus-5"], null);
  mockChatLifecycle(context, {
    threadId: RUN_THREAD_ID,
    selectedModel: "claude-opus-5",
  });
  context.mocks.api(modelsV2Contract.list, async ({ respond }) => {
    const models = buildMockV2ModelsResponse();
    if (!switched) {
      if (!started.settled()) {
        started.resolve();
      }
      await release.promise;
      if (!replied.settled()) {
        replied.resolve();
      }
    }
    return respond(200, models);
  });
  context.mocks.browser.voiceInput({ rms: 0.25 });
  const unavailable = "Transcription unavailable. Your recording is kept.";
  context.mocks.http.post(`*${voiceIoTranscribeContract.segment.path}`, () => {
    return HttpResponse.json(
      { error: { code: "PROVIDER_UNAVAILABLE", message: unavailable } },
      { status: 503 },
    );
  });
  await setupPage({ context, path: RUN_PATH });
  await started.promise;
  click(await findEnabledButton("Voice input"));
  click(await findEnabledButton("Transcribe"));
  await screen.findByText(unavailable);

  switched = true;
  accountModels(context, ["claude-sonnet-5"], null);
  act(() => {
    clerk.organization({
      activeOrg: { id: "org_new", name: "New workspace" },
      memberships: [{ id: "org_new" }],
    });
    clerk.stateChanged();
  });
  await findEnabledButton("Voice input");
  await composerModelTrigger("Okou");
  release.resolve();
  await replied.promise;

  const panel = await openModelPanel("Okou");
  await findModelOption("Claude Sonnet 5", panel);
  expect(queryModelOption("Claude Opus 5", panel)).toBeNull();
  expect(screen.queryByText(unavailable)).toBeNull();
});
