import {
  runResourcesContract,
  TEMPLATE_KIND_HEADER,
} from "@okouai/api-contracts/contracts/run-resources";
import { templateGuidanceBundleSchema } from "@okouai/api-contracts/contracts/template-guidance-bundle";
import { contentBundleKey } from "@okouai/core/content-bundle";
import { presentationTemplates } from "@okouai/db/runtime/presentation-template";
import { userTemplates } from "@okouai/db/schema/user-template";
import { command, computed } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { env } from "../../lib/env";
import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { pathParamsOf } from "../context/request";
import { db$ } from "../external/db";
import { signPresignedGetUrl$ } from "../external/s3";
import type { RouteEntry } from "../route-entry";
import { artifactReferenceById } from "../services/artifact-mention.service";
import {
  templateAuth,
  visibleUserTemplatesWhere,
  visiblePresentationTemplatesWhere,
} from "../services/template-package.service";

const reference$ = artifactReferenceById(
  organizationAuthContext$,
  pathParamsOf(runResourcesContract.artifact),
);
const artifact$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const reference = await get(reference$);
  signal.throwIfAborted();
  return reference
    ? { status: 200 as const, body: { reference } }
    : notFound("Artifact unavailable");
});

const template$ = computed(async (get) => {
  const { kind, templateId } = get(pathParamsOf(runResourcesContract.template));
  const auth = get(organizationAuthContext$);
  const db = get(db$);
  const [row] = await (kind === "presentation"
    ? db
        .select({ bundle: presentationTemplates.guidanceBundle })
        .from(presentationTemplates)
        .where(
          and(
            eq(presentationTemplates.id, templateId),
            visiblePresentationTemplatesWhere(auth),
          ),
        )
    : db
        .select({
          bundle: userTemplates.guidanceBundle,
          templateKind: sql`${userTemplates.manifest}->>'kind'`.mapWith(
            pgTextDecoder,
          ),
        })
        .from(userTemplates)
        .where(
          and(
            eq(userTemplates.id, templateId),
            visibleUserTemplatesWhere(auth),
          ),
        ));
  if (!row) {
    return null;
  }
  return {
    bundle: templateGuidanceBundleSchema.parse(row.bundle),
    kind: "templateKind" in row ? row.templateKind : kind,
  };
});
const pullTemplate$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const template = await get(template$);
  signal.throwIfAborted();
  if (!template) {
    return notFound("Template unavailable");
  }
  const downloadUrl = await set(signPresignedGetUrl$, {
    bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
    key: contentBundleKey(template.bundle.sha256),
    publicEndpoint: true,
    expiresInSeconds: 60,
    responseCacheControl: "private, no-store",
  });
  signal.throwIfAborted();
  set(setResHeader$, TEMPLATE_KIND_HEADER, template.kind);
  return { status: 200 as const, body: { ...template.bundle, downloadUrl } };
});
export const runResourceRoutes: readonly RouteEntry[] = [
  {
    route: runResourcesContract.artifact,
    handler: authRoute(
      { requireOrganization: true, agentAccess: true },
      artifact$,
    ),
  },
  {
    route: runResourcesContract.template,
    handler: authRoute(templateAuth, pullTemplate$),
  },
];
