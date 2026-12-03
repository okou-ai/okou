import {
  mockAutoRunModel,
  mockSubscriptionRunModel,
} from "../../../mocks/handlers/api-run-models.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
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
    const field = await screen.findByRole("textbox", { name: "Prompt" });
    expect(field).toHaveValue(initial);
    expect(imported).not.toHaveBeenCalled();
    expect(sent).not.toHaveBeenCalled();
    const picker = screen.getByRole("combobox");
    expect(picker).toHaveValue("gpt-6-astra");
    if (needsOnboarding) {
      fireEvent.change(picker, { target: { value: "" } });
    }
    expect(picker).toHaveValue(needsOnboarding ? "" : "gpt-6-astra");
    const checkbox = screen.getByRole("checkbox", { name: "first.txt" });
    click(checkbox);
    expect(checkbox).not.toBeChecked();
    await fill(field, "Use the corrected amount");
    const connector = screen.getByDisplayValue("gmail");
    await fill(connector, "slack");
    click(getAction("button", "Send"));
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
    expect(body.prompt).toContain(
      "Use the corrected amount [$slack](app://slack)",
    );
    expect(JSON.stringify(body)).toContain("second.txt");
    for (const hidden of [initial, "first.txt", "untrusted", id, "gmail"]) {
      expect(JSON.stringify(body)).not.toContain(hidden);
    }
  },
);
test("an unavailable preset model stays visible until the member chooses a usable model", async () => {
  valid();
  context.mocks.data.availableRunModels([mockAutoRunModel()]);
  await setupPage({ context, path });
  const picker = await screen.findByRole("combobox");
  expect(picker).toHaveValue("gpt-6-astra");
  expect(
    screen.getByText("The selected model is not available"),
  ).toBeInTheDocument();
  expect(getAction("button", "Send")).toBeDisabled();
  fireEvent.change(picker, { target: { value: "auto" } });
  expect(picker).toHaveValue("auto");
  expect(getAction("button", "Send")).toBeEnabled();
});

test("a member can remove an unavailable file and retry without sending previously restored attachments", async () => {
  valid();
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
  fireEvent.change(screen.getByRole("combobox"), { target: { value: "" } });
  click(getAction("button", "Send"));
  await screen.findByText(
    "Your draft could not be sent. Check the selected files and try again.",
  );
  expect(sent).not.toHaveBeenCalled();
  for (const filename of ["first.txt", "second.txt"]) {
    const checkbox = screen.getByRole("checkbox", { name: filename });
    click(checkbox);
    expect(checkbox).not.toBeChecked();
  }
  click(getAction("button", "Send"));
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
    path: path + "&redeemCode=roundtrip-test",
    featureSwitches: { [FeatureSwitchKey.MarketingPrefill]: false },
  });
  await screen.findByRole("heading", { name: "What kind of work do you do?" });
  expect(location.search).toBe("?redeemCode=roundtrip-test");
});

test("an enabled production member can review the restored prompt", async () => {
  valid();
  await setupPage({
    context,
    host: "app.okou.ai",
    path,
    featureSwitches: { [FeatureSwitchKey.MarketingPrefill]: true },
  });
  const prompt = await screen.findByRole("textbox", { name: "Prompt" });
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
    const editor = await screen.findByRole("textbox", { name: "Prompt" });
    expect(editor).toHaveValue("");
    expect(screen.getByRole("alert")).toHaveTextContent("expired");
    expect(getAction("button", "Send")).toBeDisabled();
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
