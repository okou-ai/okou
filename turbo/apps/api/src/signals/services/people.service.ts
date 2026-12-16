import { randomUUID } from "node:crypto";
import type {
  CreatePeopleFormInput,
  CreatePeopleListInput,
  PeopleForm,
  PeopleFormAnswers,
  PeopleListDetail,
  PeopleListRow,
  PeopleListSummary,
  UpdatePeopleListInput,
  UpdatePeopleListRowInput,
  UpsertPeopleListRowItem,
} from "@okouai/api-contracts/contracts/people";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  peopleForms,
  peopleListRows,
  peopleLists,
} from "@okouai/db/schema/people";
import { command } from "ccstate";
import { and, asc, desc, eq, inArray, sql } from "drizzle-orm";

import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";

interface OwnerScope {
  readonly orgId: string;
  readonly userId: string;
}

type PeopleFormRow = typeof peopleForms.$inferSelect;
type PeopleListDbRow = typeof peopleLists.$inferSelect;
type PeopleListItemDbRow = typeof peopleListRows.$inferSelect;

export type PeopleMutationResult<T> =
  | { readonly kind: "ok"; readonly data: T }
  | { readonly kind: "not_found"; readonly message: string }
  | { readonly kind: "bad_request"; readonly message: string }
  | { readonly kind: "conflict"; readonly message: string };

interface ListCounts {
  readonly totalCount: number;
  readonly likedCount: number;
  readonly dislikedCount: number;
  readonly selectedCount: number;
  readonly verifiedEmailCount: number;
}

const EMPTY_COUNTS: ListCounts = Object.freeze({
  totalCount: 0,
  likedCount: 0,
  dislikedCount: 0,
  selectedCount: 0,
  verifiedEmailCount: 0,
});

function serializeForm(row: PeopleFormRow): PeopleForm {
  return {
    id: row.id,
    chatThreadId: row.chatThreadId,
    skillSlug: row.skillSlug,
    title: row.title,
    description: row.description,
    submitLabel: row.submitLabel,
    fields: [...row.fields],
    status: row.status,
    answers: row.answers,
    submittedAt: row.submittedAt ? row.submittedAt.toISOString() : null,
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
  };
}

function serializeListRow(row: PeopleListItemDbRow): PeopleListRow {
  return {
    id: row.id,
    listId: row.listId,
    dedupeKey: row.dedupeKey,
    rank: row.rank,
    name: row.name,
    role: row.role,
    organization: row.organization,
    location: row.location,
    avatarUrl: row.avatarUrl,
    profileUrl: row.profileUrl,
    email: row.email,
    emailStatus: row.emailStatus,
    whyMatch: row.whyMatch,
    whyNow: row.whyNow,
    evidence: [...row.evidence],
    fields: { ...row.fields },
    feedback: row.feedback,
    feedbackReason: row.feedbackReason,
    isSelected: row.isSelected,
    outreachStatus: row.outreachStatus,
    userNotes: row.userNotes,
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
  };
}

function computeRowCounts(rows: readonly PeopleListRow[]): ListCounts {
  let likedCount = 0;
  let dislikedCount = 0;
  let selectedCount = 0;
  let verifiedEmailCount = 0;
  for (const row of rows) {
    if (row.feedback === "liked") {
      likedCount += 1;
    } else if (row.feedback === "disliked") {
      dislikedCount += 1;
    }
    if (row.isSelected) {
      selectedCount += 1;
    }
    if (row.email !== null && row.emailStatus === "valid") {
      verifiedEmailCount += 1;
    }
  }
  return {
    totalCount: rows.length,
    likedCount,
    dislikedCount,
    selectedCount,
    verifiedEmailCount,
  };
}

function serializeListSummary(
  row: PeopleListDbRow,
  counts: ListCounts,
): PeopleListSummary {
  return {
    id: row.id,
    chatThreadId: row.chatThreadId,
    sourceFormId: row.sourceFormId,
    skillSlug: row.skillSlug,
    title: row.title,
    criteriaSummary: row.criteriaSummary,
    columns: [...row.columns],
    recommendedAction: row.recommendedAction,
    ...counts,
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
  };
}

function serializeListDetail(
  row: PeopleListDbRow,
  rows: readonly PeopleListRow[],
): PeopleListDetail {
  return {
    ...serializeListSummary(row, computeRowCounts(rows)),
    rows: [...rows],
  };
}

function isAnswerProvided(
  value: PeopleFormAnswers[string] | undefined,
): boolean {
  if (value === undefined) {
    return false;
  }
  if (typeof value === "string") {
    return value.trim().length > 0;
  }
  if (Array.isArray(value)) {
    return value.some((item) => {
      return item.trim().length > 0;
    });
  }
  return true;
}

const threadOwnedByUser$ = command(
  async ({ get }, input: OwnerScope & { readonly threadId: string }) => {
    const [thread] = await get(db$)
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(
        and(
          eq(chatThreads.id, input.threadId),
          eq(chatThreads.orgId, input.orgId),
          eq(chatThreads.userId, input.userId),
        ),
      )
      .limit(1);
    return thread !== undefined;
  },
);

const loadOwnedListRow$ = command(
  async ({ get }, input: OwnerScope & { readonly listId: string }) => {
    const [list] = await get(db$)
      .select()
      .from(peopleLists)
      .where(
        and(
          eq(peopleLists.id, input.listId),
          eq(peopleLists.orgId, input.orgId),
          eq(peopleLists.userId, input.userId),
        ),
      )
      .limit(1);
    return list ?? null;
  },
);

const loadListItems$ = command(async ({ get }, listId: string) => {
  const rows = await get(db$)
    .select()
    .from(peopleListRows)
    .where(eq(peopleListRows.listId, listId))
    .orderBy(asc(peopleListRows.rank), asc(peopleListRows.createdAt));
  return rows.map(serializeListRow);
});

export const createPeopleForm$ = command(
  async (
    { set },
    input: OwnerScope & CreatePeopleFormInput,
  ): Promise<PeopleMutationResult<PeopleForm>> => {
    const ownsThread = await set(threadOwnedByUser$, {
      orgId: input.orgId,
      userId: input.userId,
      threadId: input.threadId,
    });
    if (!ownsThread) {
      return { kind: "not_found", message: "Chat thread not found" };
    }

    const now = nowDate();
    const [created] = await set(writeDb$)
      .insert(peopleForms)
      .values({
        id: randomUUID(),
        orgId: input.orgId,
        userId: input.userId,
        chatThreadId: input.threadId,
        skillSlug: input.skillSlug ?? null,
        title: input.title,
        description: input.description ?? null,
        submitLabel: input.submitLabel ?? null,
        fields: input.fields,
        status: "pending",
        answers: null,
        submittedAt: null,
        createdAt: now,
        updatedAt: now,
      })
      .returning();

    if (!created) {
      return { kind: "bad_request", message: "Failed to create people form" };
    }
    return { kind: "ok", data: serializeForm(created) };
  },
);

export const getPeopleForm$ = command(
  async (
    { get },
    input: OwnerScope & { readonly formId: string },
  ): Promise<PeopleForm | null> => {
    const [form] = await get(db$)
      .select()
      .from(peopleForms)
      .where(
        and(
          eq(peopleForms.id, input.formId),
          eq(peopleForms.orgId, input.orgId),
          eq(peopleForms.userId, input.userId),
        ),
      )
      .limit(1);
    return form ? serializeForm(form) : null;
  },
);

export const submitPeopleForm$ = command(
  async (
    { get, set },
    input: OwnerScope & {
      readonly formId: string;
      readonly answers: PeopleFormAnswers;
    },
  ): Promise<PeopleMutationResult<PeopleForm>> => {
    const [existing] = await get(db$)
      .select()
      .from(peopleForms)
      .where(
        and(
          eq(peopleForms.id, input.formId),
          eq(peopleForms.orgId, input.orgId),
          eq(peopleForms.userId, input.userId),
        ),
      )
      .limit(1);
    if (!existing) {
      return { kind: "not_found", message: "People form not found" };
    }
    if (existing.status !== "pending") {
      return {
        kind: "conflict",
        message: "This form has already been submitted or dismissed.",
      };
    }

    for (const field of existing.fields) {
      if (field.required && !isAnswerProvided(input.answers[field.key])) {
        return {
          kind: "bad_request",
          message: `Missing required field: ${field.label}`,
        };
      }
    }

    const now = nowDate();
    const [updated] = await set(writeDb$)
      .update(peopleForms)
      .set({
        status: "submitted",
        answers: input.answers,
        submittedAt: now,
        updatedAt: now,
      })
      .where(
        and(
          eq(peopleForms.id, input.formId),
          eq(peopleForms.orgId, input.orgId),
          eq(peopleForms.userId, input.userId),
          eq(peopleForms.status, "pending"),
        ),
      )
      .returning();

    if (!updated) {
      return {
        kind: "conflict",
        message: "This form has already been submitted or dismissed.",
      };
    }
    return { kind: "ok", data: serializeForm(updated) };
  },
);

export const dismissPeopleForm$ = command(
  async (
    { get, set },
    input: OwnerScope & { readonly formId: string },
  ): Promise<PeopleMutationResult<PeopleForm>> => {
    const now = nowDate();
    const [updated] = await set(writeDb$)
      .update(peopleForms)
      .set({
        status: "dismissed",
        updatedAt: now,
      })
      .where(
        and(
          eq(peopleForms.id, input.formId),
          eq(peopleForms.orgId, input.orgId),
          eq(peopleForms.userId, input.userId),
          eq(peopleForms.status, "pending"),
        ),
      )
      .returning();

    if (updated) {
      return { kind: "ok", data: serializeForm(updated) };
    }

    const [existing] = await get(db$)
      .select({ id: peopleForms.id })
      .from(peopleForms)
      .where(
        and(
          eq(peopleForms.id, input.formId),
          eq(peopleForms.orgId, input.orgId),
          eq(peopleForms.userId, input.userId),
        ),
      )
      .limit(1);
    return existing
      ? {
          kind: "conflict",
          message: "This form has already been submitted or dismissed.",
        }
      : { kind: "not_found", message: "People form not found" };
  },
);

export const createPeopleList$ = command(
  async (
    { get, set },
    input: OwnerScope & CreatePeopleListInput,
  ): Promise<PeopleMutationResult<PeopleListDetail>> => {
    const ownsThread = await set(threadOwnedByUser$, {
      orgId: input.orgId,
      userId: input.userId,
      threadId: input.threadId,
    });
    if (!ownsThread) {
      return { kind: "not_found", message: "Chat thread not found" };
    }

    if (input.sourceFormId) {
      const [form] = await get(db$)
        .select({ id: peopleForms.id })
        .from(peopleForms)
        .where(
          and(
            eq(peopleForms.id, input.sourceFormId),
            eq(peopleForms.orgId, input.orgId),
            eq(peopleForms.userId, input.userId),
            eq(peopleForms.chatThreadId, input.threadId),
          ),
        )
        .limit(1);
      if (!form) {
        return { kind: "not_found", message: "Source form not found" };
      }
    }

    const now = nowDate();
    const [created] = await set(writeDb$)
      .insert(peopleLists)
      .values({
        id: randomUUID(),
        orgId: input.orgId,
        userId: input.userId,
        chatThreadId: input.threadId,
        sourceFormId: input.sourceFormId ?? null,
        skillSlug: input.skillSlug ?? null,
        title: input.title,
        criteriaSummary: input.criteriaSummary ?? null,
        columns: input.columns,
        recommendedAction: input.recommendedAction ?? null,
        createdAt: now,
        updatedAt: now,
      })
      .returning();

    if (!created) {
      return { kind: "bad_request", message: "Failed to create people list" };
    }
    return { kind: "ok", data: serializeListDetail(created, []) };
  },
);

export const listThreadPeopleLists$ = command(
  async (
    { get, set },
    input: OwnerScope & { readonly threadId: string },
  ): Promise<PeopleListSummary[] | null> => {
    const ownsThread = await set(threadOwnedByUser$, input);
    if (!ownsThread) {
      return null;
    }

    const lists = await get(db$)
      .select()
      .from(peopleLists)
      .where(
        and(
          eq(peopleLists.chatThreadId, input.threadId),
          eq(peopleLists.orgId, input.orgId),
          eq(peopleLists.userId, input.userId),
        ),
      )
      .orderBy(desc(peopleLists.createdAt));

    if (lists.length === 0) {
      return [];
    }

    const listIds = lists.map((item) => {
      return item.id;
    });
    const rowStats = await get(db$)
      .select({
        listId: peopleListRows.listId,
        feedback: peopleListRows.feedback,
        isSelected: peopleListRows.isSelected,
        email: peopleListRows.email,
        emailStatus: peopleListRows.emailStatus,
      })
      .from(peopleListRows)
      .where(inArray(peopleListRows.listId, listIds));

    const countsByList = new Map<
      string,
      {
        totalCount: number;
        likedCount: number;
        dislikedCount: number;
        selectedCount: number;
        verifiedEmailCount: number;
      }
    >();

    for (const row of rowStats) {
      let current = countsByList.get(row.listId);
      if (!current) {
        current = {
          totalCount: 0,
          likedCount: 0,
          dislikedCount: 0,
          selectedCount: 0,
          verifiedEmailCount: 0,
        };
        countsByList.set(row.listId, current);
      }
      current.totalCount += 1;
      if (row.feedback === "liked") {
        current.likedCount += 1;
      } else if (row.feedback === "disliked") {
        current.dislikedCount += 1;
      }
      if (row.isSelected) {
        current.selectedCount += 1;
      }
      if (row.email !== null && row.emailStatus === "valid") {
        current.verifiedEmailCount += 1;
      }
    }

    return lists.map((list) => {
      return serializeListSummary(
        list,
        countsByList.get(list.id) ?? EMPTY_COUNTS,
      );
    });
  },
);

export const getPeopleList$ = command(
  async (
    { set },
    input: OwnerScope & { readonly listId: string },
  ): Promise<PeopleListDetail | null> => {
    const list = await set(loadOwnedListRow$, input);
    if (!list) {
      return null;
    }
    const rows = await set(loadListItems$, list.id);
    return serializeListDetail(list, rows);
  },
);

export const updatePeopleList$ = command(
  async (
    { set },
    input: OwnerScope & { readonly listId: string } & UpdatePeopleListInput,
  ): Promise<PeopleMutationResult<PeopleListDetail>> => {
    const now = nowDate();
    const patch: Partial<typeof peopleLists.$inferInsert> = {
      updatedAt: now,
    };
    if (input.title !== undefined) {
      patch.title = input.title;
    }
    if (input.criteriaSummary !== undefined) {
      patch.criteriaSummary = input.criteriaSummary;
    }
    if (input.columns !== undefined) {
      patch.columns = input.columns;
    }
    if (input.recommendedAction !== undefined) {
      patch.recommendedAction = input.recommendedAction;
    }

    const [updated] = await set(writeDb$)
      .update(peopleLists)
      .set(patch)
      .where(
        and(
          eq(peopleLists.id, input.listId),
          eq(peopleLists.orgId, input.orgId),
          eq(peopleLists.userId, input.userId),
        ),
      )
      .returning();

    if (!updated) {
      return { kind: "not_found", message: "People list not found" };
    }
    const rows = await set(loadListItems$, updated.id);
    return { kind: "ok", data: serializeListDetail(updated, rows) };
  },
);

export const upsertPeopleListRows$ = command(
  async (
    { set },
    input: OwnerScope & {
      readonly listId: string;
      readonly rows: readonly UpsertPeopleListRowItem[];
    },
  ): Promise<PeopleMutationResult<PeopleListDetail>> => {
    const list = await set(loadOwnedListRow$, {
      orgId: input.orgId,
      userId: input.userId,
      listId: input.listId,
    });
    if (!list) {
      return { kind: "not_found", message: "People list not found" };
    }

    // Deduplicate within the same request batch so Postgres ON CONFLICT DO UPDATE
    // never attempts to update the same (list_id, dedupe_key) row twice.
    const deduped = new Map<string, UpsertPeopleListRowItem>();
    for (const row of input.rows) {
      deduped.set(row.dedupeKey, row);
    }

    const now = nowDate();
    const values = [...deduped.values()].map((item, index) => {
      return {
        id: randomUUID(),
        listId: list.id,
        dedupeKey: item.dedupeKey,
        rank: item.rank ?? index,
        name: item.name,
        role: item.role ?? null,
        organization: item.organization ?? null,
        location: item.location ?? null,
        avatarUrl: item.avatarUrl ?? null,
        profileUrl: item.profileUrl ?? null,
        email: item.email ?? null,
        emailStatus:
          item.emailStatus ?? (item.email ? "unverified" : "none"),
        whyMatch: item.whyMatch ?? null,
        whyNow: item.whyNow ?? null,
        evidence: item.evidence ?? [],
        fields: item.fields ?? {},
        createdAt: now,
        updatedAt: now,
      };
    });

    await set(writeDb$)
      .insert(peopleListRows)
      .values(values)
      .onConflictDoUpdate({
        target: [peopleListRows.listId, peopleListRows.dedupeKey],
        set: {
          rank: sql`excluded.rank`,
          name: sql`excluded.name`,
          role: sql`excluded.role`,
          organization: sql`excluded.organization`,
          location: sql`excluded.location`,
          avatarUrl: sql`excluded.avatar_url`,
          profileUrl: sql`excluded.profile_url`,
          email: sql`excluded.email`,
          emailStatus: sql`excluded.email_status`,
          whyMatch: sql`excluded.why_match`,
          whyNow: sql`excluded.why_now`,
          evidence: sql`excluded.evidence`,
          fields: sql`excluded.fields`,
          updatedAt: now,
        },
      });

    const [touchedList] = await set(writeDb$)
      .update(peopleLists)
      .set({ updatedAt: now })
      .where(eq(peopleLists.id, list.id))
      .returning();

    const rows = await set(loadListItems$, list.id);
    return {
      kind: "ok",
      data: serializeListDetail(touchedList ?? list, rows),
    };
  },
);

export const updatePeopleListRow$ = command(
  async (
    { set },
    input: OwnerScope & {
      readonly listId: string;
      readonly rowId: string;
    } & UpdatePeopleListRowInput,
  ): Promise<PeopleMutationResult<PeopleListRow>> => {
    const list = await set(loadOwnedListRow$, {
      orgId: input.orgId,
      userId: input.userId,
      listId: input.listId,
    });
    if (!list) {
      return { kind: "not_found", message: "People list not found" };
    }

    const now = nowDate();
    const patch: Partial<typeof peopleListRows.$inferInsert> = {
      updatedAt: now,
    };
    if (input.feedback !== undefined) {
      patch.feedback = input.feedback;
      if (input.feedback !== "disliked" && input.feedbackReason === undefined) {
        patch.feedbackReason = null;
      }
    }
    if (input.feedbackReason !== undefined) {
      patch.feedbackReason = input.feedbackReason;
    }
    if (input.isSelected !== undefined) {
      patch.isSelected = input.isSelected;
    }
    if (input.outreachStatus !== undefined) {
      patch.outreachStatus = input.outreachStatus;
    }
    if (input.userNotes !== undefined) {
      patch.userNotes = input.userNotes;
    }

    const [updated] = await set(writeDb$)
      .update(peopleListRows)
      .set(patch)
      .where(
        and(
          eq(peopleListRows.id, input.rowId),
          eq(peopleListRows.listId, list.id),
        ),
      )
      .returning();

    if (!updated) {
      return { kind: "not_found", message: "People list row not found" };
    }

    await set(writeDb$)
      .update(peopleLists)
      .set({ updatedAt: now })
      .where(eq(peopleLists.id, list.id));

    return { kind: "ok", data: serializeListRow(updated) };
  },
);

export const batchSelectPeopleListRows$ = command(
  async (
    { set },
    input: OwnerScope & {
      readonly listId: string;
      readonly rowIds: readonly string[];
      readonly isSelected: boolean;
    },
  ): Promise<PeopleMutationResult<{ readonly updatedCount: number }>> => {
    const list = await set(loadOwnedListRow$, {
      orgId: input.orgId,
      userId: input.userId,
      listId: input.listId,
    });
    if (!list) {
      return { kind: "not_found", message: "People list not found" };
    }

    const now = nowDate();
    const updated = await set(writeDb$)
      .update(peopleListRows)
      .set({
        isSelected: input.isSelected,
        updatedAt: now,
      })
      .where(
        and(
          eq(peopleListRows.listId, list.id),
          inArray(peopleListRows.id, [...input.rowIds]),
        ),
      )
      .returning({ id: peopleListRows.id });

    if (updated.length > 0) {
      await set(writeDb$)
        .update(peopleLists)
        .set({ updatedAt: now })
        .where(eq(peopleLists.id, list.id));
    }

    return { kind: "ok", data: { updatedCount: updated.length } };
  },
);
