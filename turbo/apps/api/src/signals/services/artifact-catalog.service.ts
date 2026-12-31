import { artifactMutation, imageCover } from "./artifact-mutation";
import {
  artifactEditorAccess,
  audienceRoleChanges,
} from "./artifact-editor-access";
import { command } from "ccstate";
import {
  artifactReferencePath,
  parseArtifactReference,
} from "@okouai/api-contracts/contracts/artifact-references";
import {
  artifactChangedTopic,
  type ArtifactChangedPayload,
} from "@okouai/api-contracts/contracts/realtime";
import { linkLayoutFromSegment } from "@okouai/api-contracts/contracts/link-layout";
import {
  and,
  eq,
  inArray,
  isNotNull,
  isNull,
  notLike,
  or,
  sql,
  type SQL,
} from "drizzle-orm";
import { QueryBuilder, type PgUpdateSetSource } from "drizzle-orm/pg-core";
import {
  chatArtifactCatalogChangedEvent,
  type ArtifactCatalogCategory,
  type ArtifactCatalogKind,
  type ArtifactDetail,
  type ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import {
  artifacts,
  imageArtifacts,
  presentationArtifacts,
  type ArtifactKind,
  type ArtifactThumbnail,
  type ArtifactVisibility,
} from "@okouai/db/schema/artifact";
import { files } from "@okouai/db/schema/file";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  hostedDeployments,
  hostedSites,
  privateHostedDeployments,
} from "@okouai/db/runtime/hosted-site";
import { env } from "../../lib/env";
import {
  buildFileUrlFromKey,
  canonicalOkouArtifactCatalogUrl,
} from "../../lib/file-url";
import { hostedLinkOrigin } from "../../lib/link-layout";
import {
  nullableDriverValueDecoder,
  pgBooleanDecoder,
  pgIntegerDecoder,
} from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import {
  isSharedThreadArtifactLogicalKey,
  sharedThreadArtifactAuthorUserId,
  sharedThreadArtifactLogicalKey,
} from "../../lib/shared-thread-artifact";
import { v5 as uuidv5 } from "uuid";
import { getStartedTaskFacts } from "@okouai/db/schema/get-started-task";
import { db$, writeDb$, type Db, type ReadonlyDb } from "../external/db";
import { publishMemberSignal$ } from "../external/realtime";
import { safeUrlParse } from "../utils";
import { inferMimetype } from "./chat-event-shared.service";
import { artifactReferenceRecord$ } from "./artifact-reference.service";
import { probeLegacyArtifactSharePolicy$ } from "./artifact-share-probe.service";
import {
  privateDeploymentSiteArtifactPredicate,
  siteArtifactIdentityPredicate,
} from "./hosted-site-artifact.service";

const DIRECT_KIND_CATEGORIES: Readonly<
  Partial<Record<ArtifactCatalogKind, ArtifactCatalogCategory>>
> = {
  avatar: "other",
  "shared-thread": "other",
  presentation: "presentation",
  "hosted-site": "website",
  image: "image",
};

const FILE_CATEGORY_RULES: readonly {
  readonly category: ArtifactCatalogCategory;
  readonly mimePrefixes?: readonly string[];
  readonly mimeExact?: readonly string[];
  readonly extPattern: RegExp;
}[] = [
  {
    category: "image",
    mimePrefixes: ["image/"],
    extPattern: /\.(?:avif|bmp|gif|heic|heif|ico|jpe?g|png|svg|tiff?|webp)$/u,
  },
  {
    category: "video",
    mimePrefixes: ["video/"],
    extPattern: /\.(?:avi|m4v|mkv|mov|mp4|mpeg|mpg|ogv|webm)$/u,
  },
  {
    category: "audio",
    mimePrefixes: ["audio/"],
    extPattern: /\.(?:aac|aiff?|flac|m4a|mp3|mpga|oga|ogg|opus|wav|wma)$/u,
  },
  {
    category: "presentation",
    mimePrefixes: [
      "application/vnd.ms-powerpoint",
      "application/vnd.openxmlformats-officedocument.presentationml.",
      "application/vnd.oasis.opendocument.presentation",
    ],
    extPattern: /\.(?:odp|pot|potm|potx|pps|ppsm|ppsx|ppt|pptm|pptx)$/u,
  },
  {
    category: "spreadsheet",
    mimeExact: ["text/csv", "text/tab-separated-values"],
    mimePrefixes: [
      "application/vnd.ms-excel",
      "application/vnd.openxmlformats-officedocument.spreadsheetml.",
      "application/vnd.oasis.opendocument.spreadsheet",
    ],
    extPattern: /\.(?:csv|numbers|ods|tsv|xls|xlsb|xlsm|xlsx|xlt|xltm|xltx)$/u,
  },
  {
    category: "website",
    mimeExact: ["text/html", "application/xhtml+xml"],
    extPattern: /\.(?:html?|xhtml)$/u,
  },
  {
    category: "document",
    mimePrefixes: [
      "text/",
      "application/vnd.ms-word",
      "application/vnd.openxmlformats-officedocument.wordprocessingml.",
      "application/vnd.oasis.opendocument.text",
    ],
    mimeExact: [
      "application/pdf",
      "application/msword",
      "application/rtf",
      "application/json",
      "application/xml",
      "application/yaml",
      "application/x-yaml",
    ],
    extPattern:
      /\.(?:doc|docm|docx|dot|dotm|dotx|json|markdown|md|odt|pdf|rtf|txt|xml|ya?ml)$/u,
  },
];

export function inferFileArtifactCategory(
  kind: ArtifactCatalogKind,
  contentType: string | null,
  filename: string,
): ArtifactCatalogCategory {
  const direct = DIRECT_KIND_CATEGORIES[kind];
  if (direct) {
    return direct;
  }
  const ct = (contentType ?? "").split(";")[0]?.trim().toLowerCase() ?? "";
  const fname = filename.toLowerCase();
  for (const rule of FILE_CATEGORY_RULES) {
    const mimeMatch =
      (rule.mimeExact?.includes(ct) ?? false) ||
      (rule.mimePrefixes?.some((prefix) => {
        return ct.startsWith(prefix);
      }) ??
        false);
    if (mimeMatch || rule.extPattern.test(fname)) {
      return rule.category;
    }
  }
  return "other";
}

function fileArtifactLogicalKey(url: string): string {
  const parsed = safeUrlParse(url);
  const canonical = parsed
    ? (canonicalOkouArtifactCatalogUrl(parsed) ?? url)
    : url;
  return `file:${canonical}`;
}

function catalogArtifactKind(
  kind: ArtifactKind,
  logicalKey: string,
): ArtifactCatalogKind {
  if (kind === "file" && isSharedThreadArtifactLogicalKey(logicalKey)) {
    return "shared-thread";
  }
  return kind;
}

const resolveAuthorAndThread$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId?: string | null;
      readonly chatThreadId?: string | null;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly authorUserId: string;
    readonly chatThreadId: string | null;
  }> => {
    const db = get(db$);
    const [thread] = args.chatThreadId
      ? await db
          .select({ id: chatThreads.id, userId: chatThreads.userId })
          .from(chatThreads)
          .where(
            and(
              eq(chatThreads.id, args.chatThreadId),
              eq(chatThreads.orgId, args.orgId),
            ),
          )
          .limit(1)
      : args.runId
        ? // Bounded rollout fallback for existing runner/sandbox tokens minted
          // before Okou JWTs carried `chatThreadId`. Surface: existing runner /
          // sandbox (5m outgoing API drain + 2h guest runtime budget and bounded
          // finalization). Remove after pre-cutover API instances and sandboxes
          // finish draining.
          await db
            .select({ id: chatThreads.id, userId: chatThreads.userId })
            .from(activeAgentRuns)
            .innerJoin(
              chatThreads,
              and(
                eq(chatThreads.id, activeAgentRuns.chatThreadId),
                eq(chatThreads.orgId, args.orgId),
              ),
            )
            .where(
              and(
                eq(activeAgentRuns.runId, args.runId),
                eq(activeAgentRuns.orgId, args.orgId),
                isNotNull(activeAgentRuns.triggerSource),
              ),
            )
            .limit(1)
        : [];
    signal.throwIfAborted();
    return {
      authorUserId: thread?.userId ?? args.userId,
      chatThreadId: thread?.id ?? null,
    };
  },
);

function publicationResult() {
  return {
    streamSeq: artifactMutation().as("stream_seq"),
    id: artifacts.id,
    authorUserId: artifacts.authorUserId,
    chatThreadId: artifacts.chatThreadId,
  } as const;
}

function isSharedCatalogRow(
  row: { readonly orgId: string; readonly authorUserId: string },
  viewer: { readonly orgId: string; readonly userId: string },
): boolean {
  return (
    row.orgId !== viewer.orgId ||
    (row.authorUserId !== viewer.userId &&
      row.authorUserId !== sharedThreadArtifactAuthorUserId(viewer.userId))
  );
}

export function ownedChatThreadJoin(viewer: {
  readonly orgId: string;
  readonly userId: string;
}) {
  return and(
    eq(chatThreads.id, artifacts.chatThreadId),
    eq(chatThreads.orgId, viewer.orgId),
    eq(chatThreads.userId, viewer.userId),
    eq(chatThreads.hidden, false),
  );
}

/** The Library and open previews follow the artifact even without a source chat. */
export const notifyArtifactCatalogChanged$ = command(
  async (
    { set },
    args: {
      readonly id: string;
      readonly orgId: string;
      readonly authorUserId: string;
      readonly chatThreadId: string | null;
    },
  ): Promise<void> => {
    const member = { userId: args.authorUserId, orgId: args.orgId };
    await set(publishMemberSignal$, member, artifactChangedTopic, {
      artifactId: args.id,
    } satisfies ArtifactChangedPayload);
    if (args.chatThreadId) {
      await set(
        publishMemberSignal$,
        member,
        chatArtifactCatalogChangedEvent(args.chatThreadId),
      );
    }
  },
);

// Commit a first creation and its durable task fact together. Concurrent runs
// share one identity across workspaces, including PPTX and HTML presentations.
function insertPublication(
  db: Db,
  values: typeof artifacts.$inferInsert,
  kind: "presentation" | "website" | null,
  update?: PgUpdateSetSource<typeof artifacts>,
) {
  const statement = (
    update
      ? db
          .insert(artifacts)
          .values(values)
          .onConflictDoUpdate({
            target: [
              artifacts.orgId,
              artifacts.authorUserId,
              artifacts.logicalKey,
            ],
            set: update,
          })
      : db.insert(artifacts).values(values).onConflictDoNothing()
  ).returning(publicationResult());
  if (!kind || env("OKOU_ARTIFACT_REWARDS") !== "true") {
    return statement;
  }
  const published = db.$with("published_artifact").as(statement);
  const event = {
    version: 8,
    id: uuidv5(
      `${kind}:${values.authorUserId}`,
      "b2f113e3-763d-4cf6-89a6-041c7da30b19",
    ),
    environment: env("ENV"),
    type: "artifact.created",
    catalogProductId: env("OKOU_REWARD_CATALOG_PRODUCT_ID"),
    kind,
    orgId: values.orgId,
    userId: values.authorUserId,
    occurredAt: nowDate().toISOString(),
  };
  const recorded = db.$with("recorded_creation", { id: getStartedTaskFacts.id })
    .as(sql`
    INSERT INTO ${getStartedTaskFacts} (id, org_id, user_id, input)
    SELECT ${event.id}::uuid, ${event.orgId}, ${published.authorUserId},
      ${JSON.stringify(event)}::jsonb || jsonb_build_object('artifactId', ${published.id}::text)
    FROM ${published}
    ON CONFLICT (id) DO NOTHING
    RETURNING id
  `);
  return db.with(published, recorded).select().from(published);
}

export const renameArtifact$ = command(
  async (
    { set },
    args: {
      readonly artifactId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly title: string;
    },
    signal: AbortSignal,
  ) => {
    const [row] = await set(writeDb$)
      .update(artifacts)
      .set({ title: args.title, updatedAt: nowDate() })
      .where(
        and(
          eq(artifacts.id, args.artifactId),
          eq(artifacts.orgId, args.orgId),
          artifactCatalogOwnerFilter(args.userId),
          isNull(artifacts.deletedAt),
        ),
      )
      .returning({
        id: artifacts.id,
        chatThreadId: artifacts.chatThreadId,
        title: artifacts.title,
        streamSeq: artifactMutation(),
      });
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    await set(notifyArtifactCatalogChanged$, {
      ...row,
      orgId: args.orgId,
      authorUserId: args.userId,
    });
    signal.throwIfAborted();
    return { title: row.title };
  },
);

// An execution ID or the generated image storage key is never a description.
// Keep meaningful uploaded names (including their extension) as supplied.
function initialFileTitle(
  filename: string,
  category: ArtifactCatalogCategory,
  createdAt: Date,
  title?: string,
) {
  if (title) {
    return title;
  }
  if (
    !/^(?:(?:exec-)?[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}|image-[a-f0-9]{8})(?:[.][a-z0-9]+)?$/iu.test(
      filename,
    )
  ) {
    return filename;
  }
  const label =
    category === "other"
      ? "File"
      : category.charAt(0).toUpperCase() + category.slice(1);
  return (
    label +
    " · " +
    createdAt.toISOString().slice(0, 16).replace("T", " ") +
    " UTC"
  );
}

/** Return the new catalog ID only for the first publication, including concurrent completions. */
export const upsertFileArtifact$ = command(
  async (
    { set },
    args: {
      readonly fileId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly filename: string;
      readonly title?: string;
      readonly contentType: string | null;
      readonly sourceUrl: string;
      readonly runId?: string | null;
      readonly chatThreadId?: string | null;
      readonly createdAt?: Date;
    },
    signal: AbortSignal,
  ): Promise<string | undefined> => {
    const ownership = await set(
      resolveAuthorAndThread$,
      {
        orgId: args.orgId,
        userId: args.userId,
        runId: args.runId,
        chatThreadId: args.chatThreadId,
      },
      signal,
    );
    const logicalKey = fileArtifactLogicalKey(args.sourceUrl);
    const displayKind: ArtifactCatalogKind =
      args.filename.toLowerCase().endsWith(".pptx") ||
      args.contentType?.split(";")[0]?.trim().toLowerCase() ===
        "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        ? "presentation"
        : "file";
    const effectiveContentType =
      args.contentType ?? inferMimetype(args.filename);
    const category = inferFileArtifactCategory(
      displayKind,
      effectiveContentType,
      args.filename,
    );
    const thumbnail = effectiveContentType.startsWith("image/")
      ? imageCover(args.fileId, args.filename)
      : null;
    const createdAt = args.createdAt ?? nowDate();
    const metadata = {
      displayKind,
      entityId: args.fileId,
      sourceUrl: args.sourceUrl,
      aliasUrl: null,
      thumbnail,
      category,
      updatedAt: nowDate(),
    };
    const db = set(writeDb$);
    // Both unique keys can collide on first publication. The separate update
    // sees the winner with a fresh statement snapshot.
    let [row] = await insertPublication(
      db,
      {
        ...metadata,
        title: initialFileTitle(args.filename, category, createdAt, args.title),
        orgId: args.orgId,
        authorUserId: ownership.authorUserId,
        kind: "file",
        logicalKey,
        chatThreadId: ownership.chatThreadId,
        visibility: "private",
        createdAt,
      },
      args.runId && displayKind === "presentation" ? "presentation" : null,
    );
    signal.throwIfAborted();
    const createdArtifactId = row?.id;
    if (!row) {
      [row] = await db
        .update(artifacts)
        .set({
          ...metadata,
          // Retrying completion must not clear a finished poster.
          thumbnail: effectiveContentType.startsWith("video/")
            ? sql`case when ${artifacts.entityId} = ${args.fileId} then ${artifacts.thumbnail} end`
            : sql`case when ${artifacts.currentFileId} is null then ${thumbnail ? JSON.stringify(thumbnail) : null}::jsonb else ${artifacts.thumbnail} end`,
        })
        .where(
          and(
            eq(artifacts.orgId, args.orgId),
            eq(artifacts.authorUserId, ownership.authorUserId),
            eq(artifacts.logicalKey, logicalKey),
            eq(artifacts.kind, "file"),
          ),
        )
        .returning(publicationResult());
      signal.throwIfAborted();
      if (!row) {
        throw new Error("File artifact conflict did not match a catalog row");
      }
    }
    await set(notifyArtifactCatalogChanged$, { ...row, orgId: args.orgId });
    signal.throwIfAborted();
    return createdArtifactId;
  },
);

/** Synchronously register a generated image in `image_artifacts` + `artifacts`. */
export const upsertGeneratedImageArtifact$ = command(
  async (
    { set },
    args: {
      readonly fileId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly filename: string;
      readonly title?: string;
      readonly sourceUrl: string;
      readonly model: string | null;
      readonly provider: string | null;
      readonly runId?: string | null;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    const updatedAt = nowDate();
    const [image] = await db
      .insert(imageArtifacts)
      .values({
        fileId: args.fileId,
        model: args.model,
        provider: args.provider,
      })
      .onConflictDoUpdate({
        target: [imageArtifacts.fileId],
        set: {
          model: args.model,
          provider: args.provider,
          updatedAt,
        },
      })
      .returning({ id: imageArtifacts.id });
    signal.throwIfAborted();
    if (!image) {
      throw new Error("Generated image entity upsert returned no row");
    }
    const ownership = await set(
      resolveAuthorAndThread$,
      {
        orgId: args.orgId,
        userId: args.userId,
        runId: args.runId,
      },
      signal,
    );
    const logicalKey = fileArtifactLogicalKey(args.sourceUrl);
    const [row] = await db
      .insert(artifacts)
      .values({
        orgId: args.orgId,
        authorUserId: ownership.authorUserId,
        kind: "image",
        displayKind: "image",
        entityId: image.id,
        logicalKey,
        chatThreadId: ownership.chatThreadId,
        sourceUrl: args.sourceUrl,
        title: initialFileTitle(args.filename, "image", updatedAt, args.title),
        thumbnail: imageCover(args.fileId, args.filename),
        visibility: "private",
        category: "image",
        createdAt: updatedAt,
        updatedAt,
      })
      .onConflictDoUpdate({
        target: [artifacts.orgId, artifacts.authorUserId, artifacts.logicalKey],
        set: {
          kind: "image",
          displayKind: "image",
          entityId: image.id,
          chatThreadId: sql`COALESCE(${artifacts.chatThreadId}, ${ownership.chatThreadId})`,
          sourceUrl: args.sourceUrl,
          thumbnail: sql`case when ${artifacts.currentFileId} is null then excluded.thumbnail else ${artifacts.thumbnail} end`,
          category: "image",
          updatedAt,
        },
      })
      .returning(publicationResult());
    signal.throwIfAborted();
    if (!row) {
      throw new Error("Generated image artifact upsert returned no row");
    }
    await set(notifyArtifactCatalogChanged$, { ...row, orgId: args.orgId });
    signal.throwIfAborted();
  },
);

/** Synchronously register or update a hosted site / presentation in `artifacts`. */
interface UpsertHostedSiteArtifactArgs {
  readonly siteId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly kind: "hosted-site" | "presentation";
  readonly title: string;
  readonly sourceUrl: string;
  readonly aliasUrl?: string | null;
  readonly thumbnail?: ArtifactThumbnail | null;
  readonly visibility?: ArtifactVisibility;
  readonly runId?: string | null;
  readonly createdAt?: Date;
}

export const upsertHostedSiteArtifact$ = command(
  async (
    { get, set },
    args: UpsertHostedSiteArtifactArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    const updatedAt = nowDate();
    let entityId = args.siteId;
    if (args.kind === "presentation") {
      const [presentation] = await db
        .insert(presentationArtifacts)
        .values({ hostedSiteId: args.siteId })
        .onConflictDoUpdate({
          target: [presentationArtifacts.hostedSiteId],
          set: { updatedAt },
        })
        .returning({ id: presentationArtifacts.id });
      signal.throwIfAborted();
      if (!presentation) {
        throw new Error("Presentation artifact entity upsert returned no row");
      }
      entityId = presentation.id;
    }

    const logicalKey = `site:${args.siteId}`;
    const [existing] = await get(db$)
      .select({
        id: artifacts.id,
        authorUserId: artifacts.authorUserId,
        chatThreadId: artifacts.chatThreadId,
        visibility: artifacts.visibility,
        deletedAt: artifacts.deletedAt,
      })
      .from(artifacts)
      .where(
        and(
          eq(artifacts.orgId, args.orgId),
          siteArtifactIdentityPredicate(args.siteId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();

    const ownership = existing
      ? {
          authorUserId: existing.authorUserId,
          chatThreadId: existing.chatThreadId,
        }
      : await set(
          resolveAuthorAndThread$,
          {
            orgId: args.orgId,
            userId: args.userId,
            runId: args.runId,
          },
          signal,
        );
    const category: ArtifactCatalogCategory =
      args.kind === "presentation" ? "presentation" : "website";
    const createdAt = args.createdAt ?? updatedAt;
    const effectiveVisibility: ArtifactVisibility =
      args.visibility ?? existing?.visibility ?? "private";
    const commonFields = {
      kind: args.kind,
      displayKind: args.kind,
      entityId,
      sourceUrl: args.sourceUrl,
      aliasUrl: args.aliasUrl ?? null,
      thumbnail: args.thumbnail ?? null,
      category,
      deletedAt: null,
      updatedAt,
    };

    const [saved] = existing
      ? await db
          .update(artifacts)
          .set({
            ...commonFields,
            ...(existing.deletedAt ? { title: args.title } : {}),
            ...(args.visibility ? audienceRoleChanges(args.visibility) : {}),
          })
          .where(eq(artifacts.id, existing.id))
          .returning(publicationResult())
      : await insertPublication(
          db,
          {
            ...commonFields,
            orgId: args.orgId,
            authorUserId: ownership.authorUserId,
            logicalKey,
            chatThreadId: ownership.chatThreadId,
            title: args.title,
            visibility: effectiveVisibility,
            createdAt,
          },
          args.runId ? category : null,
          {
            ...commonFields,
            ...(args.visibility !== undefined
              ? audienceRoleChanges(args.visibility)
              : {}),
          },
        );
    signal.throwIfAborted();
    if (!saved) {
      throw new Error("Hosted site artifact upsert returned no row");
    }
    await set(notifyArtifactCatalogChanged$, { ...saved, orgId: args.orgId });
    signal.throwIfAborted();
  },
);

export function toArtifactSummary(row: {
  readonly id: string;
  readonly entityId: string;
  readonly kind: ArtifactKind;
  readonly logicalKey: string;
  readonly displayKind: ArtifactCatalogKind | null;
  readonly sourceUrl: string | null;
  readonly aliasUrl: string | null;
  readonly title: string;
  readonly thumbnail: ArtifactThumbnail | null;
  readonly visibility?: ArtifactVisibility;
  readonly createdAt: Date;
  readonly updatedAt: Date;
}): ArtifactSummary {
  const kind = row.displayKind ?? catalogArtifactKind(row.kind, row.logicalKey);
  const summary = {
    id: row.id,
    title: row.title,
    thumbnail: row.thumbnail,
    ...(row.sourceUrl ? { sourceUrl: row.sourceUrl } : {}),
    ...(row.aliasUrl ? { aliasUrl: row.aliasUrl } : {}),
    ...(row.visibility ? { visibility: row.visibility } : {}),
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
  };
  return kind === "shared-thread"
    ? { ...summary, kind, sharedThreadId: row.entityId }
    : { ...summary, kind };
}

export function artifactCatalogOwnerFilter(userId: string): SQL {
  return inArray(artifacts.authorUserId, [
    userId,
    sharedThreadArtifactAuthorUserId(userId),
  ]);
}

interface GetArtifactCatalogEntryArgs {
  readonly includeEditors?: boolean;
  readonly artifactId: string;
  readonly sourceKind?: "file" | "html" | "shared-thread" | "site";
  readonly orgId: string;
  readonly userId: string;
}

function artifactCatalogIdentityFilter(args: GetArtifactCatalogEntryArgs) {
  switch (args.sourceKind) {
    case "file": {
      const qb = new QueryBuilder();
      return or(
        and(
          eq(artifacts.kind, "file"),
          notLike(artifacts.logicalKey, "shared-thread:%"),
          eq(artifacts.entityId, args.artifactId),
        ),
        and(
          eq(artifacts.kind, "image"),
          inArray(
            artifacts.entityId,
            qb
              .select({ id: imageArtifacts.id })
              .from(imageArtifacts)
              .where(eq(imageArtifacts.fileId, args.artifactId)),
          ),
        ),
      );
    }
    case "html": {
      return privateDeploymentSiteArtifactPredicate({
        deploymentId: args.artifactId,
        orgId: args.orgId,
        userId: args.userId,
      });
    }
    case "shared-thread": {
      return eq(
        artifacts.logicalKey,
        sharedThreadArtifactLogicalKey(args.artifactId),
      );
    }
    case "site": {
      return siteArtifactIdentityPredicate(args.artifactId);
    }
    case undefined: {
      return eq(artifacts.id, args.artifactId);
    }
  }
}

export const getOwnedArtifactCatalogFromReference$ = command(
  async (
    { set },
    args: {
      readonly reference: string;
      readonly userId: string;
      readonly orgId: string;
    },
    signal: AbortSignal,
  ): Promise<ArtifactDetail | null> => {
    const parsed = parseArtifactReference(`/artifacts/${args.reference}`);
    if (!parsed) {
      return null;
    }
    const record =
      parsed.id === null
        ? await set(artifactReferenceRecord$, parsed.hash, signal)
        : null;
    signal.throwIfAborted();
    // Conversation snapshot resources never grant management of their source.
    if ((parsed.id === null && !record) || record?.version === 3) {
      return null;
    }
    if (record?.version === 2) {
      return await set(
        getArtifactCatalogEntry$,
        {
          ...args,
          artifactId: record.target.id,
          sourceKind: record.target.kind,
        },
        signal,
      );
    }
    if (parsed.id) {
      const file = await set(
        getArtifactCatalogEntry$,
        {
          ...args,
          artifactId: parsed.id,
          sourceKind: "file",
        },
        signal,
      );
      if (file) {
        return file;
      }
    }
    const shareId =
      parsed.id ?? (record?.version === 1 ? record.shareId : null);
    if (!shareId) {
      return null;
    }
    const policy = await set(
      probeLegacyArtifactSharePolicy$,
      { shareId },
      signal,
    );
    signal.throwIfAborted();
    if (
      !policy ||
      policy.ownerId !== args.userId ||
      policy.orgId !== args.orgId
    ) {
      return null;
    }
    return await set(
      getArtifactCatalogEntry$,
      {
        ...args,
        artifactId:
          policy.target.kind === "file"
            ? policy.target.id
            : policy.target.siteId,
        sourceKind: policy.target.kind === "file" ? "file" : "site",
      },
      signal,
    );
  },
);

function formatFileDetail(
  row: {
    readonly storageKey: string | null;
    readonly filename: string | null;
    readonly contentType: string | null;
    readonly sizeBytes: number | null;
  } | null,
  args: {
    readonly fileId: string;
    readonly sourceUrl: string | null;
    readonly thumbnail: ArtifactThumbnail | null;
  },
) {
  if (!row?.storageKey || !row.filename) {
    return null;
  }
  const url =
    args.sourceUrl ??
    (row.storageKey.startsWith("private-artifacts/")
      ? new URL(
          artifactReferencePath(args.fileId, row.filename),
          env("APP_URL"),
        ).href
      : buildFileUrlFromKey(row.storageKey, "current"));
  return {
    id: args.fileId,
    filename: row.filename,
    contentType: row.contentType || inferMimetype(row.filename),
    size: row.sizeBytes ?? 0,
    url,
    previewImageUrl: args.thumbnail?.url ?? null,
  };
}

const fileDetail$ = command(
  async (
    { get },
    args: {
      readonly fileId: string;
      readonly currentFileId?: string | null;
      readonly sourceUrl: string | null;
      readonly thumbnail: ArtifactThumbnail | null;
    },
    signal: AbortSignal,
  ) => {
    const [row] = await get(db$)
      .select({
        storageKey: files.storageKey,
        filename: files.filename,
        contentType: files.contentType,
        sizeBytes: files.sizeBytes,
      })
      .from(files)
      .where(eq(files.id, args.currentFileId ?? args.fileId))
      .limit(1);
    signal.throwIfAborted();
    return formatFileDetail(row ?? null, args);
  },
);

const hostedSiteDetail$ = command(
  async (
    { get },
    hostedSiteId: string,
    owner: { readonly userId: string; readonly orgId: string },
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const selectSite = (
      table: typeof hostedDeployments | typeof privateHostedDeployments,
      isPublic: boolean,
    ) => {
      return {
        isPublic: (isPublic ? sql`true` : sql`false`)
          .mapWith(pgBooleanDecoder)
          .as("is_public"),
        createdAt: table.createdAt,
        id: hostedSites.id,
        slug: hostedSites.slug,
        requestedSlug: hostedSites.requestedSlug,
        publicSlug: hostedSites.publicSlug,
        linkLayoutSegment: hostedSites.linkLayoutSegment,
        url: table.url,
        deploymentVersion:
          sql`(${table.manifest}->>'deploymentVersion')::integer`
            .mapWith(nullableDriverValueDecoder(pgIntegerDecoder))
            .as("deployment_version"),
        entrypoint: table.entrypoint,
        spaFallback: table.spaFallback,
      };
    };
    const [row] = await db
      .select(selectSite(hostedDeployments, true))
      .from(hostedSites)
      .innerJoin(
        hostedDeployments,
        eq(hostedDeployments.id, hostedSites.activeDeploymentId),
      )
      .where(
        and(eq(hostedSites.id, hostedSiteId), isNull(hostedSites.deletedAt)),
      )
      .unionAll(
        db
          .select(selectSite(privateHostedDeployments, false))
          .from(hostedSites)
          .innerJoin(
            privateHostedDeployments,
            eq(privateHostedDeployments.siteId, hostedSites.id),
          )
          .where(
            and(
              eq(hostedSites.id, hostedSiteId),
              eq(privateHostedDeployments.userId, owner.userId),
              eq(privateHostedDeployments.orgId, owner.orgId),
              eq(privateHostedDeployments.status, "ready"),
              isNull(hostedSites.deletedAt),
            ),
          ),
      )
      .orderBy(sql`"is_public" DESC, "created_at" DESC`)
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    return {
      id: row.id,
      slug: row.requestedSlug ?? row.slug,
      publicSlug: row.publicSlug,
      url: row.isPublic
        ? hostedLinkOrigin(
            linkLayoutFromSegment(row.linkLayoutSegment),
            row.publicSlug,
          )
        : row.url,
      deploymentVersion: row.deploymentVersion,
      entrypoint: row.entrypoint,
      spaFallback: row.spaFallback,
    };
  },
);

function selectArtifactCatalogEntry(
  db: ReadonlyDb,
  args: GetArtifactCatalogEntryArgs,
) {
  return db
    .select({
      id: artifacts.id,
      authorUserId: artifacts.authorUserId,
      orgId: artifacts.orgId,
      currentFileId: artifacts.currentFileId,
      kind: artifacts.kind,
      logicalKey: artifacts.logicalKey,
      entityId: artifacts.entityId,
      sourceChatThreadId: chatThreads.id,
      displayKind: artifacts.displayKind,
      aliasUrl: artifacts.aliasUrl,
      sourceUrl: artifacts.sourceUrl,
      title: artifacts.title,
      thumbnail: artifacts.thumbnail,
      visibility: artifacts.visibility,
      createdAt: artifacts.createdAt,
      updatedAt: artifacts.updatedAt,
    })
    .from(artifacts)
    .leftJoin(chatThreads, ownedChatThreadJoin(args))
    .where(
      and(
        artifactCatalogIdentityFilter(args),
        or(
          and(
            eq(artifacts.orgId, args.orgId),
            artifactCatalogOwnerFilter(args.userId),
          ),
          args.includeEditors ? artifactEditorAccess(args, true) : undefined,
        ),
        isNull(artifacts.deletedAt),
      ),
    )
    .limit(1);
}

/**
 * Load one artifact together with its kind entity. The caller check runs on the
 * registry row alone, so every kind shares the same permission rule.
 */
export const getArtifactCatalogEntry$ = command(
  async (
    { get, set },
    args: GetArtifactCatalogEntryArgs,
    signal: AbortSignal,
  ): Promise<ArtifactDetail | null> => {
    const db = get(db$);
    const [row] = await selectArtifactCatalogEntry(db, args);
    signal.throwIfAborted();
    if (!row) {
      return null;
    }

    const owner = { userId: row.authorUserId, orgId: row.orgId };
    const summary = {
      ...(isSharedCatalogRow(row, args)
        ? { accessRole: "editor" as const }
        : {}),
      ...toArtifactSummary(row),
      ...(row.sourceChatThreadId
        ? { sourceChatThreadId: row.sourceChatThreadId }
        : {}),
    };
    if (
      row.kind === "file" &&
      isSharedThreadArtifactLogicalKey(row.logicalKey)
    ) {
      return {
        ...summary,
        kind: "shared-thread",
        sharedThreadId: row.entityId,
        sharedThread: { id: row.entityId },
      };
    }

    const loadFileDetail = (fileId: string) => {
      return set(
        fileDetail$,
        {
          fileId,
          currentFileId: row.currentFileId,
          sourceUrl: row.sourceUrl,
          thumbnail: row.thumbnail,
        },
        signal,
      );
    };

    if (summary.kind === "avatar" || row.kind === "file") {
      const file = await loadFileDetail(row.entityId);
      signal.throwIfAborted();
      if (!file) {
        return null;
      }
      return summary.kind === "avatar"
        ? {
            ...summary,
            kind: "avatar",
            file,
            model: null,
            durationSeconds: null,
          }
        : { ...summary, kind: "file", file };
    }

    if (row.kind === "image") {
      const [entity] = await db
        .select({
          fileId: imageArtifacts.fileId,
          model: imageArtifacts.model,
          provider: imageArtifacts.provider,
          storageKey: files.storageKey,
          filename: files.filename,
          contentType: files.contentType,
          sizeBytes: files.sizeBytes,
        })
        .from(imageArtifacts)
        .innerJoin(
          files,
          row.currentFileId
            ? eq(files.id, row.currentFileId)
            : eq(files.id, imageArtifacts.fileId),
        )
        .where(eq(imageArtifacts.id, row.entityId))
        .limit(1);
      signal.throwIfAborted();
      const file = entity
        ? formatFileDetail(entity, {
            fileId: entity.fileId,
            sourceUrl: row.sourceUrl,
            thumbnail: row.thumbnail,
          })
        : null;
      return entity && file
        ? {
            ...summary,
            kind: "image",
            file,
            model: entity.model,
            provider: entity.provider,
          }
        : null;
    }

    if (row.kind === "hosted-site") {
      const site = await set(hostedSiteDetail$, row.entityId, owner, signal);
      return site ? { ...summary, kind: "hosted-site", site } : null;
    }

    const [entity] = await db
      .select({ hostedSiteId: presentationArtifacts.hostedSiteId })
      .from(presentationArtifacts)
      .where(eq(presentationArtifacts.id, row.entityId))
      .limit(1);
    signal.throwIfAborted();
    const site = entity
      ? await set(hostedSiteDetail$, entity.hostedSiteId, owner, signal)
      : null;
    return site ? { ...summary, kind: "presentation", site } : null;
  },
);
