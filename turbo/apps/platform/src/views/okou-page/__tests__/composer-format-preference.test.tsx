import { getAction } from "./connector-integrations-test-helpers.ts";
import {
  userPreferencesContract,
  type UserPreferencesResponse,
} from "@okouai/api-contracts/contracts/user-preferences";
import { act, screen, waitFor } from "@testing-library/react";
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
test("An immediate send includes the selected format while its preference save is pending", async () => {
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
    expect((await submission.promise).userMessage?.parts).toContainEqual({
      type: "additional_info",
      text: expect.stringContaining("User-selected presentation format: pptx"),
    });
  } finally {
    release.resolve();
  }
});
test("A failed save leaves the selected format available for sending", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const attempted = context.mocks.deferred<void>();
  context.mocks.api(userPreferencesContract.update, ({ respond }) => {
    attempted.resolve();
    return respond(500, {
      error: { code: "INTERNAL_SERVER_ERROR", message: "Save failed" },
    });
  });
  const submission = captureTemplateSubmission(context);
  const trigger = await openFormat();
  await waitFor(() => {
    expect(trigger).toHaveTextContent("PowerPoint");
  });
  click(trigger);
  click(await screen.findByRole("option", { name: "Web slides" }));
  await attempted.promise;
  expect(trigger).toHaveTextContent("Web slides");
  await fill(await findComposerEditor(), "Prepare a deck");
  click(getAction("button", "Send"));
  expect((await submission.promise).userMessage?.parts).toContainEqual({
    type: "additional_info",
    text: expect.stringContaining("User-selected presentation format: html"),
  });
  expect(screen.queryByText("Save failed")).toBeNull();
});

test.each([
  { changeWorkspace: false, outcome: "saves the newest preference last" },
  {
    changeWorkspace: true,
    outcome: "discards the previous workspace's queued choice",
  },
])(
  "Switching again updates immediately and $outcome",
  async ({ changeWorkspace }) => {
    context.mocks.data.userPreferences({ presentationFormat: "html" });
    const first = context.mocks.deferred<void>();
    const release = context.mocks.deferred<void>();
    const writes: string[] = [];
    context.mocks.api(
      userPreferencesContract.update,
      async ({ body, respond }) => {
        const format = body.presentationFormat;
        if (!format) {
          throw new Error("Expected a presentation format");
        }
        writes.push(format);
        if (writes.length === 1) {
          first.resolve();
          await release.promise;
        }
        return respond(200, preferences(format));
      },
    );
    const trigger = await openFormat();
    try {
      click(trigger);
      click(await screen.findByRole("option", { name: "PowerPoint" }));
      await first.promise;
      expect(trigger).toHaveTextContent("PowerPoint");
      click(trigger);
      click(await screen.findByRole("option", { name: "Web slides" }));
      expect(trigger).toHaveTextContent("Web slides");
      expect(writes).toStrictEqual(["pptx"]);
      if (changeWorkspace) {
        act(() => {
          context.mocks.clerk().organization({
            activeOrg: { id: "another-workspace", name: "Another Workspace" },
            memberships: [{ id: "another-workspace" }],
          });
          context.mocks.clerk().stateChanged();
        });
      }
    } finally {
      release.resolve();
    }
    if (changeWorkspace) {
      click(trigger);
      click(await screen.findByRole("option", { name: "PowerPoint" }));
    }
    await waitFor(() => {
      expect(writes).toStrictEqual(["pptx", changeWorkspace ? "pptx" : "html"]);
    });
  },
);
