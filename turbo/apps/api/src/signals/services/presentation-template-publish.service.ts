import { command } from "ccstate";
import {
  MAX_PRESENTATION_TEMPLATE_PACKAGE_BYTES,
  MAX_PRESENTATION_TEMPLATE_PACKAGE_FILE_BYTES,
  MAX_PRESENTATION_TEMPLATE_PACKAGE_FILES,
  MAX_PRESENTATION_TEMPLATE_PAGE_BYTES,
  MAX_PRESENTATION_TEMPLATE_SOURCE_BYTES,
  MAX_PRESENTATION_TEMPLATE_TOTAL_PAGE_BYTES,
  PRESENTATION_TEMPLATE_PAGE_CONTENT_TYPE,
  PRESENTATION_TEMPLATE_SOURCE_CONTENT_TYPES,
  REQUIRED_PRESENTATION_TEMPLATE_PACKAGE_FILES,
  type PublishPresentationTemplateBody,
} from "@okouai/api-contracts/contracts/presentation-templates";
import { presentationTemplates } from "@okouai/db/runtime/presentation-template";

import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import type { PresentationTemplateRow } from "./presentation-template-data.service";
import {
  checkTemplatePages,
  checkTemplateSource,
  publishValidatedTemplatePackage$,
  resolveRequiredTemplateUploads$,
  templateRejected,
  type TemplatePackageLimits,
  type TemplateRejected,
} from "./template-package.service";

const PRESENTATION_TEMPLATE_PACKAGE_LIMITS: TemplatePackageLimits =
  Object.freeze({
    maxBytes: MAX_PRESENTATION_TEMPLATE_PACKAGE_BYTES,
    maxFiles: MAX_PRESENTATION_TEMPLATE_PACKAGE_FILES,
    maxFileBytes: MAX_PRESENTATION_TEMPLATE_PACKAGE_FILE_BYTES,
    requiredPaths: REQUIRED_PRESENTATION_TEMPLATE_PACKAGE_FILES,
  });

type PublishResult =
  | { readonly kind: "published"; readonly row: PresentationTemplateRow }
  | TemplateRejected;

/**
 * Turn a finished analysis into a ready template.
 *
 * The row is created already `ready`: nothing exists before a package has been
 * validated, so a failed analysis leaves no half-built template behind — only
 * the chat thread that explains what happened.
 */
export const publishPresentationTemplate$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly ownerUserId: string;
      readonly body: PublishPresentationTemplateBody;
    },
    signal: AbortSignal,
  ): Promise<PublishResult> => {
    const db = set(writeDb$);
    const { body } = args;
    const ids = [body.sourceFileId, ...body.pageFileIds, body.packageFileId];
    const resolved = await set(
      resolveRequiredTemplateUploads$,
      { ownerUserId: args.ownerUserId, orgId: args.orgId, ids },
      signal,
    );
    if (resolved.kind === "rejected") {
      return resolved;
    }
    const { uploads } = resolved;
    // Non-null: every id was just proven present.
    const source = uploads.get(body.sourceFileId)!;
    const packageUpload = uploads.get(body.packageFileId)!;
    const pages = body.pageFileIds.map((id) => {
      return uploads.get(id)!;
    });

    const validationError =
      checkTemplateSource(source, {
        accepted: PRESENTATION_TEMPLATE_SOURCE_CONTENT_TYPES,
        maxBytes: MAX_PRESENTATION_TEMPLATE_SOURCE_BYTES,
        typeLabel: "The source deck",
        sizeLabel: "The source deck",
      }) ??
      checkTemplatePages(pages, {
        contentType: PRESENTATION_TEMPLATE_PAGE_CONTENT_TYPE,
        maxPageBytes: MAX_PRESENTATION_TEMPLATE_PAGE_BYTES,
        maxTotalBytes: MAX_PRESENTATION_TEMPLATE_TOTAL_PAGE_BYTES,
      });
    if (validationError) {
      return templateRejected(validationError);
    }

    const publishedPackage = await set(
      publishValidatedTemplatePackage$,
      { upload: packageUpload, limits: PRESENTATION_TEMPLATE_PACKAGE_LIMITS },
      signal,
    );
    if (publishedPackage.kind === "rejected") {
      return publishedPackage;
    }
    const currentTime = nowDate();
    const [created] = await db
      .insert(presentationTemplates)
      .values({
        orgId: args.orgId,
        ownerUserId: args.ownerUserId,
        title: body.title,
        sourceStorageKey: source.storageKey,
        sourceFilename: source.filename,
        guidanceBundle: publishedPackage.guidanceBundle,
        pageKeys: pages.map((page) => {
          return page.storageKey;
        }),
        createdBy: args.ownerUserId,
        updatedBy: args.ownerUserId,
        createdAt: currentTime,
        updatedAt: currentTime,
      })
      .returning();
    signal.throwIfAborted();
    if (!created) {
      throw new Error("Failed to create the presentation template");
    }

    return { kind: "published", row: created };
  },
);
