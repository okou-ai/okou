import { pullTemplate, resources } from "./helpers/run-resources";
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
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { presentationTemplatesRoutes } from "../presentation-templates";
import { userPreferencesRoutes } from "../user-preferences";
import { userTemplatesRoutes } from "../user-templates";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  okouTokenFromExecution,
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
  return readTemplateGuidanceBundle(object, {
    sha256: bundle.sha256,
    archiveBytes: bundle.archiveBytes,
  });
}

function namesAndGuidance(archive: Awaited<ReturnType<typeof archived>>) {
  return Object.fromEntries(
    archive.map(({ path, content }) => {
      return [path, content.toString("utf8")];
    }),
  );
}

async function guideFixtures(htmlPreference = false) {
  const owner = await publicChatActor(context);
  const { actor } = owner;
  const store = installS3Fixture(context);
  const model = owner.model;
  const custom = setupApp({ context, routes: userTemplatesRoutes })(
    userTemplatesContract,
  );
  const presentation = setupApp({
    context,
    routes: presentationTemplatesRoutes,
  })(presentationTemplatesContract);
  if (htmlPreference) {
    await owner.run(async () => {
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
    });
  }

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
      return { execution, receipt };
    },
    async deleteSelection(shelf: Shelf, id: string) {
      const client = shelf === "custom" ? custom : presentation;
      await accept(
        client.delete({ headers: signIn(actor), params: { templateId: id } }),
        [204],
      );
    },
  };
}

test(
  "template-guidance-publication-001 keeps an explicit PPTX request alongside imported HTML design and hosting guidance",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture = await guideFixtures(true);
    const files = [
      { path: "SKILL.md", content: "# Release deck guidance" },
      {
        path: "design-system.md",
        content: "Keep charts aligned to the baseline.",
      },
    ];
    const id = await fixture.publish("presentation", tarGz(files));
    const prompt =
      "Use this imported design and deliver the release deck as PPTX.";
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
      return (
        event.eventType === "input.prompt" && event.runId === receipt.runId
      );
    });
    if (request?.eventType !== "input.prompt") {
      throw new Error("Expected the selected template input to appear in chat");
    }
    expect(
      readPresentationPreferenceContext(request.userMessage),
    ).toStrictEqual({
      format: "html",
    });
    expect(execution.prompt).toContain(prompt);
    expect(execution.prompt).toContain("semantic HTML, CSS, and SVG");
    expect(execution.prompt).toContain("HTML-only");
    expect(execution.prompt).toContain(
      "platform's available conversion instructions",
    );
    expect(execution.prompt).toContain("okou host");
    expect(
      namesAndGuidance(
        await archived(fixture.store, execution, id, "presentation"),
      ),
    ).toStrictEqual({
      "SKILL.md": "# Release deck guidance",
      "design-system.md": "Keep charts aligned to the baseline.",
    });
  },
);

test.each(["custom", "presentation"] as const)(
  "limits %s guidance to authorized readers and honors deletion during a run",
  async (shelf) => {
    const scene = await guideFixtures();
    const id = await scene.publish(shelf, releaseGuidance("Release palette."));
    const { execution } = await scene.dispatch(shelf, id, "Use this template");
    const params = { kind: shelf, templateId: id };
    const other = createBddApi(context).user({ orgId: scene.actor.orgId });
    await accept(
      resources(context).template({ headers: signIn(other), params }),
      [404],
    );
    const guidance = await archived(scene.store, execution, id, shelf);
    expect(namesAndGuidance(guidance)).toStrictEqual({
      "SKILL.md": "# Release guidance",
      "design-system.md": "Release palette.",
    });
    await scene.deleteSelection(shelf, id);
    await accept(
      resources(context).template({
        headers: {
          authorization: `Bearer ${okouTokenFromExecution(execution)}`,
        },
        params,
      }),
      [404],
    );
  },
);

function releaseGuidance(palette: string) {
  return tarGz([
    { path: "SKILL.md", content: "# Release guidance" },
    { path: "design-system.md", content: palette },
  ]);
}

test("a Run receives both the selected template and a pending attachment verified at send time", async () => {
  const scene = await guideFixtures();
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
  const scene = await guideFixtures();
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

test("user-template-publish-018 refreshes a template on the same run when retained files have identical bytes", async () => {
  const scene = await guideFixtures();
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
  const { execution } = await scene.dispatch(
    "custom",
    id,
    "Prepare slides for the release",
  );
  const original = await archived(scene.store, execution, id, "custom");
  expect(namesAndGuidance(original)).toStrictEqual({
    ...retainedContents,
    [removed.path]: removed.content,
  });
  await scene.replace(id, tarGz(keep));
  const replacement = await archived(scene.store, execution, id, "custom");
  expect(namesAndGuidance(replacement)).toStrictEqual(retainedContents);
});
