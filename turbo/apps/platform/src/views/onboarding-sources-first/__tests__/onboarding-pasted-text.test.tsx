import { expect, test } from "vitest";
import { prefillsContract } from "@okouai/api-contracts/contracts/prefills";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { marketingHandoffsContract as legacyHandoffsContract } from "@okouai/api-contracts/contracts/marketing-handoffs";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import {
  type PersistedAttachment,
  chatEventsContract,
  type ChatEventSendBody,
} from "@okouai/api-contracts/contracts/chat-threads";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import {
  mockAutoRunModel,
  mockSubscriptionRunModel,
} from "../../../mocks/handlers/api-run-models.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { textContinuityDraft } from "../../okou-page/__tests__/chat-continuity-test-helpers.ts";
import {
  findAction,
  getAction,
  queryAction,
} from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
const context = testContext();
const hash = "a".repeat(64);
const task = "Keep this draft. ";
const storage = "https://onboarding-upload.example.test";

function legacyTask(template?: string) {
  const file = {
    hash,
    filename: "reference.txt",
    contentType: "text/plain",
    size: 4,
  };
  const attachment = {
    id: crypto.randomUUID(),
    filename: file.filename,
    contentType: file.contentType,
    size: file.size,
    url: "https://cdn.okou.io/artifacts/reference.txt",
  };
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  context.mocks.api(legacyHandoffsContract.resolve, ({ respond }) => {
    return respond(200, {
      version: 1,
      prompt: task,
      options: { template },
      files: [file],
    });
  });
  context.mocks.api(legacyHandoffsContract.import, ({ respond }) => {
    return respond(200, { files: [attachment] });
  });
  return "/onboarding?handoff=" + hash;
}

function artifactUploads(
  available = () => {
    return true;
  },
) {
  const files = new Map<string, PersistedAttachment>();
  const parts = new Map<string, Map<number, Uint8Array>>();
  const received = context.mocks.deferred<string>();
  context.mocks.api(uploadsContract.preparePrivate, ({ body, respond }) => {
    if (!available()) {
      return respond(503, {
        error: { code: "PROVIDER_UNAVAILABLE", message: "Upload unavailable" },
      });
    }
    const id = crypto.randomUUID();
    const file = {
      id,
      filename: body.filename,
      size: body.size,
      contentType: body.contentType,
      url: "http://localhost/api/web/file-url?file_id=" + id,
    };
    files.set(id, file);
    parts.set(id, new Map());
    const partSize = 5 * 1024 * 1024;
    return respond(
      200,
      body.multipart
        ? {
            ...file,
            multipart: {
              uploadId: id,
              partSize,
              parts: Array.from(
                { length: Math.ceil(file.size / partSize) },
                (_, index) => {
                  return {
                    partNumber: index + 1,
                    uploadUrl: `${storage}/${id}?part=${String(index + 1)}`,
                  };
                },
              ),
            },
          }
        : {
            ...file,
            uploadUrl: `${storage}/${id}`,
            uploadHeaders: {},
          },
    );
  });
  context.mocks.http.put(storage + "/:id", async ({ request, params }) => {
    const id = String(params.id);
    const index = Number(new URL(request.url).searchParams.get("part") ?? "1");
    const bytes = new Uint8Array(await request.arrayBuffer());
    parts.get(id)!.set(index, bytes);
    return new HttpResponse(null, { status: 200 });
  });
  const complete = (id: string) => {
    const bytes = [...parts.get(id)!.entries()]
      .sort(([a], [b]) => {
        return a - b;
      })
      .map(([, part]) => {
        return Buffer.from(part);
      });
    if (!received.settled()) {
      received.resolve(Buffer.concat(bytes).toString("utf8"));
    }
    return files.get(id)!;
  };
  context.mocks.api(uploadsContract.complete, ({ body, respond }) => {
    return respond(200, complete(body.id));
  });
  context.mocks.api(uploadsContract.completeMultipart, ({ body, respond }) => {
    return respond(200, complete(body.id));
  });
  return { received, files };
}

async function openEditor(text: string, prefill = false) {
  const id = "c7897d85-46e8-452a-ba78-c22f1053e0af";
  if (prefill) {
    context.mocks.api(prefillsContract.resolve, ({ respond }) => {
      return respond(200, { version: 1, prompt: text, files: [] });
    });
  }
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  await setupPage({
    context,
    path:
      "/onboarding?" +
      new URLSearchParams(prefill ? { prefill: id } : { prompt: text }),
  });
  return screen.findByLabelText("Onboarding prompt");
}
test.each([false, true])(
  "onboarding-pasted-text-005 the full pasted document reaches the first sent message (UUID draft %s)",
  async (prefill) => {
    const text = "abcde".repeat(5000);
    const original = "Reply with only the number 5.";
    const upload = artifactUploads();
    const user = userEvent.setup();
    const sent = context.mocks.deferred<{
      threadId: string;
      prompt: unknown;
      parts: unknown;
    }>();
    context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
      if (!body.threadId) {
        throw new Error("Missing chat destination");
      }
      if (!sent.settled()) {
        sent.resolve({
          threadId: body.threadId,
          prompt: body.prompt,
          parts: body.userMessage?.parts,
        });
      }
      return respond(201, {
        threadId: body.threadId,
        createdAt: "2026-11-01T00:00:00Z",
      });
    });
    const editor = await openEditor(original, prefill);
    await user.click(editor);
    await user.paste(text);
    await expect(upload.received.promise).resolves.toBe(text);
    const file = await screen.findByText(/pasted.text-1\.txt/i);
    const filename = file.textContent;
    if (!filename) {
      throw new Error("Missing uploaded filename");
    }
    await waitFor(() => {
      return expect(getAction("button", "Next")).toBeEnabled();
    });
    click(getAction("button", "Next"));
    const submitted = await sent.promise;
    expect(submitted.prompt).toBe(original);
    expect(submitted.parts).toContainEqual(
      expect.objectContaining({
        type: "file",
        filenameSnapshot: filename,
        fileId: [...upload.files.keys()][0],
      }),
    );
    await expect(screen.findByText(original)).resolves.toBeVisible();
    await expect(screen.findByText(filename)).resolves.toBeVisible();
    expect(location.pathname).toBe("/chats/" + submitted.threadId);
    expect(new URL(location.href).searchParams.has("handoff")).toBeFalsy();
  },
);
test.each(["handoff", "legacy-api", "prefill"] as const)(
  "an edited %s task sends the selected original file and pasted artifact together",
  async (transport) => {
    const upload = artifactUploads();
    const originalFiles = ["removed.txt", "retained.txt"].map(
      (filename, index) => {
        return {
          hash: String(index).repeat(64),
          filename,
          contentType: "text/plain",
          size: 4,
        };
      },
    );
    const imported = originalFiles.map((file) => {
      return {
        id: crypto.randomUUID(),
        url: "https://cdn.okou.io/artifacts/" + file.filename,
        filename: file.filename,
        contentType: file.contentType,
        size: file.size,
      };
    });
    const id = "c7897d85-46e8-452a-ba78-c22f1053e0af";
    context.mocks.data.onboardingStatus({
      needsOnboarding: true,
      onboardingComplete: false,
    });
    context.mocks.data.availableRunModels([
      mockAutoRunModel(),
      mockSubscriptionRunModel("gpt-6-astra"),
    ]);
    const createdManifests: unknown[] = [];
    const importedSources: { hash: string; indices: number[] | undefined }[] =
      [];
    const selectedHash = "b".repeat(64);
    if (transport !== "prefill") {
      context.mocks.api(legacyHandoffsContract.resolve, ({ respond }) => {
        return respond(200, {
          version: 1,
          prompt: task,
          options: { model: "gpt-6-astra" },
          files: originalFiles,
        });
      });
      context.mocks.api(legacyHandoffsContract.config, ({ respond }) => {
        return respond(200, {
          enabled: true,
          ...(transport === "handoff"
            ? { supportsFileSelection: true as const }
            : {}),
        });
      });
      context.mocks.api(legacyHandoffsContract.create, ({ body, respond }) => {
        createdManifests.push(body);
        return respond(200, {
          hash: selectedHash,
          shortHash: selectedHash.slice(0, 12),
        });
      });
      context.mocks.api(
        legacyHandoffsContract.import,
        ({ body, params, respond }) => {
          importedSources.push({ hash: params.hash, indices: body.indices });
          return respond(200, { files: [imported[1]!] });
        },
      );
    } else {
      context.mocks.api(prefillsContract.resolve, ({ respond }) => {
        return respond(200, {
          version: 1,
          prompt: task,
          model: "gpt-6-astra",
          files: originalFiles,
        });
      });
      context.mocks.api(prefillsContract.importFiles, ({ body, respond }) => {
        return respond(200, {
          files: body.indices.map((index) => {
            return imported[index]!;
          }),
        });
      });
    }
    const sent = context.mocks.deferred<ChatEventSendBody>();
    context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
      if (!sent.settled()) {
        sent.resolve(body);
      }
      return respond(201, {
        threadId: body.threadId!,
        createdAt: "2026-12-11T00:00:00Z",
      });
    });
    await setupPage({
      context,
      path:
        "/onboarding?" +
        new URLSearchParams({
          [transport === "prefill" ? "prefill" : "handoff"]:
            transport === "prefill" ? id : hash,
        }),
    });
    const editor = await screen.findByLabelText("Onboarding prompt");
    click(getAction("button", "Remove removed.txt"));
    const user = userEvent.setup();
    await user.click(editor);
    await user.paste("Synthetic appendix ".repeat(1000));
    await upload.received.promise;
    await fill(editor, "Summarize the corrected figures");
    click(getAction("button", "Presentation"));
    await waitFor(() => {
      return expect(getAction("button", "Next")).toBeEnabled();
    });
    click(getAction("button", "Next"));
    const body = await sent.promise;
    expect(createdManifests).toStrictEqual(
      transport === "legacy-api"
        ? [
            {
              version: 1,
              prompt: "",
              options: {},
              files: [originalFiles[1]],
            },
          ]
        : [],
    );
    expect(importedSources).toStrictEqual(
      transport === "prefill"
        ? []
        : [
            {
              hash: transport === "handoff" ? hash : selectedHash,
              indices: transport === "handoff" ? [1] : undefined,
            },
          ],
    );
    const parts = body.userMessage!.parts;
    expect(body.prompt).toBe(
      "Summarize the corrected figures\n\nPresent the findings as a concise presentation with key results, recommendations, and next steps.",
    );
    expect(
      parts.filter((part) => {
        return part.type === "file";
      }),
    ).toStrictEqual([
      expect.objectContaining({
        fileId: imported[1]!.id,
        filenameSnapshot: "retained.txt",
      }),
      expect.objectContaining({
        fileId: [...upload.files.keys()][0],
        filenameSnapshot: "Pasted text-1.txt",
      }),
    ]);
    expect(parts).toContainEqual({
      type: "model",
      selectedModel: "gpt-6-astra",
    });
    await expect(
      screen.findByText("retained.txt"),
    ).resolves.toBeInTheDocument();
    expect(location.pathname).toBe("/chats/" + body.threadId);
  },
);

test("an unavailable legacy attachment can be removed before retrying the edited task", async () => {
  const path = legacyTask();
  context.mocks.api(webFilesContract.fileUrl, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "File unavailable" },
    });
  });
  const sent = context.mocks.deferred<ChatEventSendBody>();
  context.mocks.api(chatEventsContract.send, ({ body, respond }) => {
    if (!sent.settled()) {
      sent.resolve(body);
    }
    return respond(201, {
      threadId: body.threadId!,
      createdAt: "2026-12-11T00:00:00Z",
    });
  });
  await setupPage({ context, path });
  const editor = await screen.findByLabelText("Onboarding prompt");
  await fill(editor, "Keep the revised task");
  click(getAction("button", "Document"));
  click(getAction("button", "Clear selection"));
  click(getAction("button", "Next"));
  await screen.findByText(
    "Your draft could not be sent. Check the selected files and try again.",
  );
  expect(editor).toHaveValue("Keep the revised task");
  click(getAction("button", "Remove reference.txt"));
  click(getAction("button", "Next"));
  const message = await sent.promise;
  expect(message.prompt).toBe("Keep the revised task");
  expect(message.userMessage!.parts).toStrictEqual([
    { type: "text", text: "Keep the revised task" },
  ]);
  await expect(
    screen.findByText("Keep the revised task"),
  ).resolves.toBeInTheDocument();
});

test("a retired legacy style leaves the edited task and attachment in an editable composer", async () => {
  const path = legacyTask("retired-onboarding-style");
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, textContinuityDraft("Existing workspace draft"));
  });
  await setupPage({ context, path });
  const editor = await screen.findByLabelText("Onboarding prompt");
  await fill(editor, "Keep the revised brief");
  click(getAction("button", "Next"));
  const composer = await screen.findByRole("textbox", { name: "Message" });
  await waitFor(() => {
    expect(composer).toHaveTextContent("Keep the revised brief");
    expect(composer).toHaveTextContent("Existing workspace draft");
  });
  expect(getAction("button", "Remove reference.txt")).toBeInTheDocument();
  await fill(composer, "The recovered task is editable");
  expect(composer).toHaveTextContent("The recovered task is editable");
  expect(location.pathname).toBe("/");
});

test("onboarding-pasted-text-007 retries exactly the retained text and removes either a successful or a failed paste", async () => {
  const user = userEvent.setup();
  const text = "unsubmitted data ".repeat(900);
  let available = false;
  const upload = artifactUploads(() => {
    return available;
  });
  const editor = await openEditor("Review the workbook.");
  await user.click(editor);
  await user.paste(text);
  await screen.findByText(/Could not upload/);
  expect(getAction("button", "Next")).toBeDisabled();
  available = true;
  click(await findAction("button", "Retry"));
  await expect(upload.received.promise).resolves.toBe(text);
  await waitFor(() => {
    return expect(getAction("button", "Next")).toBeEnabled();
  });
  click(getAction("button", "Remove Pasted text-1.txt"));
  expect(
    queryAction("button", "Remove Pasted text-1.txt"),
  ).not.toBeInTheDocument();
  expect(editor).toHaveValue("Review the workbook.");
  expect(getAction("button", "Next")).toBeEnabled();
  available = false;
  await user.click(editor);
  await user.paste(text);
  await screen.findByText(/Could not upload/);
  click(getAction("button", "Remove Pasted text-2.txt"));
  expect(screen.queryByText(/Could not upload/)).not.toBeInTheDocument();
  expect(
    queryAction("button", "Remove Pasted text-2.txt"),
  ).not.toBeInTheDocument();
  expect(editor).toHaveValue("Review the workbook.");
  expect(getAction("button", "Next")).toBeEnabled();
});
test("onboarding-pasted-text-008 mixed image and text clipboard keeps the oversized text inline", async () => {
  const user = userEvent.setup();
  const editor = await openEditor(task);
  await user.click(editor);
  const data = new DataTransfer();
  const content = "b".repeat(10_001);
  data.setData("text/plain", content);
  data.items.add(new File(["local pixels"], "scan.png", { type: "image/png" }));
  await user.paste(data);
  expect(editor).toHaveValue(task + content);
  expect(getAction("button", "Next")).toBeEnabled();
  expect(
    screen.queryByRole("list", { name: "Attachments" }),
  ).not.toBeInTheDocument();
});

test("onboarding-pasted-text-009 a reserved final attachment slot leaves the next paste in the editor", async () => {
  const user = userEvent.setup();
  const files = Array.from({ length: 9 }, (_, index) => {
    return {
      filename: "Reference-" + String(index) + ".txt",
      hash: index.toString(16).padStart(64, "0"),
      contentType: "text/plain",
      size: 20,
    };
  });
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  context.mocks.api(legacyHandoffsContract.resolve, ({ respond }) => {
    return respond(200, { version: 1, prompt: task, options: {}, files });
  });
  const held = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(uploadsContract.preparePrivate, async ({ respond }) => {
    if (!held.settled()) {
      held.resolve();
    }
    await release.promise;
    return respond(503, {
      error: { code: "PROVIDER_UNAVAILABLE", message: "Cancelled upload" },
    });
  });
  await setupPage({ context, path: "/onboarding?handoff=" + hash });
  const editor = await screen.findByLabelText("Onboarding prompt");
  const fallback = "Q".repeat(10_001);
  await user.click(editor);
  await user.keyboard("{End}");
  await user.paste("K".repeat(10_001));
  await held.promise;
  const remove = await findAction("button", "Remove Pasted text-1.txt");
  await user.click(editor);
  await user.keyboard("{End}");
  await user.paste(fallback);
  await expect(
    screen.findByText(/up to 10 files.*remains in the prompt/i),
  ).resolves.toBeVisible();
  expect(editor).toHaveValue(task + fallback);
  expect(getAction("button", "Next")).toBeDisabled();
  click(remove);
  await waitFor(() => {
    return expect(getAction("button", "Next")).toBeEnabled();
  });
  expect(screen.queryByText(/Pasted text-\d+\.txt/i)).not.toBeInTheDocument();
  for (const file of files) {
    expect(screen.getByText(file.filename)).toBeVisible();
  }
});
test("onboarding-pasted-text-010 a ten-megabyte UTF-8 document uploads intact at the inclusive limit", async () => {
  const bytes = 10 * 1024 * 1024;
  const text = "é".repeat((bytes - 2) / 2) + "\nZ";
  const upload = artifactUploads();
  const user = userEvent.setup();
  const editor = await openEditor(task);
  await user.click(editor);
  await user.paste(text);
  const uploaded = await upload.received.promise;
  const content = Buffer.from(uploaded, "utf8");
  expect(content.byteLength).toBe(bytes);
  expect(content.toString("utf8") === text).toBeTruthy();
  await expect(screen.findByText("Pasted text-1.txt")).resolves.toBeVisible();
  expect(editor).toHaveValue(task);
  await waitFor(() => {
    return expect(getAction("button", "Next")).toBeEnabled();
  });
});
test("onboarding-pasted-text-011 a paste one byte above the upload limit replaces the selected draft inline", async () => {
  const user = userEvent.setup();
  const editor = await openEditor(task);
  const text = "X".repeat(10 * 1024 * 1024 + 1);
  await user.click(editor);
  await user.keyboard("{Control>}a{/Control}");
  await user.paste(text);
  await expect(
    screen.findByText(/exceeds the 10 MB limit.*remains in the prompt/i),
  ).resolves.toBeVisible();
  expect(
    editor instanceof HTMLTextAreaElement && editor.value === text,
  ).toBeTruthy();
  expect(getAction("button", "Next")).toBeDisabled();
  expect(
    screen.queryByRole("list", { name: "Attachments" }),
  ).not.toBeInTheDocument();
});
test("onboarding-pasted-text-015 preview Skip cancels the ongoing text upload and opens the composer", async () => {
  const user = userEvent.setup();
  const ingress = context.mocks.deferred<Request>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    uploadsContract.preparePrivate,
    async ({ request, respond }) => {
      if (!ingress.settled()) {
        ingress.resolve(request);
      }
      await release.promise;
      return respond(503, {
        error: { code: "PROVIDER_UNAVAILABLE", message: "Cancelled upload" },
      });
    },
  );
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  await setupPage({
    context,
    host: "pr-40584-app-okou-app-preview.vm0.workers.dev",
    path: "/onboarding?prompt=Prepare+a+brief",
  });
  const editor = await screen.findByLabelText("Onboarding prompt");
  await user.click(editor);
  await user.paste("W".repeat(12_500));
  const req = await ingress.promise;
  expect(req.signal.aborted).toBeFalsy();
  click(await findAction("button", "Skip"));
  await expect(
    screen.findByRole("textbox", { name: "Message" }),
  ).resolves.toBeVisible();
  await waitFor(() => {
    return expect(req.signal.aborted).toBeTruthy();
  });
  expect(screen.queryByLabelText("Onboarding prompt")).not.toBeInTheDocument();
  expect(location.pathname).toBe("/");
});
