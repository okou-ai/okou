import { createHash } from "node:crypto";
import { computed, type Computed } from "ccstate";
import { and, asc, eq, gt, ilike, isNull, notLike, sql } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import {
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as ZodInfer,
} from "zod";
import {
  ARTIFACT_CATALOG_KINDS,
  type ArtifactCatalogKind,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import type { ArtifactMentionCandidatesResponse } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import { artifacts } from "@okouai/db/schema/artifact";
import { projects } from "@okouai/db/schema/project";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  nullableDriverValueDecoder,
  zodEnumDriverValueDecoder,
} from "../../lib/db-structured-result";
import { db$ } from "../external/db";
import { safeJsonParse } from "../utils";

interface CandidateRequest {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string;
  readonly keyword?: string;
  readonly cursor?: string;
  readonly limit: number;
}

const cursorSchema = object({
  query: string(),
  projectId: uuid(),
  id: uuid(),
});

function queryIdentity(request: CandidateRequest, projectId: string) {
  return createHash("sha256")
    .update(
      JSON.stringify([
        request.orgId,
        request.userId,
        projectId,
        request.keyword ?? "",
      ]),
    )
    .digest("hex");
}

const sourceThreads = alias(chatThreads, "artifact_mention_source_threads");
const catalogKindDecoder = zodEnumDriverValueDecoder(
  zEnum(ARTIFACT_CATALOG_KINDS),
);

type CandidateResult =
  | { readonly kind: "not_found" }
  | { readonly kind: "invalid_cursor" }
  | ({ readonly kind: "found" } & ArtifactMentionCandidatesResponse);

interface CandidateRow {
  readonly projectId: string | null;
  readonly authorizedProjectId: string | null;
  readonly candidate: {
    readonly id: string;
    readonly title: string;
    readonly kind: ArtifactCatalogKind;
    readonly sourceChatThreadId: string;
    readonly sourceChatThreadTitle: string | null;
  } | null;
}

function candidatePage(
  request: CandidateRequest,
  cursor: ZodInfer<typeof cursorSchema> | null,
  rows: readonly CandidateRow[],
): CandidateResult {
  const scope = rows[0];
  if (!scope || (scope.projectId && !scope.authorizedProjectId)) {
    return { kind: "not_found" };
  }
  if (!scope.projectId) {
    return { kind: "found", projectId: null, artifacts: [], nextCursor: null };
  }
  if (
    request.cursor &&
    (!cursor ||
      scope.projectId !== cursor.projectId ||
      cursor.query !== queryIdentity(request, cursor.projectId))
  ) {
    return { kind: "invalid_cursor" };
  }
  const found = rows.flatMap(({ candidate }) => {
    return candidate
      ? [
          {
            id: candidate.id,
            title: candidate.title,
            kind: candidate.kind,
            sourceChatThread: {
              id: candidate.sourceChatThreadId,
              title: candidate.sourceChatThreadTitle,
            },
          },
        ]
      : [];
  });
  const page = found.slice(0, request.limit);
  const last = page.at(-1);
  const nextCursor =
    found.length > request.limit && last
      ? Buffer.from(
          JSON.stringify({
            query: queryIdentity(request, scope.projectId),
            projectId: scope.projectId,
            id: last.id,
          }),
        ).toString("base64url")
      : null;
  return {
    kind: "found",
    projectId: scope.projectId,
    artifacts: page,
    nextCursor,
  };
}

/** One statement resolves the anchor and all rows against current membership. */
export function createArtifactMentionCandidates(
  request$: Computed<CandidateRequest>,
): Computed<Promise<CandidateResult>> {
  return computed(async (get): Promise<CandidateResult> => {
    const request = get(request$);
    if (!uuid().safeParse(request.chatThreadId).success) {
      return { kind: "not_found" };
    }
    const parsedCursor = request.cursor
      ? cursorSchema.safeParse(
          safeJsonParse(
            Buffer.from(request.cursor, "base64url").toString("utf8"),
          ),
        )
      : null;
    const cursor = parsedCursor?.success ? parsedCursor.data : null;
    const db = get(db$);
    const anchor = db.$with("artifact_mention_anchor").as(
      db
        .select({
          projectId: chatThreads.projectId,
          authorizedProjectId: projects.id,
        })
        .from(chatThreads)
        .leftJoin(
          projects,
          and(
            eq(projects.id, chatThreads.projectId),
            eq(projects.orgId, request.orgId),
            eq(projects.userId, request.userId),
          ),
        )
        .where(
          and(
            eq(chatThreads.id, request.chatThreadId),
            eq(chatThreads.orgId, request.orgId),
            eq(chatThreads.userId, request.userId),
            eq(chatThreads.hidden, false),
          ),
        ),
    );
    const escapedKeyword = (request.keyword ?? "").replace(
      /[\\%_]/gu,
      String.raw`\$&`,
    );
    const candidates = db.$with("artifact_mention_rows").as(
      db
        .select({
          id: artifacts.id,
          title: artifacts.title,
          kind: sql`COALESCE(${artifacts.displayKind}, ${artifacts.kind})`
            .mapWith(catalogKindDecoder)
            .as("candidate_kind"),
          sourceChatThreadId: sql`${sourceThreads.id}`
            .mapWith(sourceThreads.id)
            .as("source_chat_thread_id"),
          sourceChatThreadTitle: sql`${sourceThreads.title}`
            .mapWith(nullableDriverValueDecoder(sourceThreads.title))
            .as("source_chat_thread_title"),
        })
        .from(artifacts)
        .innerJoin(
          sourceThreads,
          and(
            eq(sourceThreads.id, artifacts.chatThreadId),
            eq(sourceThreads.orgId, request.orgId),
            eq(sourceThreads.userId, request.userId),
            eq(sourceThreads.hidden, false),
          ),
        )
        .innerJoin(
          anchor,
          eq(sourceThreads.projectId, anchor.authorizedProjectId),
        )
        .where(
          and(
            eq(artifacts.orgId, request.orgId),
            eq(artifacts.authorUserId, request.userId),
            isNull(artifacts.deletedAt),
            notLike(artifacts.logicalKey, "shared-thread:%"),
            request.keyword
              ? ilike(artifacts.title, `%${escapedKeyword}%`)
              : undefined,
            cursor ? eq(anchor.projectId, cursor.projectId) : undefined,
            cursor ? gt(artifacts.id, cursor.id) : undefined,
          ),
        )
        .orderBy(asc(artifacts.id))
        .limit(request.limit + 1),
    );
    const rows = await db
      .with(anchor, candidates)
      .select({
        projectId: anchor.projectId,
        authorizedProjectId: anchor.authorizedProjectId,
        candidate: {
          id: candidates.id,
          title: candidates.title,
          kind: candidates.kind,
          sourceChatThreadId: candidates.sourceChatThreadId,
          sourceChatThreadTitle: candidates.sourceChatThreadTitle,
        },
      })
      .from(anchor)
      .leftJoin(candidates, sql`true`)
      .orderBy(asc(candidates.id));
    return candidatePage(request, cursor, rows);
  });
}
