import { workflowAsSkills$ } from "./workflow-route";
import { command } from "ccstate";
import { and, desc, eq, isNull, isNotNull, sql } from "drizzle-orm";
import { workflowsCollectionContract } from "@okouai/api-contracts/contracts/workflows";
import { workflows } from "@okouai/db/schema/workflow";
import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { setResHeader$ } from "../context/hono";
import { queryOf } from "../context/request";
import { db$ } from "../external/db";
import { pgBooleanDecoder } from "../../lib/db-structured-result";

const query$ = queryOf(workflowsCollectionContract.ownedSummaries);

export const ownedSummaries$ = command(async ({ get, set }) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const { userId, orgId } = get(organizationAuthContext$);
  const { id, q, cursor, limit } = get(query$);
  const size = id ? 1 : Number(limit ?? 20);
  const db = get(db$);
  const scope = and(
    eq(workflows.orgId, orgId),
    eq(workflows.ownerUserId, userId),
    isNull(workflows.officialDefinitionName),
    q
      ? sql`strpos(lower(concat_ws(' ',${workflows.name},${workflows.displayName},${workflows.description})),lower(${q})) > 0`
      : undefined,
  );
  // Keep timestamp precision in Postgres and scope the cursor lookup too.
  const boundary = db
    .select({ updatedAt: workflows.updatedAt, id: workflows.id })
    .from(workflows)
    .where(and(scope, cursor ? eq(workflows.id, cursor) : undefined));
  const rows = await db
    .select({
      id: workflows.id,
      name: workflows.name,
      displayName: workflows.displayName,
      description: workflows.description,
      updatedAt: workflows.updatedAt,
      hasRecap: isNotNull(workflows.recap).mapWith(pgBooleanDecoder),
      ...(id ? { recap: workflows.recap } : {}),
    })
    .from(workflows)
    .where(
      and(
        scope,
        id ? eq(workflows.id, id) : undefined,
        cursor
          ? sql`(${workflows.updatedAt},${workflows.id}) < ${boundary}`
          : undefined,
      ),
    )
    .orderBy(desc(workflows.updatedAt), desc(workflows.id))
    .limit(size + 1);
  if (id && !rows.length) {
    return notFound(
      (await get(workflowAsSkills$)) ? "Skill not found" : "Workflow not found",
    );
  }
  const items = rows.slice(0, size).map((row) => {
    return {
      id: row.id,
      title: row.displayName || row.name,
      description: row.description,
      updatedAt: row.updatedAt.toISOString(),
      hasRecap: row.hasRecap,
      ...(id
        ? {
            recap: row.recap
              ? {
                  steps: row.recap.steps.map(({ title }) => {
                    return { title };
                  }),
                  outputs: row.recap.outputs,
                }
              : null,
          }
        : {}),
    };
  });
  return {
    status: 200 as const,
    body: {
      items,
      nextCursor: rows.length > size ? (items.at(-1)?.id ?? null) : null,
    },
  };
});
