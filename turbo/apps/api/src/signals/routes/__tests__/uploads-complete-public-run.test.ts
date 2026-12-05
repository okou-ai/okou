import AdmZip from "adm-zip";
import { randomUUID } from "node:crypto";
import { Readable } from "node:stream";
import { parsePresentationDelivery } from "@okouai/api-contracts/contracts/presentation-delivery";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { buildArtifactKey } from "../../../lib/file-url";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import { installHostedUploadTransport } from "./helpers/api-bdd-host-files";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

const context = testContext();

/** A minimal PowerPoint package; the upload journey does not read slide content. */
function presentationDeck(): Buffer {
  const zip = new AdmZip();
  zip.addFile(
    "[Content_Types].xml",
    Buffer.from(
      '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/></Types>',
    ),
  );
  zip.addFile(
    "ppt/presentation.xml",
    Buffer.from(
      '<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"><p:sldSz cx="12192000" cy="6858000"/></p:presentation>',
    ),
  );
  return zip.toBuffer();
}
const bdd = createBddApi(context);
const credentials = createRunExecutionCredentials(context, {
  preferences: false,
});
const ARTIFACTS_BUCKET = "test-user-artifacts";

interface StoredObject {
  readonly bucket: string;
  readonly key: string;
  readonly size: number;
  readonly contentType?: string;
  readonly lastModified: Date;
}

function uploadsBearerClient() {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  return setupApp({
    context,
    routes: uploadsCompleteRoutes,
  })(uploadsContract);
}

function mockActorMembership(actor: ApiTestUser): void {
  context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
    data: actor.orgId
      ? [
          {
            role: actor.orgRole ?? "org:admin",
            organization: { id: actor.orgId },
          },
        ]
      : [],
  });
}

function installUploadStorage(
  initialObjects: readonly {
    readonly bucket: string;
    readonly key: string;
    readonly size: number;
    readonly contentType?: string;
  }[] = [],
) {
  const objects = new Map<string, StoredObject>();
  const defaultDate = new Date("2026-01-01T00:00:00.000Z");

  function putObject(entry: {
    readonly bucket: string;
    readonly key: string;
    readonly size: number;
    readonly contentType?: string;
  }): void {
    objects.set(`${entry.bucket}/${entry.key}`, {
      ...entry,
      lastModified: defaultDate,
    });
  }

  for (const entry of initialObjects) {
    putObject(entry);
  }

  context.mocks.s3.send.mockImplementation((command: unknown) => {
    const name =
      typeof command === "object" && command !== null
        ? command.constructor.name
        : "";
    const input =
      typeof command === "object" &&
      command !== null &&
      "input" in command &&
      typeof command.input === "object" &&
      command.input !== null
        ? (command.input as {
            readonly Bucket?: unknown;
            readonly Key?: unknown;
            readonly Prefix?: unknown;
          })
        : undefined;
    const bucket = typeof input?.Bucket === "string" ? input.Bucket : "";
    const key = typeof input?.Key === "string" ? input.Key : "";
    const fullKey = `${bucket}/${key}`;

    if (name === "HeadObjectCommand") {
      const entry = objects.get(fullKey);
      if (!entry) {
        return Promise.reject(
          Object.assign(new Error(`Missing object: ${fullKey}`), {
            name: "NotFound",
            $metadata: { httpStatusCode: 404 },
          }),
        );
      }
      return Promise.resolve({
        ContentLength: entry.size,
        ContentType: entry.contentType,
        LastModified: entry.lastModified,
        Metadata: {},
      });
    }
    if (name === "GetObjectCommand") {
      const entry = objects.get(fullKey);
      if (!entry) {
        return Promise.reject(
          Object.assign(new Error(`Missing object: ${fullKey}`), {
            name: "NoSuchKey",
            $metadata: { httpStatusCode: 404 },
          }),
        );
      }
      const empty = Buffer.alloc(0);
      return Promise.resolve({
        ContentLength: entry.size,
        ContentType: entry.contentType,
        ETag: '"etag-1"',
        Body: Object.assign(Readable.from([empty]), {
          transformToString: () => {
            return Promise.resolve("");
          },
        }),
      });
    }
    if (name === "ListObjectsV2Command") {
      const prefix = typeof input?.Prefix === "string" ? input.Prefix : "";
      const contents = [...objects.values()]
        .filter((entry) => {
          return entry.bucket === bucket && entry.key.startsWith(prefix);
        })
        .map((entry) => {
          return {
            Key: entry.key,
            Size: entry.size,
            LastModified: entry.lastModified,
          };
        });
      return Promise.resolve({ Contents: contents });
    }
    if (name === "PutObjectCommand") {
      return Promise.resolve({ ETag: '"etag-1"' });
    }
    return Promise.resolve({});
  });

  return { putObject };
}

async function publishDeck(
  audience: "staff" | "external",
  preference: boolean | undefined,
  expectedReceipt: boolean,
) {
  const actor = bdd.user(
    audience === "staff" ? { orgId: createUniqueStaffOrgIdFixture() } : {},
  );
  if (!actor.orgId) {
    throw new Error("Expected a workspace for the deck");
  }
  const owner = await publicChatActor(context, { actor });
  if (preference !== undefined) {
    await updateFeatureSwitchesForUser(
      context,
      { ...actor, orgId: actor.orgId },
      {
        [FeatureSwitchKey.PresentationDeliveryActions]: preference,
      },
    );
    owner.ownsFeatureSwitches();
  }
  const run = await owner.sendChatRun(actor, {
    prompt: "Publish the quarterly slide deck",
  });
  const { execution, sandboxHeaders } = await owner.runExecution(run.runId);
  expect(
    execution.appendSystemPrompt?.includes("--presentation-output") ?? false,
  ).toBe(expectedReceipt);

  const bytes = presentationDeck();
  const filename = "quarterly-review.pptx";
  const contentType =
    "application/vnd.openxmlformats-officedocument.presentationml.presentation";
  const chat = createChatFilesBddApi(context);
  const bearer = `Bearer ${okouTokenFromExecution(execution)}`;
  const headers = { authorization: bearer };
  const fixture = createChatEventsFixture(context);
  const storage = fixture.chatCallbacks.acceptChatObjectStorage();
  installHostedUploadTransport(context, storage);
  mockActorMembership(actor);
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  const prepared = await accept(
    setupApp({ context, routes: uploadsPrepareRoutes })(
      uploadsContract,
    ).prepare({
      headers,
      body: {
        filename,
        contentType,
        size: bytes.byteLength,
        purpose: "artifact",
      },
    }),
    [200],
  );
  if (!("uploadUrl" in prepared.body)) {
    throw new Error("Expected a signed upload URL for the deck");
  }
  const signedUpload = await fetch(prepared.body.uploadUrl, {
    method: "PUT",
    headers: prepared.body.uploadHeaders,
    body: new Uint8Array(bytes),
  });
  expect(signedUpload.status).toBe(200);
  await fixture.completeChatRunOk(run.runId, sandboxHeaders);
  await flushWaitUntilForTest();

  const id = prepared.body.id;
  const plain = await chat.completeUploadWithBearer(bearer, { id }, [200]);
  for (let repeat = 0; repeat < 2; repeat += 1) {
    const published = await chat.completeUploadWithBearer(
      bearer,
      {
        id,
        presentationOutput: { kind: "deck" },
      },
      [200],
    );
    expect(published.body).toStrictEqual(plain.body);
  }
  expect(plain.body).toMatchObject({
    id,
    filename,
    contentType,
    size: bytes.byteLength,
    url: prepared.body.url,
  });
  const catalog = await chat.listArtifactCatalog(actor, {
    chatThreadId: run.threadId,
  });
  expect(catalog.artifacts).toMatchObject([
    { title: filename, kind: "presentation" },
  ]);
  const { events } = await chat.listThreadEvents(actor, run.threadId);
  const delivery = events.flatMap((event) => {
    if (event.eventType !== "output.followups" || event.runId !== run.runId) {
      return [];
    }
    const receipt = parsePresentationDelivery(event.content);
    return receipt ? [receipt] : [];
  });
  return {
    delivery,
    receipt: {
      fileId: id,
      filename,
      url: prepared.body.url,
      completedActions: [],
    },
  };
}

describe("POST /api/uploads/complete public run", () => {
  it(
    "pf-315 (1/4) publishes an opted-in staff member's deck with one delivery action receipt",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { delivery, receipt } = await publishDeck("staff", true, true);
      expect(delivery).toStrictEqual([receipt]);
    },
  );
  it(
    "pf-315 (2/4) publishes a staff member's deck with one delivery action receipt by default",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { delivery, receipt } = await publishDeck("staff", undefined, true);
      expect(delivery).toStrictEqual([receipt]);
    },
  );
  it(
    "pf-315 (3/4) publishes a staff member's deck after they explicitly turn off delivery actions",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { delivery } = await publishDeck("staff", false, false);
      expect(delivery).toStrictEqual([]);
    },
  );
  it(
    "pf-315 (4/4) publishes an external member's deck without staff delivery actions",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { delivery } = await publishDeck("external", undefined, false);
      expect(delivery).toStrictEqual([]);
    },
  );

  it(
    "uploads-complete-004 associates completed-run uploads with their owning thread and retains files after thread deletion",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = bdd.user();
      const execution = await credentials.forActor(actor);
      const webhooks = createWebhookCallbackApi(context);
      const sandboxHeaders = {
        authorization: `Bearer ${execution.sandboxToken}`,
      };
      await webhooks.requestAgentEvents(
        {
          runId: execution.runId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 0,
              message: { content: [{ type: "text", text: "Done" }] },
            },
          ],
        },
        sandboxHeaders,
        [200],
      );
      await webhooks.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode: 0,
          lastEventSequence: 0,
          completion: {
            cliAgentType: "pi",
            cliAgentSessionId: execution.threadId,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        sandboxHeaders,
        [200],
      );
      await flushWaitUntilForTest();

      const completedRunFileId = randomUUID();
      const deletedThreadFileId = randomUUID();
      const storage = installUploadStorage([
        {
          bucket: ARTIFACTS_BUCKET,
          key: buildArtifactKey(
            actor.userId,
            completedRunFileId,
            "completed-run.pdf",
          ),
          size: 512,
          contentType: "application/pdf",
        },
      ]);
      mockActorMembership(actor);
      const agentHeaders = { authorization: `Bearer ${execution.token}` };

      const firstCompleted = await accept(
        uploadsBearerClient().complete({
          headers: agentHeaders,
          body: { id: completedRunFileId },
        }),
        [200],
      );
      expect(firstCompleted.body).toMatchObject({
        id: completedRunFileId,
        filename: "completed-run.pdf",
      });

      const chat = createChatFilesBddApi(context);
      const threadCatalog = await chat.listArtifactCatalog(actor, {
        kind: "file",
        chatThreadId: execution.threadId,
      });
      expect(
        threadCatalog.artifacts.map((entry) => {
          return entry.title;
        }),
      ).toContain("completed-run.pdf");

      await chat.deleteThread(actor, execution.threadId);
      storage.putObject({
        bucket: ARTIFACTS_BUCKET,
        key: buildArtifactKey(
          actor.userId,
          deletedThreadFileId,
          "deleted-thread.pdf",
        ),
        size: 768,
        contentType: "application/pdf",
      });
      mockActorMembership(actor);

      const secondCompleted = await accept(
        uploadsBearerClient().complete({
          headers: agentHeaders,
          body: { id: deletedThreadFileId },
        }),
        [200],
      );
      expect(secondCompleted.body).toMatchObject({
        id: deletedThreadFileId,
        filename: "deleted-thread.pdf",
      });

      const remainingCatalog = await chat.listArtifactCatalog(actor, {
        kind: "file",
      });
      expect(
        remainingCatalog.artifacts.map((entry) => {
          return entry.title;
        }),
      ).toStrictEqual(
        expect.arrayContaining(["completed-run.pdf", "deleted-thread.pdf"]),
      );
    },
  );
});
