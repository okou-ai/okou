import { command } from "ccstate";
import { presentationTemplatesContract } from "@okouai/api-contracts/contracts/presentation-templates";
import { presentationTemplates } from "@okouai/db/runtime/presentation-template";
import { and, desc, eq, or } from "drizzle-orm";

import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$ } from "../external/db";
import {
  PRESENTATION_TEMPLATE_PREVIEW_ASSET_PREFIX,
  presentationTemplateSummary,
  type PresentationTemplateRow,
} from "../services/presentation-template-data.service";
import { publishPresentationTemplate$ } from "../services/presentation-template-publish.service";
import {
  resolveTemplateCoverUrl$,
  resolveTemplatePreviewAssets$,
} from "../services/system-storage-presigned-url-cache.service";
import {
  accessibleTemplatePreviewAssets,
  deleteOwnedPresentationTemplate$,
  publishTemplateCatalogChangedSafely,
  resolveCatalogPreviewAssets$,
  templatePreviewAssetsForRow,
  templateReadAuth,
  templateWriteAuth,
  updateOwnedPresentationTemplateMetadata$,
} from "../services/template-package.service";
import type { RouteEntry } from "../route-entry";

/** Publishing is done by the analysis run, not by the browser session. */
const templatePublishAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "presentation-template:write",
} as const;

function templateNotFound(templateId: string) {
  return notFound(`Presentation template not found: ${templateId}`);
}

function visiblePresentationTemplatesWhere(auth: {
  readonly orgId: string;
  readonly userId: string;
}) {
  return and(
    eq(presentationTemplates.orgId, auth.orgId),
    or(
      eq(presentationTemplates.ownerUserId, auth.userId),
      eq(presentationTemplates.visibility, "public"),
    ),
  );
}

const listVisiblePresentationTemplates$ = command(async ({ get }) => {
  const auth = get(organizationAuthContext$);
  return await get(db$)
    .select()
    .from(presentationTemplates)
    .where(visiblePresentationTemplatesWhere(auth))
    .orderBy(
      desc(eq(presentationTemplates.ownerUserId, auth.userId)),
      desc(presentationTemplates.createdAt),
    );
});

const findVisiblePresentationTemplate$ = command(
  async ({ get }, templateId: string) => {
    const auth = get(organizationAuthContext$);
    const [selectedRow] = await get(db$)
      .select()
      .from(presentationTemplates)
      .where(
        and(
          eq(presentationTemplates.id, templateId),
          visiblePresentationTemplatesWhere(auth),
        ),
      )
      .limit(1);
    return selectedRow ?? null;
  },
);

function presentationTemplatePreviewAssetsForRow(args: {
  readonly row: PresentationTemplateRow;
  readonly orgId: string;
}) {
  return templatePreviewAssetsForRow({
    prefix: PRESENTATION_TEMPLATE_PREVIEW_ASSET_PREFIX,
    templateId: args.row.id,
    objectKeys: args.row.pageKeys,
    orgId: args.orgId,
  });
}

const presentationTemplateSummaryResponse$ = command(
  async (
    { get, set },
    args: {
      readonly row: PresentationTemplateRow;
      readonly workspaceVisible: boolean;
    },
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const coverUrl = await set(
      resolveTemplateCoverUrl$,
      presentationTemplatePreviewAssetsForRow({
        row: args.row,
        orgId: auth.orgId,
      })[0],
    );
    signal.throwIfAborted();
    await publishTemplateCatalogChangedSafely(args.workspaceVisible, auth);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: presentationTemplateSummary(args.row, coverUrl, auth.userId),
    };
  },
);

const publishBody$ = bodyResultOf(presentationTemplatesContract.publish);
const publishInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(publishBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(
    publishPresentationTemplate$,
    { orgId: auth.orgId, ownerUserId: auth.userId, body: bodyResult.data },
    signal,
  );
  signal.throwIfAborted();
  if (result.kind === "rejected") {
    return result.response;
  }
  return await set(
    presentationTemplateSummaryResponse$,
    { row: result.row, workspaceVisible: false },
    signal,
  );
});

const listInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const rows = await set(listVisiblePresentationTemplates$);
  signal.throwIfAborted();
  const resolvedByTemplateId = await set(resolveCatalogPreviewAssets$, {
    assetsByTemplateId: new Map(
      rows.map((row) => {
        return [
          row.id,
          presentationTemplatePreviewAssetsForRow({
            row,
            orgId: auth.orgId,
          }),
        ] as const;
      }),
    ),
  });
  signal.throwIfAborted();
  const catalog = rows.map((row) => {
    const previewAssets = resolvedByTemplateId.get(row.id) ?? [];
    return {
      ...presentationTemplateSummary(
        row,
        previewAssets[0]?.url ?? null,
        auth.userId,
      ),
      previewAssets,
    };
  });
  return { status: 200 as const, body: catalog };
});

const getParams$ = pathParamsOf(presentationTemplatesContract.get);
const getInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(getParams$);
  const row = await set(findVisiblePresentationTemplate$, params.templateId);
  signal.throwIfAborted();
  if (!row) {
    return templateNotFound(params.templateId);
  }
  const resolvedPreviewAssets = await set(
    resolveTemplatePreviewAssets$,
    presentationTemplatePreviewAssetsForRow({ row, orgId: auth.orgId }),
  );
  signal.throwIfAborted();
  const pageUrls = resolvedPreviewAssets.map((asset) => {
    return asset.url;
  });
  return {
    status: 200 as const,
    body: {
      ...presentationTemplateSummary(row, pageUrls[0] ?? null, auth.userId),
      pageUrls,
      previewAssets: resolvedPreviewAssets,
    },
  };
});

const resolvePreviewUrlsBody$ = bodyResultOf(
  presentationTemplatesContract.resolvePreviewUrls,
);
const resolvePreviewUrlsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(resolvePreviewUrlsBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const rows = await set(listVisiblePresentationTemplates$);
    signal.throwIfAborted();
    const assets = await set(
      resolveTemplatePreviewAssets$,
      accessibleTemplatePreviewAssets({
        prefix: PRESENTATION_TEMPLATE_PREVIEW_ASSET_PREFIX,
        rows,
        previewAssetIds: bodyResult.data.previewAssetIds,
        orgId: auth.orgId,
        objectKeysForRow: (row) => {
          return row.pageKeys;
        },
      }),
    );
    signal.throwIfAborted();
    return { status: 200 as const, body: { assets } };
  },
);

const updateParams$ = pathParamsOf(presentationTemplatesContract.update);
const updateBody$ = bodyResultOf(presentationTemplatesContract.update);
const updateInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(updateParams$);
  const bodyResult = await get(updateBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const mutation = await set(
    updateOwnedPresentationTemplateMetadata$,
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
  return await set(
    presentationTemplateSummaryResponse$,
    {
      row,
      workspaceVisible:
        previousVisibility === "public" || row.visibility === "public",
    },
    signal,
  );
});

const deleteParams$ = pathParamsOf(presentationTemplatesContract.delete);
const deleteInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(deleteParams$);
  const deleted = await set(
    deleteOwnedPresentationTemplate$,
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
    deleted.visibility === "public",
    auth,
  );
  signal.throwIfAborted();
  return { status: 204 as const, body: undefined };
});

export const presentationTemplatesRoutes: readonly RouteEntry[] = [
  {
    route: presentationTemplatesContract.publish,
    handler: authRoute(templatePublishAuth, publishInner$),
  },
  {
    route: presentationTemplatesContract.list,
    handler: authRoute(templateReadAuth, listInner$),
  },
  {
    route: presentationTemplatesContract.get,
    handler: authRoute(templateReadAuth, getInner$),
  },
  {
    route: presentationTemplatesContract.resolvePreviewUrls,
    handler: authRoute(templateReadAuth, resolvePreviewUrlsInner$),
  },
  {
    route: presentationTemplatesContract.update,
    handler: authRoute(templateWriteAuth, updateInner$),
  },
  {
    route: presentationTemplatesContract.delete,
    handler: authRoute(templateWriteAuth, deleteInner$),
  },
];
