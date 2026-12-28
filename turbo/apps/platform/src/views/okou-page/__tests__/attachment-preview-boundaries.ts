import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import {
  artifactSummary,
  hostedSiteArtifactDetail,
} from "./chat-navigation-artifact-test-helpers.ts";
import {
  artifactReferencePath,
  artifactReferencesContract,
} from "@okouai/api-contracts/contracts/artifact-references";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { setupPage } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  artifactFile,
  mockAttachmentChat,
  ATTACHMENT_THREAD_ID,
  type AttachmentChatEvent,
} from "./chat-attachment-test-helpers.ts";

export function listedSite(context: TestContext, url: string, title: string) {
  const summary = artifactSummary(crypto.randomUUID(), "hosted-site", title);
  const siteId = crypto.randomUUID();
  const slug = new URL(url).hostname.split(".")[0]!;
  context.mocks.api(artifactCatalogContract.get, ({ params, respond }) => {
    return params.artifactId === summary.id
      ? respond(
          200,
          hostedSiteArtifactDetail(
            { ...summary, aliasUrl: url },
            { siteId, slug, url },
          ),
        )
      : respond(404, {
          error: { code: "ARTIFACT_NOT_FOUND", message: "Missing site" },
        });
  });
  return artifactFile(slug + ".html", {
    id: siteId,
    artifactId: summary.id,
    url,
    title,
    aliasUrl: url,
    artifactKind: "hosted-site",
    contentType: "text/html",
  });
}

export function attachment(
  filename: string,
  contentType: string,
  id: string = crypto.randomUUID(),
) {
  const path = artifactReferencePath(id, filename);
  return {
    id,
    filename,
    contentType,
    path,
    url:
      "https://cdn.okou.io/artifacts/review/session/" +
      filename +
      "?revision=first",
  };
}
type PreviewFile = ReturnType<typeof attachment> & {
  voiceDurationSeconds?: number;
  previewImageUrl?: string;
};
export function fileParts(files: PreviewFile[]) {
  return files.map((f) => {
    return {
      type: "file" as const,
      fileId: f.id,
      filenameSnapshot: f.filename,
      contentType: f.contentType,
    };
  });
}
export function userRow(
  parts: UserMessageDocument["parts"],
): AttachmentChatEvent {
  return {
    role: "user",
    content: null,
    createdAt: "2026-09-04T10:00:00Z",
    userMessage: { version: 1, parts },
  };
}
export function assistantRow(content: string): AttachmentChatEvent {
  return { role: "assistant", content, createdAt: "2026-09-04T10:02:00Z" };
}
export function serveUploaded(context: TestContext, files: PreviewFile[]) {
  context.mocks.api(webFilesContract.fileUrl, ({ query, respond }) => {
    const file = files.find((f) => {
      return f.id === query.file_id;
    });
    if (!file) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Unknown file" },
      });
    }
    return respond(200, {
      url: file.url,
      downloadUrl: file.url,
      voiceDurationSeconds: file.voiceDurationSeconds,
      previewImageUrl: file.previewImageUrl,
      expiresAt: "2099-01-01T00:00:00.000Z",
      publicUrl: null,
    });
  });
}
export function serveReference(
  context: TestContext,
  file: PreviewFile,
  previewImageUrl?: string,
) {
  context.mocks.api(
    artifactReferencesContract.resolve,
    ({ params, respond }) => {
      if (file.path !== "/artifacts/" + params.reference) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Missing reference" },
        });
      }
      return respond(200, {
        artifactId: file.id,
        url: file.url,
        downloadUrl: file.url,
        filename: file.filename,
        contentType: file.contentType,
        expiresAt: "2099-01-01T00:00:00.000Z",
        target: {
          kind: file.contentType === "text/html" ? "html" : "file",
          id: file.id,
        },
        previewImageUrl,
      });
    },
  );
}
export function uploadedArtifact(
  file: Pick<PreviewFile, "id" | "filename" | "contentType">,
) {
  return artifactFile(file.filename, {
    id: file.id,
    url:
      "https://api.okou.ai/api/web/file-url?file_id=" +
      encodeURIComponent(file.id),
    contentType: file.contentType,
  });
}

export async function conversation(
  context: TestContext,
  options: NonNullable<Parameters<typeof mockAttachmentChat>[1]>,
) {
  const uploads = (options.chatEvents ?? [])
    .flatMap((event) => {
      return event.userMessage?.parts ?? [];
    })
    .filter((part) => {
      return part.type === "file";
    })
    .map((part) => {
      return uploadedArtifact({
        id: part.fileId,
        filename: part.filenameSnapshot,
        contentType: part.contentType,
      });
    });
  mockAttachmentChat(context, {
    ...options,
    artifacts: [...(options.artifacts ?? []), ...uploads],
  });
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    host: "app.okou.ai",
  });
}
