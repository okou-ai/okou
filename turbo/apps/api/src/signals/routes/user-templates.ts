import { command } from "ccstate";
import { userTemplatesContract } from "@okouai/api-contracts/contracts/user-templates";
import { userTemplates } from "@okouai/db/schema/user-template";
import { and, desc, eq, or } from "drizzle-orm";

import { conflict, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { createClerkReadContext } from "../external/clerk";
import { db$ } from "../external/db";
import {
  USER_TEMPLATE_PREVIEW_ASSET_PREFIX,
  userTemplateCoverKeys,
  userTemplatePageKeys,
  userTemplatePreviewAssetId,
  userTemplateStorageVersionId,
  userTemplateSummary,
  type UserTemplateRow,
} from "../services/user-template-data.service";
import { publishUserTemplate$ } from "../services/user-template-publish.service";
import { replaceUserTemplatePackage$ } from "../services/user-template-repackage.service";
import { templateArtifactBucket } from "../services/private-artifact-storage.service";
import {
  presentationTemplatePreviewPresignedUrlCacheKey,
  resolvePresentationTemplatePreviewPresignedUrls$,
  resolvedTemplatePreviewAssets,
  resolveTemplateCoverUrl$,
  resolveTemplatePreviewAssets$,
  type PresentationTemplatePreviewPresignedUrlRequest,
} from "../services/system-storage-presigned-url-cache.service";
import {
  accessibleTemplatePreviewAssets,
  deleteOwnedUserTemplate$,
  publishTemplateCatalogChangedSafely,
  resolveCatalogPreviewAssets$,
  templatePreviewAssetsForRow,
  templateReadAuth,
  templateWriteAuth,
  updateOwnedUserTemplateMetadata$,
} from "../services/template-package.service";
import { loadUserDisplayNames$ } from "../services/user-profile-directory.service";
import type { RouteEntry } from "../route-entry";

/** Publishing is done by the reverse run, not by the browser session. */
const templatePublishAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "user-template:write",
} as const;

function templateNotFound(templateId: string) {
  return notFound(`User template not found: ${templateId}`);
}

function visibleUserTemplatesWhere(auth: {
  readonly orgId: string;
  readonly userId: string;
}) {
  return and(
    eq(userTemplates.orgId, auth.orgId),
    or(
      eq(userTemplates.ownerUserId, auth.userId),
      eq(userTemplates.visibility, "organization"),
    ),
  );
}

const listVisibleUserTemplates$ = command(async ({ get }) => {
  const auth = get(organizationAuthContext$);
  return await get(db$)
    .select()
    .from(userTemplates)
    .where(visibleUserTemplatesWhere(auth))
    .orderBy(desc(userTemplates.createdAt));
});

const findVisibleUserTemplate$ = command(
  async ({ get }, templateId: string) => {
    const auth = get(organizationAuthContext$);
    const [selectedRow] = await get(db$)
      .select()
      .from(userTemplates)
      .where(
        and(eq(userTemplates.id, templateId), visibleUserTemplatesWhere(auth)),
      )
      .limit(1);
    return selectedRow ?? null;
  },
);

function userTemplatePreviewAssetsForRow(args: {
  readonly row: UserTemplateRow;
  readonly orgId: string;
}) {
  return templatePreviewAssetsForRow({
    prefix: USER_TEMPLATE_PREVIEW_ASSET_PREFIX,
    templateId: args.row.id,
    objectKeys: userTemplateCoverKeys(args.row),
    orgId: args.orgId,
  });
}

/**
 * The file the template was compiled from, signed the same way its pages are.
 *
 * Not reached through a preview asset id: an asset id is a handle a client
 * hands back to have one picture's URL reissued, and the detail this request
 * belongs to already carries the URL. Minting a second handle for a file the
 * reader has been handed anyway buys nothing.
 */
function userTemplateSourceRequest(args: {
  readonly row: UserTemplateRow;
  readonly orgId: string;
}): PresentationTemplatePreviewPresignedUrlRequest {
  const objectKey = args.row.sourceStorageKey;
  return {
    bucket: templateArtifactBucket(objectKey),
    objectKey,
    storageVersionId: userTemplateStorageVersionId(objectKey),
    resolvedOrgId: args.orgId,
    publicEndpoint: true,
  };
}

/**
 * Who owns these rows, named.
 *
 * Resolved per response rather than stored on the row: the identity provider
 * owns the name, so a copy taken at upload would keep showing the name someone
 * has since changed. One call covers every owner in the response, and the
 * 15-minute profile cache it reads means a catalog costs the provider nothing
 * for most of that window.
 */
const ownerDisplayNames$ = command(
  async (
    { set },
    rows: readonly UserTemplateRow[],
    signal: AbortSignal,
  ): Promise<ReadonlyMap<string, string>> => {
    return await set(
      loadUserDisplayNames$,
      rows.map((row) => {
        return row.ownerUserId;
      }),
      createClerkReadContext(),
      signal,
    );
  },
);

/** One owner name, for the summary shapes that answer about a single row. */
const ownerDisplayNameFor$ = command(
  async (
    { set },
    row: UserTemplateRow,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const names = await set(ownerDisplayNames$, [row], signal);
    return names.get(row.ownerUserId) ?? null;
  },
);

const userTemplateSummaryResponse$ = command(
  async (
    { get, set },
    args: {
      readonly row: UserTemplateRow;
      readonly organizationVisible: boolean;
    },
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const coverUrl = await set(
      resolveTemplateCoverUrl$,
      userTemplatePreviewAssetsForRow({ row: args.row, orgId: auth.orgId })[0],
    );
    signal.throwIfAborted();
    const ownerDisplayName = await set(ownerDisplayNameFor$, args.row, signal);
    signal.throwIfAborted();
    await publishTemplateCatalogChangedSafely(args.organizationVisible, auth);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: userTemplateSummary({
        row: args.row,
        coverUrl,
        userId: auth.userId,
        ownerDisplayName,
      }),
    };
  },
);

const publishBody$ = bodyResultOf(userTemplatesContract.publish);
const publishInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(publishBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(
    publishUserTemplate$,
    { orgId: auth.orgId, ownerUserId: auth.userId, body: bodyResult.data },
    signal,
  );
  signal.throwIfAborted();
  if (result.kind === "rejected") {
    return result.response;
  }
  // A fresh template is private, so only its owner needs to learn about it.
  return await set(
    userTemplateSummaryResponse$,
    { row: result.row, organizationVisible: false },
    signal,
  );
});

const listInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  const auth = get(organizationAuthContext$);
  const rows = await set(listVisibleUserTemplates$);
  signal.throwIfAborted();
  const resolvedByTemplateId = await set(resolveCatalogPreviewAssets$, {
    assetsByTemplateId: new Map(
      rows.map((row) => {
        return [
          row.id,
          userTemplatePreviewAssetsForRow({ row, orgId: auth.orgId }),
        ] as const;
      }),
    ),
  });
  signal.throwIfAborted();
  const ownerNames = await set(ownerDisplayNames$, rows, signal);
  signal.throwIfAborted();
  const catalog = rows.map((row) => {
    const previewAssets = resolvedByTemplateId.get(row.id) ?? [];
    return {
      ...userTemplateSummary({
        row,
        coverUrl: previewAssets[0]?.url ?? null,
        userId: auth.userId,
        ownerDisplayName: ownerNames.get(row.ownerUserId) ?? null,
      }),
      previewAssets,
    };
  });
  return { status: 200 as const, body: catalog };
});

const getParams$ = pathParamsOf(userTemplatesContract.get);
const getInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  const auth = get(organizationAuthContext$);
  const params = get(getParams$);
  const row = await set(findVisibleUserTemplate$, params.templateId);
  signal.throwIfAborted();
  if (!row) {
    return templateNotFound(params.templateId);
  }
  const previewAssets = userTemplatePreviewAssetsForRow({
    row,
    orgId: auth.orgId,
  });
  const sourceRequest = userTemplateSourceRequest({ row, orgId: auth.orgId });
  const urlsByCacheKey = await set(
    resolvePresentationTemplatePreviewPresignedUrls$,
    {
      requests: [
        ...previewAssets.map((asset) => {
          return asset.request;
        }),
        sourceRequest,
      ],
    },
  );
  signal.throwIfAborted();
  const resolvedPreviewAssets = resolvedTemplatePreviewAssets(
    previewAssets,
    urlsByCacheKey,
  );
  // Narrowed from the resolved covers rather than resolved again: for a deck
  // the two lists are the same objects, and an illustration's covers are its
  // examples, which are not pages and must not be stacked as them.
  const pageAssetIds = new Set(
    userTemplatePageKeys(row).map((pageKey) => {
      return userTemplatePreviewAssetId(row.id, pageKey);
    }),
  );
  const pageUrls = resolvedPreviewAssets.flatMap((asset) => {
    return pageAssetIds.has(asset.previewAssetId) ? [asset.url] : [];
  });
  const source = urlsByCacheKey.get(
    presentationTemplatePreviewPresignedUrlCacheKey(sourceRequest),
  );
  if (source === undefined) {
    throw new Error(`Source URL not resolved: ${row.id}`);
  }
  const ownerDisplayName = await set(ownerDisplayNameFor$, row, signal);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      // The cover comes from the resolved covers, not from the pages: they are
      // the same picture for a deck, and for an illustration only the former
      // has one.
      ...userTemplateSummary({
        row,
        coverUrl: resolvedPreviewAssets[0]?.url ?? null,
        userId: auth.userId,
        ownerDisplayName,
      }),
      pageUrls,
      sourceUrl: source.url,
      previewAssets: resolvedPreviewAssets,
    },
  };
});

const resolvePreviewUrlsBody$ = bodyResultOf(
  userTemplatesContract.resolvePreviewUrls,
);
const resolvePreviewUrlsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(resolvePreviewUrlsBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const rows = await set(listVisibleUserTemplates$);
    signal.throwIfAborted();
    const assets = await set(
      resolveTemplatePreviewAssets$,
      accessibleTemplatePreviewAssets({
        prefix: USER_TEMPLATE_PREVIEW_ASSET_PREFIX,
        rows,
        previewAssetIds: bodyResult.data.previewAssetIds,
        orgId: auth.orgId,
        objectKeysForRow: userTemplateCoverKeys,
      }),
    );
    signal.throwIfAborted();
    return { status: 200 as const, body: { assets } };
  },
);

const replacePackageParams$ = pathParamsOf(
  userTemplatesContract.replacePackage,
);
const replacePackageBody$ = bodyResultOf(userTemplatesContract.replacePackage);
const replacePackageInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const auth = get(organizationAuthContext$);
    const params = get(replacePackageParams$);
    const bodyResult = await get(replacePackageBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const result = await set(
      replaceUserTemplatePackage$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        templateId: params.templateId,
        packageFileId: bodyResult.data.packageFileId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "not-found") {
      return templateNotFound(params.templateId);
    }
    if (result.kind === "rejected") {
      return result.response;
    }
    if (result.kind === "conflict") {
      return conflict(
        "Template guidance changed during replacement; retry with the current template",
      );
    }
    // The guidance changed, not who can see it, so the same readers are told
    // as would be told about any other edit to this row.
    return await set(
      userTemplateSummaryResponse$,
      {
        row: result.row,
        organizationVisible: result.row.visibility === "organization",
      },
      signal,
    );
  },
);

const updateParams$ = pathParamsOf(userTemplatesContract.update);
const updateBody$ = bodyResultOf(userTemplatesContract.update);
const updateInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  const auth = get(organizationAuthContext$);
  const params = get(updateParams$);
  const bodyResult = await get(updateBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const mutation = await set(
    updateOwnedUserTemplateMetadata$,
    {
      orgId: auth.orgId,
      ownerUserId: auth.userId,
      templateId: params.templateId,
      title: bodyResult.data.title,
      visibility: bodyResult.data.visibility,
    },
    signal,
  );
  if (!mutation) {
    return templateNotFound(params.templateId);
  }
  const { row, previousVisibility } = mutation;
  // Either side of a visibility change has to reach the organization: making
  // a template private must retract it from members who can still see it.
  return await set(
    userTemplateSummaryResponse$,
    {
      row,
      organizationVisible:
        previousVisibility === "organization" ||
        row.visibility === "organization",
    },
    signal,
  );
});

const deleteParams$ = pathParamsOf(userTemplatesContract.delete);
const deleteInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  const auth = get(organizationAuthContext$);
  const params = get(deleteParams$);
  const deleted = await set(
    deleteOwnedUserTemplate$,
    {
      orgId: auth.orgId,
      ownerUserId: auth.userId,
      templateId: params.templateId,
    },
    signal,
  );
  if (!deleted) {
    return templateNotFound(params.templateId);
  }
  await publishTemplateCatalogChangedSafely(
    deleted.visibility === "organization",
    auth,
  );
  signal.throwIfAborted();
  return { status: 204 as const, body: undefined };
});

export const userTemplatesRoutes: readonly RouteEntry[] = [
  {
    route: userTemplatesContract.publish,
    handler: authRoute(templatePublishAuth, publishInner$),
  },
  {
    route: userTemplatesContract.list,
    handler: authRoute(templateReadAuth, listInner$),
  },
  {
    route: userTemplatesContract.get,
    handler: authRoute(templateReadAuth, getInner$),
  },
  {
    route: userTemplatesContract.resolvePreviewUrls,
    handler: authRoute(templateReadAuth, resolvePreviewUrlsInner$),
  },
  {
    route: userTemplatesContract.replacePackage,
    handler: authRoute(templatePublishAuth, replacePackageInner$),
  },
  {
    route: userTemplatesContract.update,
    handler: authRoute(templateWriteAuth, updateInner$),
  },
  {
    route: userTemplatesContract.delete,
    handler: authRoute(templateWriteAuth, deleteInner$),
  },
];
