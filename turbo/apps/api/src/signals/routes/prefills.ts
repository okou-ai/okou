import { command } from "ccstate";
import {
  prefillManifestSchema,
  prefillsContract,
} from "@okouai/api-contracts/contracts/prefills";
import { env } from "../../lib/env";
import {
  badRequestMessage,
  notFound,
  resourceUnavailable,
} from "../../lib/error";
import { normalizeWebUploadContentType } from "../../lib/uploads-constants";
import { requiredAuthContext$ } from "../auth/auth-context";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import {
  downloadS3BufferWithMaxBytes$,
  isS3NotFoundError,
  listS3Objects$,
  S3ObjectSizeLimitError,
  s3ObjectHead$,
} from "../external/s3";
import type { RouteEntry } from "../route-entry";
import { importMarketingFiles$ } from "../services/marketing-handoff.service";
import { rejectSuspendedOrg$ } from "../services/org-suspension.service";
import { safeJsonParse, settle } from "../utils";

const unavailable = () => {
  return notFound("This prefill link has expired or is invalid");
};

const readPrefill$ = command(
  async ({ set }, id: string, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = await set(requiredAuthContext$, {}, signal);
    if ("status" in auth) {
      return auth;
    }
    if (auth.tokenType !== "session") {
      return resourceUnavailable("A browser session is required");
    }
    const bucket = env("R2_PREFILL_BUCKET_NAME");
    if (!bucket) {
      return unavailable();
    }
    if (
      [
        env("R2_MARKETING_HANDOFF_BUCKET_NAME"),
        env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME"),
        env("R2_USER_ARTIFACTS_BUCKET_NAME"),
        env("R2_STATIC_BUCKET_NAME"),
        env("R2_USER_STORAGES_BUCKET_NAME"),
        env("R2_HOSTED_SITES_BUCKET_NAME"),
      ].includes(bucket)
    ) {
      throw new Error("Prefills require a dedicated private bucket");
    }
    const prefix = `v1/${id.toLowerCase()}`;
    const read = await settle(
      set(
        downloadS3BufferWithMaxBytes$,
        { bucket, key: prefix + "/manifest.json", maxBytes: 128 * 1024 },
        signal,
      ),
      signal,
    );
    if (!read.ok) {
      if (
        isS3NotFoundError(read.error) ||
        read.error instanceof S3ObjectSizeLimitError
      ) {
        return unavailable();
      }
      throw read.error;
    }
    const parsed = prefillManifestSchema.safeParse(
      safeJsonParse(read.value.toString("utf8")),
    );
    if (!parsed.success) {
      return unavailable();
    }
    const manifest = {
      ...parsed.data,
      files: parsed.data.files.map((file) => {
        return {
          ...file,
          contentType: normalizeWebUploadContentType(file.contentType),
        };
      }),
    };
    const files = manifest.files.map((file, index) => {
      return {
        file,
        index,
        key: `${prefix}/files/${index}`,
      };
    });
    const [only] = files;
    if (files.length > 1) {
      const objects = await set(
        listS3Objects$,
        bucket,
        `${prefix}/files/`,
        signal,
      );
      signal.throwIfAborted();
      const sizes = new Map(
        objects.map(({ key, size }) => {
          return [key, size] as const;
        }),
      );
      if (
        files.some(({ key, file }) => {
          return sizes.get(key) !== file.size;
        })
      ) {
        return unavailable();
      }
    } else if (only) {
      const head = await set(s3ObjectHead$, bucket, only.key, signal);
      signal.throwIfAborted();
      if (head.kind === "missing" || head.contentLength !== only.file.size) {
        return unavailable();
      }
    }
    return { auth, bucket, manifest, files };
  },
);

const resolve$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(prefillsContract.resolve));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const result = await set(readPrefill$, body.data.id, signal);
  return "status" in result
    ? result
    : { status: 200 as const, body: result.manifest };
});

const importFiles$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(prefillsContract.importFiles));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { id, intentId, indices } = body.data;
  const result = await set(readPrefill$, id, signal);
  if ("status" in result) {
    return result;
  }
  const { orgId, userId } = result.auth;
  if (!orgId) {
    return resourceUnavailable("Choose a workspace before sending files");
  }
  const rejected = await set(rejectSuspendedOrg$, orgId, signal);
  if (rejected) {
    return rejected;
  }
  const files = [];
  for (const index of indices) {
    const entry = result.files[index];
    if (!entry) {
      return badRequestMessage("Invalid attachment selection");
    }
    files.push(entry);
  }
  const imported = await set(
    importMarketingFiles$,
    {
      bucket: result.bucket,
      hash: id.toLowerCase(),
      intentId,
      files,
      orgId,
      userId,
    },
    signal,
  );
  return { status: 200 as const, body: { files: imported } };
});
const smallBody = {
  maxBytes: 2048,
  tooLargeMessage: "Prefill request is too large",
} as const;
export const prefillRoutes: readonly RouteEntry[] = [
  {
    route: prefillsContract.resolve,
    handler: resolve$,
    requestBodyPolicy: smallBody,
  },
  {
    route: prefillsContract.importFiles,
    handler: importFiles$,
    requestBodyPolicy: smallBody,
  },
];
