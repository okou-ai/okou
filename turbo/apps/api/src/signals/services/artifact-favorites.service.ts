import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { publishMemberSignal$ } from "../external/realtime";
import { createHash } from "node:crypto";
import { command, computed, type Computed } from "ccstate";
import { and, eq, inArray, isNull, lt, sql } from "drizzle-orm";
import { iso, object, string, uuid } from "zod";
import type {
  ArtifactFavorite,
  ArtifactFavoriteDetail,
  ArtifactFavoritesListQuery,
} from "@okouai/api-contracts/contracts/artifact-favorites";
import type {
  ArtifactCatalogCategory,
  ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifacts } from "@okouai/db/schema/artifact";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { artifactFavorites } from "@okouai/db/schema/artifact-favorite";
import { parseRawRows } from "../../lib/db-raw-rows";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { safeJsonParse } from "../utils";
import {
  artifactCatalogOwnerFilter,
  ownedChatThreadJoin,
} from "./artifact-catalog.service";
import { readFavoriteArtifactRows$ } from "./artifact-favorite-access.service";
import { readArtifactChatReferences$ } from "./artifact-mention.service";

interface CollectionOwner {
  readonly orgId: string;
  readonly userId: string;
}

const cursorSchema = object({
  query: string(),
  createdAt: iso.datetime({ precision: 6 }),
  artifactId: uuid(),
});

function favoriteSummary(detail: ArtifactFavoriteDetail): ArtifactSummary {
  const common = {
    id: detail.id,
    title: detail.title,
    thumbnail: detail.thumbnail,
    createdAt: detail.createdAt,
    updatedAt: detail.updatedAt,
    ...(detail.sourceUrl ? { sourceUrl: detail.sourceUrl } : {}),
    ...(detail.aliasUrl ? { aliasUrl: detail.aliasUrl } : {}),
  };
  return detail.kind === "shared-thread"
    ? { ...common, kind: detail.kind, sharedThreadId: detail.sharedThreadId }
    : { ...common, kind: detail.kind };
}

function matchesFavoriteFilters(
  args: ArtifactFavoritesListQuery,
  current: {
    readonly detail: ArtifactFavoriteDetail;
    readonly category: ArtifactCatalogCategory;
  } | null,
): boolean {
  if (args.category && current?.category !== args.category) {
    return false;
  }
  const keyword = args.keyword?.toLowerCase();
  if (!keyword) {
    return true;
  }
  if (!current) {
    return false;
  }
  return [
    current.detail.title,
    "file" in current.detail ? current.detail.file.filename : "",
  ].some((value) => {
    return value.toLowerCase().includes(keyword);
  });
}

export function artifactFavoriteStatus(
  input$: Computed<
    CollectionOwner & { readonly artifactIds: readonly string[] }
  >,
) {
  return computed(async (get) => {
    const input = get(input$);
    const rows = await get(db$)
      .select({ artifactId: artifactFavorites.artifactId })
      .from(artifactFavorites)
      .where(
        and(
          eq(artifactFavorites.orgId, input.orgId),
          eq(artifactFavorites.userId, input.userId),
          inArray(artifactFavorites.artifactId, input.artifactIds),
        ),
      );
    const ids = new Set(
      rows.map((row) => {
        return row.artifactId;
      }),
    );
    return Object.fromEntries(
      input.artifactIds.map((id) => {
        return [id, ids.has(id)];
      }),
    );
  });
}

// A duplicate add or missing remove returns no row and consumes no sequence.
// The member's sequence row serializes publication in commit order.
function changeFavorite<T extends boolean>(favorited: T) {
  return command(
    async (
      { set },
      args: CollectionOwner & { readonly artifactId: string },
      signal: AbortSignal,
    ) => {
      const db = set(writeDb$);
      const now = nowDate();
      const change = favorited
        ? db
            .insert(artifactFavorites)
            .values({ ...args, createdAt: now })
            .onConflictDoNothing({
              target: [
                artifactFavorites.orgId,
                artifactFavorites.userId,
                artifactFavorites.artifactId,
              ],
            })
            .returning()
        : db
            .delete(artifactFavorites)
            .where(
              and(
                eq(artifactFavorites.orgId, args.orgId),
                eq(artifactFavorites.userId, args.userId),
                eq(artifactFavorites.artifactId, args.artifactId),
              ),
            )
            .returning();
      const [changed] = parseRawRows(
        object({ artifactId: uuid() }),
        await db.execute(sql`
      with changed as (${change.getSQL()}),
      position as (
        insert into user_artifact_event_sequences (user_id, org_id, last_seq_id)
        select user_id, org_id, 1 from changed
        on conflict (user_id, org_id) do update
          set last_seq_id = user_artifact_event_sequences.last_seq_id + 1
        returning last_seq_id
      )
      insert into user_artifact_events
        (user_id, org_id, seq_id, artifact_id, favorited_at, created_at)
      select user_id, org_id, last_seq_id, artifact_id,
        case when ${favorited} then created_at end, ${now.toISOString()}::timestamp
      from changed cross join position
      returning artifact_id as "artifactId"`),
      );
      signal.throwIfAborted();
      if (changed) {
        await set(publishMemberSignal$, args, artifactChangedTopic, {
          artifactId: args.artifactId,
        });
      }
      return { artifactId: args.artifactId, favorited };
    },
  );
}

export const createArtifactFavorite$ = changeFavorite(true);
export const removeArtifactFavorite$ = changeFavorite(false);

function favoriteListQueryHash(
  args: CollectionOwner & ArtifactFavoritesListQuery,
): string {
  return createHash("sha256")
    .update(
      JSON.stringify([
        args.orgId,
        args.userId,
        args.category ?? null,
        args.keyword ?? null,
      ]),
    )
    .digest("hex");
}

/** Scan one bounded relation page. Filter only AFTER live authorization. */
export const listArtifactFavorites$ = command(
  async (
    { get, set },
    args: CollectionOwner &
      ArtifactFavoritesListQuery & {
        readonly includeChatReferences: boolean;
        readonly ownedOnly: boolean;
      },
    signal: AbortSignal,
  ) => {
    const limit = args.limit ?? 20;
    const query = favoriteListQueryHash(args);
    const parsed = args.cursor
      ? cursorSchema.safeParse(
          safeJsonParse(Buffer.from(args.cursor, "base64url").toString("utf8")),
        )
      : null;
    if (parsed && (!parsed.success || parsed.data.query !== query)) {
      return null;
    }
    const cursor = parsed?.success ? parsed.data : null;
    const rows = await get(db$)
      .select({
        artifactId: artifactFavorites.artifactId,
        createdAt: artifactFavorites.createdAt,
        cursorCreatedAt:
          sql`to_char(${artifactFavorites.createdAt}, 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')`.mapWith(
            pgTextDecoder,
          ),
        artifact: artifacts,
        sourceChatThreadId: chatThreads.id,
      })
      .from(artifactFavorites)
      .leftJoin(
        artifacts,
        and(
          eq(artifacts.id, artifactFavorites.artifactId),
          isNull(artifacts.deletedAt),
        ),
      )
      .leftJoin(chatThreads, ownedChatThreadJoin(args))
      .where(
        and(
          eq(artifactFavorites.orgId, args.orgId),
          eq(artifactFavorites.userId, args.userId),
          args.ownedOnly
            ? and(
                eq(artifacts.orgId, args.orgId),
                artifactCatalogOwnerFilter(args.userId),
              )
            : undefined,
          cursor
            ? lt(
                sql`(${artifactFavorites.createdAt}, ${artifactFavorites.artifactId})`,
                sql`(${cursor.createdAt}::timestamp, ${cursor.artifactId}::uuid)`,
              )
            : undefined,
        ),
      )
      .orderBy(
        sql`${artifactFavorites.createdAt} DESC NULLS LAST`,
        sql`${artifactFavorites.artifactId} DESC NULLS LAST`,
      )
      .limit(limit + 1);
    signal.throwIfAborted();
    const page = rows.slice(0, limit);
    const hydrated = await set(
      readFavoriteArtifactRows$,
      {
        orgId: args.orgId,
        userId: args.userId,
        rows: page,
      },
      signal,
    );
    signal.throwIfAborted();
    const references = args.includeChatReferences
      ? await set(
          readArtifactChatReferences$,
          args,
          hydrated.flatMap(({ current }) => {
            return current?.detail.isOwner ? [current.detail.id] : [];
          }),
          signal,
        )
      : undefined;
    const favorites: ArtifactFavorite[] = [];
    for (const { row, current } of hydrated) {
      if (!matchesFavoriteFilters(args, current)) {
        continue;
      }
      const chatReference = references?.get(row.artifactId);
      favorites.push({
        artifactId: row.artifactId,
        createdAt: row.createdAt.toISOString(),
        artifact: current
          ? {
              ...favoriteSummary(current.detail),
              category: current.category,
              ...(chatReference ? { chatReference } : {}),
            }
          : null,
      });
    }
    const last = page.at(-1);
    return {
      favorites,
      // Empty filtered pages can continue. Cursor shape depends only on the
      // caller's own relations, never on a denied target's title/category.
      nextCursor:
        rows.length > limit && last
          ? Buffer.from(
              JSON.stringify({
                query,
                createdAt: last.cursorCreatedAt,
                artifactId: last.artifactId,
              }),
              "utf8",
            ).toString("base64url")
          : null,
    };
  },
);
