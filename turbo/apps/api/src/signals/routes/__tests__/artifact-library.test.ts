import { Readable } from "node:stream";
import {
  GetObjectCommand,
  HeadObjectCommand,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/contracts/artifact-library-previews";
import { describe, expect, it, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow, now, nowDate } from "../../../lib/time";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const files = createChatFilesBddApi(context);

function catalog() {
  return setupApp({ context, routes: artifactCatalogRoutes })(
    artifactCatalogContract,
  );
}

function previews() {
  return setupApp({ context, routes: artifactCatalogRoutes })(
    artifactLibraryPreviewsContract,
  );
}

function signIn(actor: ApiTestUser): { authorization: string } {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

/** The member uploads one artifact file one second after the previous one. */
async function upload(
  actor: ApiTestUser,
  filename: string,
  contentType = "text/plain",
): Promise<string> {
  mockNow(now() + 1000);
  const prepared = await files.prepareUpload(actor, {
    filename,
    contentType,
    size: 5,
    purpose: "artifact",
  });
  // The browser has written the bytes to R2; storage reports the object.
  context.mocks.s3.send.mockImplementation((command: unknown) => {
    if (command instanceof HeadObjectCommand) {
      return Promise.resolve({
        ContentLength: 5,
        ContentType: contentType,
        LastModified: nowDate(),
      });
    }
    if (command instanceof GetObjectCommand) {
      if (!command.input.Key?.startsWith("private-artifacts/")) {
        return Promise.reject(
          Object.assign(new Error("Missing object"), { name: "NoSuchKey" }),
        );
      }
      return Promise.resolve({
        ContentLength: 5,
        ContentType: contentType,
        LastModified: nowDate(),
        Body: Readable.from([Buffer.from("hello")]),
      });
    }
    if (command instanceof PutObjectCommand) {
      return Promise.resolve({ ETag: '"etag-1"' });
    }
    return Promise.resolve({});
  });
  await files.completeUpload(actor, { id: prepared.id });
  return prepared.id;
}

test("includes the persisted semantic categories in personal sync", async () => {
  const member = bdd.user({ orgRole: "org:member" });
  await upload(member, "notes.txt", "text/plain");
  await upload(member, "metrics.csv", "text/csv");
  await upload(
    member,
    "slides.pptx",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
  );
  await upload(member, "brief.pdf", "application/pdf");
  const { artifacts } = await files.listPersonalArtifacts(member);
  expect(artifacts).toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({
        title: "notes.txt",
        category: "document",
        kind: "file",
      }),
      expect.objectContaining({
        title: "metrics.csv",
        category: "spreadsheet",
        kind: "file",
      }),
      expect.objectContaining({
        title: "slides.pptx",
        category: "presentation",
        kind: "presentation",
      }),
      expect.objectContaining({
        title: "brief.pdf",
        category: "document",
        kind: "file",
      }),
    ]),
  );
});

describe("artifact library batch covers", () => {
  async function uploadImageArtifact(
    actor: ApiTestUser,
    filename: string,
  ): Promise<string> {
    await upload(actor, filename, "image/png");
    const listed = await files.listPersonalArtifacts(actor);
    const match = listed.artifacts.find((artifact) => {
      return artifact.title === filename;
    });
    if (!match) {
      throw new Error(`Expected catalog artifact for ${filename}`);
    }
    return match.id;
  }

  it("pf-152 serves completed private covers without another storage HEAD", async () => {
    const member = bdd.user({ orgRole: "org:member" });
    const artifactId = await uploadImageArtifact(member, "cover-ready.png");

    context.mocks.s3.send.mockImplementation((command: unknown) => {
      if (command instanceof HeadObjectCommand) {
        return Promise.reject(
          new Error("Batch preview resolution must not issue HeadObject"),
        );
      }
      return Promise.resolve({});
    });
    context.mocks.s3.getSignedUrl.mockResolvedValue(
      "https://r2.example.com/presigned/cover-ready.png",
    );

    const resolved = await accept(
      previews().resolve({
        headers: signIn(member),
        body: { artifactIds: [artifactId] },
      }),
      [200],
    );
    expect(resolved.headers.get("cache-control")).toBe("private, no-store");
    const outdated = await accept(
      previews().resolve({
        headers: signIn(member),
        body: {
          artifactIds: [artifactId],
          expected: [
            { id: artifactId, url: "https://example.com/outdated.png" },
          ],
        },
      }),
      [200],
    );
    expect(outdated.body.previews).toStrictEqual([]);
    expect(resolved.body.previews).toStrictEqual([
      {
        artifactId,
        url: "https://r2.example.com/presigned/cover-ready.png",
        expiresAt: expect.any(String),
        contentType: "image/png",
      },
    ]);
  });

  it("pf-153 does not reveal another owner, workspace, or deleted cover", async () => {
    const owner = bdd.user({ orgRole: "org:member" });
    const peer = bdd.user({ orgId: owner.orgId, orgRole: "org:member" });
    const outsider = bdd.user({ orgRole: "org:member" });

    const [liveId, deletedId, peerId, outsiderId] = [
      await uploadImageArtifact(owner, "owner-live.png"),
      await uploadImageArtifact(owner, "owner-deleted.png"),
      await uploadImageArtifact(peer, "peer-cover.png"),
      await uploadImageArtifact(outsider, "outsider-cover.png"),
    ];

    context.mocks.s3.send.mockImplementation((command: unknown) => {
      if (command instanceof GetObjectCommand) {
        return Promise.reject(
          Object.assign(new Error("NoSuchKey"), {
            name: "NoSuchKey",
            $metadata: { httpStatusCode: 404 },
          }),
        );
      }
      return Promise.resolve({});
    });
    await accept(
      catalog().delete({
        headers: signIn(owner),
        params: { artifactId: deletedId },
      }),
      [200],
    );

    context.mocks.s3.getSignedUrl.mockResolvedValue(
      "https://r2.example.com/presigned/owner-live.png",
    );
    const resolved = await accept(
      previews().resolve({
        headers: signIn(owner),
        body: { artifactIds: [liveId, deletedId, peerId, outsiderId] },
      }),
      [200],
    );
    expect(resolved.body.previews).toStrictEqual([
      {
        artifactId: liveId,
        url: "https://r2.example.com/presigned/owner-live.png",
        expiresAt: expect.any(String),
        contentType: "image/png",
      },
    ]);
  });
});
