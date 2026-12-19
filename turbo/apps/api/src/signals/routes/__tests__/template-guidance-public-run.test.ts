import { pullTemplate, resources } from "./helpers/run-resources";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import type { GenerationTemplateRequest } from "@okouai/api-contracts/contracts/chat-threads";
import { readPresentationPreferenceContext } from "@okouai/api-contracts/contracts/presentation-preference-context";
import { presentationTemplatesContract } from "@okouai/api-contracts/contracts/presentation-templates";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { userTemplatesContract } from "@okouai/api-contracts/contracts/user-templates";
import { formatUserPresentationTemplateId } from "@okouai/core/presentation-template-selection";
import { readTemplateGuidanceBundle } from "@okouai/core/template-guidance-bundle";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatEventsRoutes } from "../chat-events";
import { presentationTemplatesRoutes } from "../presentation-templates";
import { userPreferencesRoutes } from "../user-preferences";
import { userTemplatesRoutes } from "../user-templates";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  userMessageWithTemplate,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import {
  installS3Fixture,
  tarGz,
  uploadTemplateFile,
  type Fixture,
} from "./helpers/template-publish-fixture";

const context = testContext();
const pptx =
  "application/vnd.openxmlformats-officedocument.presentationml.presentation";
const gzip = "application/gzip";
type Engine = "claude-code" | "codex" | "pi";
type Shelf = "custom" | "presentation";

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function formatSelection(shelf: Shelf, id: string): GenerationTemplateRequest {
  if (shelf === "custom") {
    return { type: "custom", selection: { userTemplateId: id } };
  }
  return {
    type: "presentation",
    selection: { templateId: formatUserPresentationTemplateId(id) },
  };
}

async function archived(
  fixture: Fixture,
  execution: RunnerExecutionInput,
  id: string,
  shelf: Shelf,
) {
  const bundle = await pullTemplate(context, execution, id, shelf);
  const object = fixture.readSignedObject(bundle.downloadUrl);
  return {
    size: bundle.archiveBytes,
    files: readTemplateGuidanceBundle(object, {
      sha256: bundle.sha256,
      archiveBytes: bundle.archiveBytes,
    }),
    sha: bundle.sha256,
  };
}

function namesAndGuidance(archive: Awaited<ReturnType<typeof archived>>) {
  return Object.fromEntries(
    archive.files.map(({ path, content }) => {
      return [path, content.toString("utf8")];
    }),
  );
}

async function guideFixtures(engine: Engine, deckFormat?: "pptx" | "html") {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  const store = installS3Fixture(context);
  // Personal Codex subscriptions run on native Codex; only Auto runs on Pi.
  const model =
    engine === "claude-code"
      ? "claude-fable-5-1"
      : engine === "codex"
        ? "gpt-6-luna"
        : null;
  const custom = setupApp({ context, routes: userTemplatesRoutes })(
    userTemplatesContract,
  );
  const presentation = setupApp({
    context,
    routes: presentationTemplatesRoutes,
  })(presentationTemplatesContract);
  const send = setupApp({ context, routes: chatEventsRoutes })(
    chatEventsContract,
  );
  await owner.run(async () => {
    if (engine === "codex") {
      mockCodexDeviceAuthProvider();
      const auth = createAuthDeviceApiActions(context);
      const started = await auth.requestCodexStart(actor, "personal", [200], {
        mode: "add",
      });
      if (started.status !== 200) {
        throw new Error("Expected a personal Codex device sign-in");
      }
      await auth.requestCodexComplete(actor, started.body.sessionToken, [200]);
    }
    if (deckFormat) {
      const preferences = setupApp({ context, routes: userPreferencesRoutes })(
        userPreferencesContract,
      );
      await accept(
        preferences.update({
          headers: signIn(actor),
          body: { presentationFormat: "html" },
        }),
        [200],
      );
    }
  });

  function upload(filename: string, contentType: string, bytes: Buffer) {
    return uploadTemplateFile(
      context,
      actor,
      store,
      { filename, contentType },
      bytes,
    );
  }

  function packageUpload(archive: Buffer) {
    return upload("brand-guidance.tar.gz", gzip, archive);
  }

  async function publish(shelf: Shelf, archive: Buffer) {
    const sourceFileId = await upload(
      "release-deck.pptx",
      pptx,
      Buffer.from("deck fixture"),
    );
    const pageFileId = await upload(
      "page.png",
      "image/png",
      Buffer.from("page fixture"),
    );
    const packageFileId = await packageUpload(archive);
    const common = {
      title: "Release planning guidance",
      sourceFileId,
      pageFileIds: [pageFileId],
      packageFileId,
    };
    const publication =
      shelf === "custom"
        ? await accept(
            custom.publish({
              headers: signIn(actor),
              body: { ...common, kind: "presentation" },
            }),
            [200],
          )
        : await accept(
            presentation.publish({ headers: signIn(actor), body: common }),
            [200],
          );
    return publication.body.id;
  }

  return {
    owner,
    actor,
    store,
    model,
    publish,
    async replace(id: string, archive: Buffer) {
      const packageFileId = await packageUpload(archive);
      await accept(
        custom.replacePackage({
          headers: signIn(actor),
          params: { templateId: id },
          body: { packageFileId },
        }),
        [200],
      );
    },
    async dispatch(shelf: Shelf, id: string, prompt: string) {
      const receipt = await owner.sendChatRun(actor, {
        prompt,
        model,
        template: formatSelection(shelf, id),
      });
      const execution = await owner.executionInput(receipt.runId);
      expect(execution.cliAgentType).toBe(engine);
      return { execution, receipt };
    },
    async deleteAndCheckStaleSelection(shelf: Shelf, id: string) {
      const client = shelf === "custom" ? custom : presentation;
      await accept(
        client.delete({ headers: signIn(actor), params: { templateId: id } }),
        [204],
      );
      const prompt = "Use the template shown in the old selection";
      const stale = await accept(
        send.send({
          headers: signIn(actor),
          body: {
            prompt,
            model,
            hasTextContent: true,
            userMessage: userMessageWithTemplate(
              prompt,
              formatSelection(shelf, id),
            ),
          },
        }),
        [201],
      );
      await flushWaitUntilForTest();
      const events = await readProjectedChatEvents(context, {
        threadId: stale.body.threadId,
        headers: signIn(actor),
      });
      expect(
        events.some((event) => {
          return event.eventType === "input.prompt" && !!event.runId;
        }),
      ).toBeTruthy();
      await accept(
        resources(context).template({
          headers: signIn(actor),
          params: { kind: shelf, templateId: id },
        }),
        [404],
      );
    },
  };
}

async function importedHtml(format: "pptx" | "html") {
  const fixture = await guideFixtures("claude-code", format);
  const files = [
    { path: "SKILL.md", content: "# Release deck guidance" },
    {
      path: "design-system.md",
      content: "Keep charts aligned to the baseline.",
    },
  ];
  const id = await fixture.publish("presentation", tarGz(files));
  const prompt =
    format === "pptx"
      ? "Use this imported design and deliver the release deck as PPTX."
      : "Use this imported design for the weekly planning deck.";
  const { execution, receipt } = await fixture.dispatch(
    "presentation",
    id,
    prompt,
  );
  const events = await readProjectedChatEvents(context, {
    threadId: receipt.threadId,
    headers: signIn(fixture.actor),
  });
  const request = events.find((event) => {
    return event.eventType === "input.prompt" && event.runId === receipt.runId;
  });
  if (request?.eventType !== "input.prompt") {
    throw new Error("Expected the selected template input to appear in chat");
  }
  expect(readPresentationPreferenceContext(request.userMessage)).toStrictEqual({
    format: "html",
  });
  expect(execution.prompt).toContain(prompt);
  expect(execution.prompt).toContain("semantic HTML, CSS, and SVG");
  expect(execution.prompt).toContain("HTML-only");
  expect(execution.prompt).toContain(
    "platform's available conversion instructions",
  );
  expect(execution.prompt).toContain("okou host");
  expect(execution.appendSystemPrompt ?? "").not.toContain(
    "semantic HTML, CSS, and SVG",
  );
  expect(
    namesAndGuidance(
      await archived(fixture.store, execution, id, "presentation"),
    ),
  ).toStrictEqual({
    "SKILL.md": "# Release deck guidance",
    "design-system.md": "Keep charts aligned to the baseline.",
  });
}

async function publicationLifecycle(shelf: Shelf, engine: Engine) {
  const fixture = await guideFixtures(engine);
  const original = [
    { path: "SKILL.md", content: "# Original release guidance" },
    { path: "retired.txt", content: "Old campaign palette" },
    { path: "design-system.md", content: "Keep the current palette." },
  ];
  const id = await fixture.publish(shelf, tarGz(original));
  const other = createBddApi(context).user({ orgId: fixture.actor.orgId });
  await accept(
    resources(context).template({
      headers: signIn(other),
      params: { kind: shelf, templateId: id },
    }),
    [404],
  );
  const first = await fixture.dispatch(
    shelf,
    id,
    "Plan a release with the current template",
  );
  expect(first.execution.startupInputs.memory).not.toBeNull();
  const before = await archived(fixture.store, first.execution, id, shelf);
  if (shelf === "custom") {
    await fixture.replace(
      id,
      tarGz([
        { path: "SKILL.md", content: "# Updated release guidance" },
        { path: "design-system.md", content: "Use the updated palette." },
      ]),
    );
  }
  const second = await fixture.dispatch(
    shelf,
    id,
    "Plan a second release with the selected template",
  );
  const after = await archived(fixture.store, second.execution, id, shelf);
  expect(namesAndGuidance(before)).toStrictEqual({
    "SKILL.md": "# Original release guidance",
    "retired.txt": "Old campaign palette",
    "design-system.md": "Keep the current palette.",
  });
  if (shelf === "custom") {
    expect(after.sha).not.toBe(before.sha);
    const refreshed = await archived(fixture.store, first.execution, id, shelf);
    expect(refreshed.sha).toBe(after.sha);
    expect(namesAndGuidance(after)).toStrictEqual({
      "SKILL.md": "# Updated release guidance",
      "design-system.md": "Use the updated palette.",
    });
  } else {
    expect(after.sha).toBe(before.sha);
  }
  await fixture.deleteAndCheckStaleSelection(shelf, id);
}

test(
  "template-guidance-publication-001 keeps an explicit PPTX request with an imported HTML design",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(importedHtml("pptx")).resolves.toBeUndefined();
  },
);

test(
  "template-guidance-publication-002 keeps imported HTML guidance and the normal hosting path",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(importedHtml("html")).resolves.toBeUndefined();
  },
);

test(
  "template-guidance-publication-012 fetches Claude Code guidance across a custom template replacement and deletion",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      publicationLifecycle("custom", "claude-code"),
    ).resolves.toBeUndefined();
  },
);

test(
  "template-guidance-publication-013 fetches Codex guidance across a custom template replacement and deletion",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      publicationLifecycle("custom", "codex"),
    ).resolves.toBeUndefined();
  },
);

test(
  "template-guidance-publication-014 fetches Pi guidance across a custom template replacement and deletion",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(publicationLifecycle("custom", "pi")).resolves.toBeUndefined();
  },
);

test(
  "template-guidance-publication-017 reuses imported presentation guidance in Claude Code and rejects a stale pull",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      publicationLifecycle("presentation", "claude-code"),
    ).resolves.toBeUndefined();
  },
);

test(
  "template-guidance-publication-018 reuses imported presentation guidance in Codex and rejects a stale pull",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      publicationLifecycle("presentation", "codex"),
    ).resolves.toBeUndefined();
  },
);

test(
  "template-guidance-publication-019 reuses imported presentation guidance in Pi and rejects a stale pull",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      publicationLifecycle("presentation", "pi"),
    ).resolves.toBeUndefined();
  },
);

function releaseGuidance(palette: string) {
  return tarGz([
    { path: "SKILL.md", content: "# Release guidance" },
    { path: "design-system.md", content: palette },
  ]);
}

test("a Run receives both the selected template and a pending attachment verified at send time", async () => {
  const scene = await guideFixtures("claude-code");
  const id = await scene.publish(
    "custom",
    releaseGuidance("Use green headings."),
  );
  const chat = createChatFilesBddApi(context);
  const filename = "notes.txt";
  const contentType = "text/plain";
  const body = Buffer.from("Release notes");
  const prepared = await chat.prepareUpload(scene.actor, {
    filename,
    contentType,
    size: body.length,
  });
  if (!("uploadUrl" in prepared)) {
    throw new Error("Expected a single-part upload");
  }
  // Send before completing the upload so the API must verify the object.
  scene.store.put(prepared.uploadUrl, body, contentType);
  const prompt = "Prepare slides from these notes";
  const message = userMessageWithTemplate(
    prompt,
    formatSelection("custom", id),
  );
  const { runId } = await scene.owner.sendChatRun(scene.actor, {
    model: scene.model,
    prompt,
    userMessage: {
      ...message,
      parts: [
        ...message.parts,
        {
          type: "file",
          fileId: prepared.id,
          filenameSnapshot: filename,
          contentType,
        },
      ],
    },
  });
  const execution = await scene.owner.executionInput(runId);
  expect(execution.prompt).toContain("[Web file] notes.txt (text/plain)");
  expect(
    namesAndGuidance(await archived(scene.store, execution, id, "custom")),
  ).toStrictEqual({
    "SKILL.md": "# Release guidance",
    "design-system.md": "Use green headings.",
  });
});

test("a queued follow-up resolves its selected template when the thread becomes available", async () => {
  const scene = await guideFixtures("claude-code");
  const id = await scene.publish(
    "custom",
    releaseGuidance("Use blue headings."),
  );
  const waiting = await scene.owner.queueChatRun(scene.actor, {
    model: scene.model,
    prompt: "Prepare slides with the selected template",
    template: formatSelection("custom", id),
  });

  await scene.replace(id, releaseGuidance("Use green headings."));
  const { runId } = await waiting.launch();
  const execution = await scene.owner.executionInput(runId);
  expect(
    namesAndGuidance(await archived(scene.store, execution, id, "custom")),
  ).toStrictEqual({
    "SKILL.md": "# Release guidance",
    "design-system.md": "Use green headings.",
  });
});

test(
  "user-template-publish-018 replaces a package when the retained files have identical bytes",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await guideFixtures("claude-code");
    const retainedContents = {
      "SKILL.md": "# Apply the approved slide guidance\n",
      "design-system.md": "Set heading text in blue.\n",
    };
    const keep = Object.entries(retainedContents).map(([path, content]) => {
      return { path, content };
    });
    const removed = {
      path: "swatches.md",
      content: "Retired launch palette.\n",
    };
    const id = await scene.publish("custom", tarGz([...keep, removed]));
    const runs = createRunsApi(context);
    async function consume(prompt: string) {
      const { execution, receipt } = await scene.dispatch("custom", id, prompt);
      expect(execution.appendSystemPrompt).toContain("okou host screenshot");
      expect(execution.appendSystemPrompt).toContain("previewImageUrl");
      const archive = await archived(scene.store, execution, id, "custom");
      await runs.requestCancelRun(scene.actor, receipt.runId, [200]);
      await flushWaitUntilForTest();
      return archive;
    }

    const original = await consume("Prepare slides for the first release");
    expect(namesAndGuidance(original)).toStrictEqual({
      ...retainedContents,
      [removed.path]: removed.content,
    });
    await scene.replace(id, tarGz(keep));
    const replacement = await consume(
      "Prepare slides after retiring the swatches",
    );
    expect(replacement.sha).not.toBe(original.sha);
    expect(namesAndGuidance(replacement)).toStrictEqual(retainedContents);
  },
);
