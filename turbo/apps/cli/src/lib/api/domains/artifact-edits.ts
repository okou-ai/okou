import { createHash } from "node:crypto";
import { createReadStream } from "node:fs";
import { stat } from "node:fs/promises";
import { Readable } from "node:stream";
import { MIMEType } from "node:util";
import { uuid } from "zod";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import {
  artifactReferencesContract,
  parseArtifactReference,
} from "@okouai/api-contracts/contracts/artifact-references";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  MAX_SINGLE_PUT_UPLOAD_BYTES,
  MAX_SINGLE_PUT_UPLOAD_LABEL,
} from "@okouai/core/upload-limits";
import { getPlatformOrigin } from "../../platform-url";
import {
  ApiRequestError,
  getClientConfig,
  handleError,
} from "../core/client-factory";
import { downloadFileFromUrl } from "../download-file-url";
import { inferWebUploadContentType } from "./web";

async function openEditableFile(target: string, source?: "download") {
  const config = await getClientConfig();
  let artifactId = target;
  if (!uuid().safeParse(target).success) {
    const ref = parseArtifactReference(target, await getPlatformOrigin());
    if (!ref) {
      throw new Error(
        "Use a catalog artifact ID or an /artifacts/ link from this workspace's App.",
      );
    }
    const resolved = await initClient(
      artifactReferencesContract,
      config,
    ).resolve({
      params: { reference: ref.hash + ref.extension },
      query: { kind: "editable-file" },
    });
    if (resolved.status !== 200)
      handleError(resolved, "Could not open the original file for editing");
    if (!resolved.body.editorArtifactId)
      throw new Error("File editing is unavailable for this link.");
    artifactId = resolved.body.editorArtifactId;
  }
  const client = initClient(artifactAccessContract, config);
  const result = await client.getEditableContent({
    params: { artifactId },
    query: { source },
  });
  if (result.status !== 200)
    handleError(result, "Could not open the original file for editing");
  if (result.body.kind !== "file") {
    throw new Error(
      "Use okou host clone and okou host --site to edit a hosted site.",
    );
  }
  return { client, file: result.body };
}

export async function downloadEditableFile(target: string, outPath: string) {
  const { file } = await openEditableFile(target, "download");
  if (!file.downloadUrl)
    throw new Error("The API did not return the source of this file revision.");
  const downloaded = await downloadFileFromUrl(
    {
      downloadUrl: file.downloadUrl,
      filename: file.filename,
      contentType: file.contentType,
      size: file.size,
    },
    outPath,
  );
  return {
    ...downloaded,
    filename: file.filename,
    artifactId: file.artifactId,
    revision: file.revision,
    url: file.viewUrl,
  };
}

export async function replaceArtifactFile(
  target: string,
  localPath: string,
  baseRevision: string,
) {
  if (!uuid().safeParse(baseRevision).success) {
    throw new Error(
      "Use the revision returned by okou artifact download --for-edit.",
    );
  }
  const { client, file } = await openEditableFile(target);
  if (file.revision !== baseRevision) {
    throw new ApiRequestError(
      "A newer version of the original exists. Download it and reapply your changes before saving.",
      "CONFLICT",
      409,
    );
  }
  const localType = inferWebUploadContentType(localPath);
  if (
    localType !== "application/octet-stream" &&
    localType !== inferWebUploadContentType(file.filename) &&
    localType !== new MIMEType(file.contentType).essence
  ) {
    throw new Error(
      `Save the replacement in the original file format (${file.contentType}).`,
    );
  }
  const stats = await stat(localPath);
  if (!stats.isFile()) {
    throw new ApiRequestError(
      `Not a regular file: ${localPath}`,
      "BAD_REQUEST",
      400,
    );
  }
  if (stats.size > MAX_SINGLE_PUT_UPLOAD_BYTES)
    throw new Error(`File is too large (max ${MAX_SINGLE_PUT_UPLOAD_LABEL}).`);
  const hash = createHash("sha256");
  for await (const chunk of createReadStream(localPath)) hash.update(chunk);
  const params = { artifactId: file.artifactId };
  const prepared = await client.prepareContentEdit({
    params,
    body: {
      baseRevision,
      content: { kind: "file", size: stats.size, sha256: hash.digest("hex") },
    },
  });
  if (prepared.status !== 200)
    handleError(prepared, "Could not prepare the revision");
  const { uploads, editId } = prepared.body;
  const [upload] = uploads;
  if (uploads.length !== 1 || upload?.path !== "/")
    throw new Error("Expected a single signed upload for the original file.");
  const stream = createReadStream(localPath);
  const response = await fetch(upload.url, {
    method: "PUT",
    body: Readable.toWeb(stream),
    duplex: "half",
    headers: {
      "content-length": String(stats.size),
      ...upload.headers,
    },
    redirect: "error",
  }).finally(() => {
    stream.destroy();
  });
  if (!response.ok)
    throw new Error(`File revision upload failed (HTTP ${response.status}).`);
  const saved = await client.commitContentEdit({
    params: { ...params, editId },
    body: undefined,
  });
  if (saved.status !== 200)
    handleError(saved, "Could not publish the revision");
  return {
    artifactId: file.artifactId,
    revision: saved.body.revision,
    url: file.viewUrl,
    filename: file.filename,
    contentType: file.contentType,
    size: stats.size,
  };
}
