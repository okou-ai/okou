import { getAction } from "./connector-integrations-test-helpers.ts";
import {
  userPreferencesContract,
  type UserPreferencesResponse,
} from "@okouai/api-contracts/contracts/user-preferences";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { captureTemplateSubmission } from "./template-submission-fixtures.ts";
const context = testContext();
function preferences(
  presentationFormat: UserPreferencesResponse["presentationFormat"],
): UserPreferencesResponse {
  return {
    timezone: "UTC",
    locale: "en-US",
    supportedLocales: ["en-US"],
    sendMode: "enter",
    cloudBrowserEnabledByDefault: true,
    chatResourcesEnabledByDefault: false,
    forYouCoverId: null,
    theme: "system",
    colorTheme: null,
    presentationFormat,
    captureNetworkBodiesRemaining: 0,
    memoryInitialized: true,
  };
}

async function openFormat() {
  await setupPage({ context, path: "/" });
  const group = await screen.findByRole("group", {
    name: "Explore Okou capabilities",
  });
  click(getAction("button", "Presentation", group));
  return screen.findByRole("combobox", { name: "Output format" });
}
test("An immediate send waits for the selected member preference to be saved", async () => {
  const release = context.mocks.deferred<void>();
  const started = context.mocks.deferred<void>();
  context.mocks.data.userPreferences({ presentationFormat: null });
  context.mocks.api(
    userPreferencesContract.update,
    async ({ body, respond }) => {
      expect(body).toStrictEqual({ presentationFormat: "pptx" });
      started.resolve();
      await release.promise;
      return respond(200, preferences("pptx"));
    },
  );
  const submission = captureTemplateSubmission(context);
  const trigger = await openFormat();
  await waitFor(() => {
    expect(trigger).toHaveTextContent("Web slides");
  });
  await fill(await findComposerEditor(), "Board deck");
  click(trigger);
  click(await screen.findByRole("option", { name: "PowerPoint" }));
  await started.promise;
  try {
    click(getAction("button", "Send"));
    expect(submission.settled()).toBeFalsy();
  } finally {
    release.resolve();
  }
  await expect(submission.promise).resolves.toBeDefined();
});
test("A rejected format change restores the confirmed selection and can be retried", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  let fail = true;
  context.mocks.api(userPreferencesContract.update, ({ respond }) => {
    if (fail) {
      return respond(500, {
        error: { code: "INTERNAL_SERVER_ERROR", message: "Save failed" },
      });
    }
    return respond(200, preferences("html"));
  });
  const trigger = await openFormat();
  await waitFor(() => {
    expect(trigger).toHaveTextContent("PowerPoint");
  });
  click(trigger);
  click(await screen.findByRole("option", { name: "Web slides" }));
  await screen.findByText("Could not save your default format. Try again.");
  expect(trigger).toHaveTextContent("PowerPoint");
  fail = false;
  click(trigger);
  click(await screen.findByRole("option", { name: "Web slides" }));
  await waitFor(() => {
    expect(trigger).toHaveTextContent("Web slides");
  });
});
