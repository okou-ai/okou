import { computed } from "ccstate";
import { and, desc, eq, ilike, isNull, notLike } from "drizzle-orm";
import { uuid } from "zod";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import { artifacts } from "@okouai/db/schema/artifact";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf, queryOf } from "../context/request";
import { db$ } from "../external/db";
import type { RouteEntry } from "../route-entry";

const search$ = computed(async (get) => {
  const { orgId, userId } = get(organizationAuthContext$);
  const { keyword } = get(queryOf(artifactMentionCandidatesContract.search));
  const needle = keyword?.trim().replace(/[\\%_]/gu, String.raw`\$&`);
  const matches = await get(db$)
    .select({
      id: artifacts.id,
      title: artifacts.title,
      sourceChatThread: { id: chatThreads.id, title: chatThreads.title },
    })
    .from(artifacts)
    .innerJoin(chatThreads, eq(chatThreads.id, artifacts.chatThreadId))
    .where(
      and(
        eq(artifacts.orgId, orgId),
        eq(artifacts.authorUserId, userId),
        isNull(artifacts.deletedAt),
        notLike(artifacts.logicalKey, "shared-thread:%"),
        eq(chatThreads.orgId, orgId),
        eq(chatThreads.userId, userId),
        eq(chatThreads.hidden, false),
        needle ? ilike(artifacts.title, `%${needle}%`) : undefined,
      ),
    )
    .orderBy(
      ...(needle ? [desc(ilike(artifacts.title, `${needle}%`))] : []),
      desc(artifacts.createdAt),
      desc(artifacts.id),
    )
    .limit(3);
  return { status: 200 as const, body: { artifacts: matches } };
});

// Installed web and iOS clients still request this endpoint. Preserve Chat
// access checks and return an empty menu until web floor >= 0.1372.0 and
// iOS floor >= 0.139.0 exclude them (#60508).
const list$ = computed(async (get) => {
  const { orgId, userId } = get(organizationAuthContext$);
  const { id } = get(pathParamsOf(artifactMentionCandidatesContract.list));
  if (!uuid().safeParse(id).success) {
    return notFound("Chat thread not found");
  }
  const [thread] = await get(db$)
    .select({ id: chatThreads.id })
    .from(chatThreads)
    .where(
      and(
        eq(chatThreads.id, id),
        eq(chatThreads.orgId, orgId),
        eq(chatThreads.userId, userId),
        eq(chatThreads.hidden, false),
      ),
    );
  if (!thread) {
    return notFound("Chat thread not found");
  }
  return {
    status: 200 as const,
    body: { projectId: null, artifacts: [], nextCursor: null },
  };
});

export const artifactMentionCandidatesRoutes: readonly RouteEntry[] = [
  {
    route: artifactMentionCandidatesContract.search,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        accept: ["session"],
      },
      search$,
    ),
  },
  {
    route: artifactMentionCandidatesContract.list,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        agentAccess: true,
      },
      list$,
    ),
  },
];
