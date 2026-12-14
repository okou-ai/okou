import { presentationTemplates } from "@okouai/db/runtime/presentation-template";
import { userTemplates } from "@okouai/db/schema/user-template";
import { computed, type Computed } from "ccstate";
import { and, eq, inArray, or, sql } from "drizzle-orm";
import { performance } from "node:perf_hooks";
import {
  nullableDriverValueDecoder,
  pgBooleanDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { now } from "../../lib/time";
import { availableIdleDbConnections, db$ } from "../external/db";
import type { AgentRunContextSignals } from "./agent-run-context.signals";

interface TemplateSourceInput {
  readonly userId: string;
  readonly orgId: string;
  readonly presentationIds: readonly string[];
  readonly userTemplateIds: readonly string[];
}

const templateKind = sql`${userTemplates.manifest}->>'kind'`.mapWith(
  nullableDriverValueDecoder(pgTextDecoder),
);

/** Acquire authorized rows independently of guidance/model preparation. */
export function createRunTemplateSources(
  input$: Computed<Promise<TemplateSourceInput | null>>,
  context?: Pick<
    AgentRunContextSignals,
    "requestTemplateInputId$" | "executionPackageSources$"
  >,
) {
  return computed(async (get) => {
    // Sample before yielding so an eager send keeps its budgeted spare.
    const noSpare = context && availableIdleDbConnections() === 0;
    const input = await get(input$);
    if (
      !input ||
      (!input.presentationIds.length && !input.userTemplateIds.length)
    ) {
      return { presentations: [], mounted: [], query: null };
    }
    // At pickup the environment has already requested its client. Only a
    // normal send shares that read with execution packages, even when the
    // FIFO head is older than the send that triggered the pick.
    if (noSpare && (await get(context.requestTemplateInputId$)) !== undefined) {
      await get(context.executionPackageSources$);
    }
    const db = get(db$);
    const presentations = db
      .select({
        isPresentation: sql`true`.mapWith(pgBooleanDecoder),
        id: presentationTemplates.id,
        kind: sql`null::text`.mapWith(
          nullableDriverValueDecoder(pgTextDecoder),
        ),
        guidanceBundle: presentationTemplates.guidanceBundle,
      })
      .from(presentationTemplates)
      .where(
        and(
          inArray(presentationTemplates.id, [...input.presentationIds]),
          eq(presentationTemplates.orgId, input.orgId),
          or(
            eq(presentationTemplates.ownerUserId, input.userId),
            eq(presentationTemplates.visibility, "public"),
          ),
        ),
      );
    const mounted = db
      .select({
        isPresentation: sql`false`.mapWith(pgBooleanDecoder),
        id: userTemplates.id,
        kind: templateKind,
        guidanceBundle: userTemplates.guidanceBundle,
      })
      .from(userTemplates)
      .where(
        and(
          inArray(userTemplates.id, [...input.userTemplateIds]),
          eq(userTemplates.orgId, input.orgId),
          or(
            eq(userTemplates.ownerUserId, input.userId),
            eq(userTemplates.visibility, "organization"),
          ),
        ),
      );
    const startedAt = performance.now();
    const rows = await (input.presentationIds.length
      ? input.userTemplateIds.length
        ? presentations.unionAll(mounted)
        : presentations
      : mounted);
    const query = {
      durationMs: performance.now() - startedAt,
      finishedAt: now(),
      kind: input.presentationIds.length
        ? input.userTemplateIds.length
          ? "both"
          : "presentation"
        : "user",
    } as const;
    return {
      query,
      presentations: rows.flatMap(({ isPresentation, id, guidanceBundle }) => {
        return isPresentation ? [{ id, guidanceBundle }] : [];
      }),
      mounted: rows.flatMap(({ isPresentation, id, kind, guidanceBundle }) => {
        return isPresentation ? [] : [{ id, kind, guidanceBundle }];
      }),
    };
  });
}
