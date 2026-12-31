import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import {
  userPreferencesContract,
  type UserPreferences,
} from "@okouai/api-contracts/contracts/user-preferences";
import { act, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, setupPage, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { defaultPreferences } from "../../../mocks/handlers/api-user-preferences.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { captureTemplateSubmission } from "./template-submission-fixtures.ts";
const context = testContext();
function preferences(
  presentationFormat: UserPreferences["presentationFormat"],
): UserPreferences {
  return {
    ...defaultPreferences(),
    timezone: "UTC",
    locale: "en-US",
    supportedLocales: ["en-US"],
    presentationFormat,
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
  click(getAction("button", "Send"));
  expect((await submission.promise).userMessage?.parts).toContainEqual({
    type: "additional_info",
    text: expect.stringContaining("User-selected presentation format: pptx"),
  });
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
  { changeWorkspace: false, outcome: "starts both saves without waiting" },
  {
    changeWorkspace: true,
    outcome: "keeps the next workspace independent",
  },
])(
  "Switching again updates immediately and $outcome",
  async ({ changeWorkspace }) => {
    context.mocks.data.userPreferences({ presentationFormat: "html" });
    const first = context.mocks.deferred<AbortSignal>();
    const release = context.mocks.deferred<void>();
    const writes: string[] = [];
    context.mocks.api(
      userPreferencesContract.update,
      async ({ request, body, respond }) => {
        const format = body.presentationFormat;
        if (!format) {
          throw new Error("Expected a presentation format");
        }
        writes.push(format);
        if (writes.length === 1) {
          first.resolve(request.signal);
          await release.promise;
        }
        return respond(200, preferences(format));
      },
    );
    const trigger = await openFormat();
    try {
      click(trigger);
      click(await screen.findByRole("option", { name: "PowerPoint" }));
      const superseded = await first.promise;
      expect(trigger).toHaveTextContent("PowerPoint");
      click(trigger);
      click(await screen.findByRole("option", { name: "Web slides" }));
      expect(trigger).toHaveTextContent("Web slides");
      await waitFor(() => {
        expect(writes).toStrictEqual(["pptx", "html"]);
        expect(superseded.aborted).toBeTruthy();
      });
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
      expect(writes).toStrictEqual(
        changeWorkspace ? ["pptx", "html", "pptx"] : ["pptx", "html"],
      );
    });
  },
);

test("Selecting an HTML-only built-in presentation template locks the format picker to Web slides without overwriting saved PPTX preference", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const preferenceWrites: unknown[] = [];
  context.mocks.api(userPreferencesContract.update, ({ body, respond }) => {
    preferenceWrites.push(body);
    return respond(200, preferences("html"));
  });
  const submission = captureTemplateSubmission(context);
  const trigger = await openFormat();
  await waitFor(() => {
    expect(trigger).toHaveTextContent("PowerPoint");
  });
  expect(trigger).toBeEnabled();

  const editor = await findComposerEditor();
  await fill(editor, "Physics walkthrough");
  click(await findAction("button", "Use template Chalkboard"));
  await waitFor(() => {
    expect(trigger).toBeDisabled();
    expect(trigger).toHaveTextContent("Web slides");
  });
  expect(trigger).toHaveAttribute(
    "aria-description",
    "This template only supports Web slides.",
  );
  expect(preferenceWrites).toStrictEqual([]);

  click(getAction("button", "Send"));
  const sent = (await submission.promise).userMessage?.parts ?? [];
  expect(sent).toContainEqual({
    type: "template",
    titleSnapshot: "Chalkboard",
    template: {
      type: "presentation",
      selection: {
        templateId: "template:html-ppt-chalkboard",
        previewUrl: expect.any(String),
      },
    },
  });
  expect(
    sent.some((part) => {
      return (
        part.type === "additional_info" &&
        part.text.includes("User-selected presentation format:")
      );
    }),
  ).toBeFalsy();
  expect(preferenceWrites).toStrictEqual([]);
});

test("Removing an HTML-only built-in template restores the PowerPoint format picker, while dual-format templates stay selectable", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const trigger = await openFormat();
  await waitFor(() => {
    expect(trigger).toHaveTextContent("PowerPoint");
  });

  click(await findAction("button", "Use template Fluted Glass"));
  await waitFor(() => {
    expect(trigger).toBeEnabled();
    expect(trigger).toHaveTextContent("PowerPoint");
  });

  click(await findAction("button", "Use template Chalkboard"));
  await waitFor(() => {
    expect(trigger).toBeDisabled();
    expect(trigger).toHaveTextContent("Web slides");
  });

  const editor = await findComposerEditor();
  editor.focus();
  await userEvent.keyboard("{Backspace}");
  await waitFor(() => {
    expect(trigger).toBeEnabled();
    expect(trigger).toHaveTextContent("PowerPoint");
  });
});

test("Older builtin-templates responses without supportedFormats leave the format picker enabled", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "pptx" });
  const legacyPayload = buildBuiltinTemplatesResponse();
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, {
      ...legacyPayload,
      presentations: legacyPayload.presentations.map(
        ({ supportedFormats: _omitted, ...rest }) => {
          return rest;
        },
      ),
    });
  });

  const trigger = await openFormat();
  await waitFor(() => {
    expect(trigger).toHaveTextContent("PowerPoint");
  });
  click(await findAction("button", "Use template Chalkboard"));
  await waitFor(() => {
    expect(trigger).toBeEnabled();
    expect(trigger).toHaveTextContent("PowerPoint");
  });
});
