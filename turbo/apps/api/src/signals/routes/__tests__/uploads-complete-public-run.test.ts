import { randomUUID } from "node:crypto";
import { Readable } from "node:stream";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { buildArtifactKey } from "../../../lib/file-url";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

const context = testContext();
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

describe("POST /api/uploads/complete public run", () => {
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
