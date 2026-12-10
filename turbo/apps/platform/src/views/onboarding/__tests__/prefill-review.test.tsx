import {
  mockAutoRunModel,
  mockSubscriptionRunModel,
} from "../../../mocks/handlers/api-run-models.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { marketingHandoffsContract } from "@okouai/api-contracts/contracts/marketing-handoffs";
import { prefillsContract } from "@okouai/api-contracts/contracts/prefills";
import {
  chatEventsContract,
  type ChatEventSendBody,
} from "@okouai/api-contracts/contracts/chat-threads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { continuityAttachment } from "../../okou-page/__tests__/chat-continuity-test-helpers.ts";
import { getAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import { redactProofUrl } from "../../../lib/redact-proof-url.ts";

const context = testContext();
const id = "c7897d85-46e8-452a-ba78-c22f1053e0af";
const path =
  "/onboarding?prefill=" +
  id +
  "&prompt=untrusted&skipOnboarding=true&template=ignored";
const initial = "Review the synthetic invoice";
const selected = continuityAttachment(207, 2, "second.txt");
function valid() {
  context.mocks.api(prefillsContract.resolve, ({ body, respond }) => {
    expect(body.id).toBe(id);
    return respond(200, {
      version: 1,
      prompt: initial,
      connector: "gmail",
      model: "gpt-6-astra",
      files: ["first.txt", "second.txt"].map((filename) => {
        return {
          filename,
          size: selected.size,
          hash: "c".repeat(64),
          contentType: "text/plain",
        };
      }),
    });
  });
}
test.each([true, false])(
  "prefill review restores editable content and waits for the member to send (onboarding required %s)",
  async (needsOnboarding) => {
    context.mocks.data.onboardingStatus({
      needsOnboarding,
      onboardingComplete: !needsOnboarding,
    });
    valid();
    context.mocks.data.availableRunModels([
      mockAutoRunModel(),
      mockSubscriptionRunModel("gpt-6-astra"),
    ]);
    const imported =
      vi.fn<
        (body: { id: string; intentId: string; indices: number[] }) => void
      >();
    context.mocks.api(prefillsContract.importFiles, ({ body, respond }) => {
      imported(body);
      return respond(200, { files: [selected] });
    });
    context.mocks.api(webFilesContract.fileUrl, ({ respond }) => {
      return respond(200, {
        url: selected.url!,
        downloadUrl: selected.url!,
        publicUrl: null,
        expiresAt: "2099-01-01T00:00:00Z",
      });
    });
    const sent = vi.fn<(body: ChatEventSendBody) => void>();
    context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
      sent(body);
      return respond(201, {
        threadId: body.threadId!,
        createdAt: "2026-12-01T00:00:00.000Z",
      });
    });
    await setupPage({ context, path });
    const field = await screen.findByRole("textbox", {
      name: "Onboarding prompt",
    });
    expect(field).toHaveValue(initial);
    expect(imported).not.toHaveBeenCalled();
    expect(sent).not.toHaveBeenCalled();
    expect(
      screen.getByRole("heading", { name: "Make this task your own" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("region", { name: "Connect your work tools" }),
    ).toBeInTheDocument();
    click(getAction("button", "Presentation"));
    expect(getAction("button", "Presentation")).toHaveAttribute(
      "aria-pressed",
      "true",
    );
    click(getAction("button", "Remove first.txt"));
    await fill(field, "Use the corrected amount");
    click(getAction("button", "Next"));
    await waitFor(() => {
      return expect(imported).toHaveBeenCalledWith({
        id,
        intentId: expect.any(String),
        indices: [1],
      });
    });
    await waitFor(() => {
      return expect(sent).toHaveBeenCalledTimes(1);
    });
    const body = sent.mock.calls[0]![0];
    expect(body.prompt).toContain("Use the corrected amount");
    expect(JSON.stringify(body)).toContain("second.txt");
    expect(body.prompt).toContain(
      "Present the findings as a concise presentation",
    );
    expect(body.prompt).toContain("[$gmail](app://gmail)");
    expect(body.userMessage?.parts).toContainEqual({
      type: "model",
      selectedModel: "gpt-6-astra",
    });
    for (const hidden of [initial, "first.txt", "untrusted", id]) {
      expect(JSON.stringify(body)).not.toContain(hidden);
    }
  },
);
test("an unavailable preset model keeps the task editable on the existing prompt page", async () => {
  valid();
  context.mocks.data.availableRunModels([mockAutoRunModel()]);
  await setupPage({ context, path });
  const editor = await screen.findByRole("textbox", {
    name: "Onboarding prompt",
  });
  expect(editor).toHaveValue(initial);
  click(getAction("button", "Next"));
  await screen.findByText("The selected model is not available");
  await fill(editor, "Keep this edited task");
  expect(editor).toHaveValue("Keep this edited task");
  expect(location.pathname).toBe("/onboarding");
});

test("a member can remove an unavailable file and retry without sending previously restored attachments", async () => {
  valid();
  context.mocks.data.availableRunModels([
    mockAutoRunModel(),
    mockSubscriptionRunModel("gpt-6-astra"),
  ]);
  const missing = continuityAttachment(207, 1, "first.txt");
  context.mocks.api(prefillsContract.importFiles, ({ respond }) => {
    return respond(200, { files: [missing, selected] });
  });
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    if (query.file_id === missing.id) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "File unavailable" },
      });
    }
    return respond(200, {
      url: selected.url!,
      downloadUrl: selected.url!,
      publicUrl: null,
      expiresAt: "2099-01-01T00:00:00Z",
    });
  });
  const sent = vi.fn<(body: ChatEventSendBody) => void>();
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent(body);
    return respond(201, {
      threadId: body.threadId!,
      createdAt: "2026-12-01T00:00:00.000Z",
    });
  });
  await setupPage({ context, path });
  click(getAction("button", "Next"));
  await screen.findByText(
    "Your draft could not be sent. Check the selected files and try again.",
  );
  expect(sent).not.toHaveBeenCalled();
  for (const filename of ["first.txt", "second.txt"]) {
    click(getAction("button", "Remove " + filename));
  }
  click(getAction("button", "Next"));
  await waitFor(() => {
    expect(sent).toHaveBeenCalledTimes(1);
  });
  const submitted = sent.mock.calls[0]![0];
  expect(submitted.prompt).toContain(initial);
  expect(JSON.stringify(submitted)).not.toContain(selected.id);
  expect(JSON.stringify(submitted)).not.toContain(missing.id);
});

test("an ordinary production member follows normal onboarding when opening a prefill link with the switch off", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path,
    featureSwitches: { [FeatureSwitchKey.MarketingPrefill]: false },
  });
  await screen.findByRole("heading", { name: "What kind of work do you do?" });
  expect(location.pathname + location.search).toBe("/onboarding");
});

test("an enabled production member can review the restored prompt", async () => {
  valid();
  await setupPage({
    context,
    host: "app.okou.ai",
    path,
    featureSwitches: { [FeatureSwitchKey.MarketingPrefill]: true },
  });
  const prompt = await screen.findByRole("textbox", {
    name: "Onboarding prompt",
  });
  expect(prompt).toHaveValue(initial);
});

test.each(["valid but expired", "not a UUID", "duplicate UUID"])(
  "prefill opens an empty editable draft for %s",
  async (kind) => {
    context.mocks.api(prefillsContract.resolve, ({ respond }) => {
      return respond(404, { error: { code: "NOT_FOUND", message: "expired" } });
    });
    const value =
      kind === "valid but expired"
        ? id
        : kind === "duplicate UUID"
          ? id + "&prefill=" + id
          : "old-hash";
    await setupPage({
      context,
      path:
        "/onboarding?prefill=" +
        value +
        "&prompt=untrusted&skipOnboarding=true",
    });
    const editor = await screen.findByRole("textbox", {
      name: "Onboarding prompt",
    });
    expect(editor).toHaveValue("");
    expect(screen.getByRole("alert")).toHaveTextContent("expired");
    expect(getAction("button", "Next")).toBeDisabled();
    await fill(editor, "New draft");
    expect(editor).toHaveValue("New draft");
  },
);
test("diagnostics redact the bearer both on the entry page and in the Clerk return URL", () => {
  const target = "https://app.okou.ai/onboarding?prefill=" + id;
  expect(redactProofUrl(target)).not.toContain(id);
  expect(
    redactProofUrl(
      "https://app.okou.ai/sign-in?" +
        new URLSearchParams({ redirect_url: target }),
    ),
  ).not.toContain(id);
});

test("a UUID draft keeps the mobile prompt step and its Start task action", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query === "(width < 640px)";
  });
  context.mocks.api(prefillsContract.resolve, ({ respond }) => {
    return respond(200, { version: 1, prompt: initial, files: [] });
  });
  const sent = context.mocks.deferred<ChatEventSendBody>();
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent.resolve(body);
    return respond(201, {
      threadId: body.threadId!,
      createdAt: "2026-12-01T00:00:00.000Z",
    });
  });
  await setupPage({ context, path });
  await expect(
    screen.findByLabelText("Onboarding prompt"),
  ).resolves.toHaveValue(initial);
  expect(
    screen.getByRole("heading", { name: "What would you like done?" }),
  ).toBeInTheDocument();
  click(getAction("button", "Clear selection"));
  click(getAction("button", "Start task"));
  await expect(sent.promise).resolves.toMatchObject({ prompt: initial });
});

test("long text pasted into a UUID draft stays attached when its original file is removed", async () => {
  const text = "pasted document ".repeat(2000);
  const hash = "d".repeat(64);
  const user = userEvent.setup();
  const pasted = continuityAttachment(208, 1, "pasted-text-1.txt");
  context.mocks.api(prefillsContract.resolve, ({ respond }) => {
    return respond(200, {
      version: 1,
      prompt: initial,
      files: [
        {
          hash: "c".repeat(64),
          filename: "original.txt",
          size: 1,
          contentType: "text/plain",
        },
      ],
    });
  });
  context.mocks.api(marketingHandoffsContract.upload, ({ body, respond }) => {
    expect(atob(body.data)).toBe(text);
    return respond(200, {
      hash,
      filename: body.filename,
      contentType: body.contentType,
      size: text.length,
    });
  });
  context.mocks.api(marketingHandoffsContract.create, ({ body, respond }) => {
    expect(body.files).toMatchObject([{ hash, size: text.length }]);
    return respond(200, { hash, shortHash: hash.slice(0, 12) });
  });
  context.mocks.api(marketingHandoffsContract.import, ({ respond }) => {
    return respond(200, { files: [pasted] });
  });
  context.mocks.api(webFilesContract.fileUrl, ({ respond }) => {
    return respond(200, {
      url: pasted.url!,
      downloadUrl: pasted.url!,
      publicUrl: null,
      expiresAt: "2099-01-01T00:00:00Z",
    });
  });
  const sent = context.mocks.deferred<ChatEventSendBody>();
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    sent.resolve(body);
    return respond(201, {
      threadId: body.threadId!,
      createdAt: "2026-12-01T00:00:00.000Z",
    });
  });
  await setupPage({ context, path });
  const editor = await screen.findByLabelText("Onboarding prompt");
  click(getAction("button", "Remove original.txt"));
  await user.click(editor);
  await user.paste(text);
  await screen.findByText(/pasted.text-1\.txt/iu);
  await waitFor(() => {
    expect(getAction("button", "Next")).toBeEnabled();
  });
  click(getAction("button", "Next"));
  const body = await sent.promise;
  expect(body.prompt).toContain(initial);
  expect(body.userMessage?.parts).toContainEqual(
    expect.objectContaining({
      type: "file",
      fileId: pasted.id,
      filenameSnapshot: pasted.filename,
    }),
  );
});
