import { db$, writeDb$ } from "../external/db";
import { isPlatformTaskThread$ } from "./platform-task-thread.service";
import { AUTO_SELECTED_MODEL } from "@okouai/core/auto-run-model";
import { badRequestMessage } from "../../lib/error";
import { object, uuid } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import {
  modelSettingsSchema,
  type ModelSettings,
  type ModelSettingsPatch,
  type ReasoningEffort,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import type { CodexServiceTier } from "@okouai/api-contracts/contracts/chat-threads";
import { MODEL_FIRST_SELECTION_PROVIDER_ID } from "@okouai/api-contracts/validators/chat-threads";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, sql } from "drizzle-orm";
import {
  metadataCommitWithEventsSql,
  metadataModelSettingsPatchSql,
} from "./chat-thread-metadata-write-plan";
import { nowDate } from "../../lib/time";
import { chatThreadEventInsertSql } from "./chat-thread-event.service";
import { resolveChatReasoningEffort } from "./chat-reasoning-effort.service";
import { type ModelCatalog, loadModelCatalog$ } from "./model-catalog.service";
import {
  autoSelectionPin,
  validateCodexServiceTier,
  type ModelFirstPin,
  resolveModelSelectionPin$,
} from "./model-selection.service";
import { chatThreadOrganizationPredicate } from "./chat-thread-organization.service";
import { command } from "ccstate";
import { settle } from "../utils";

interface Principal {
  readonly userId: string;
  readonly orgId: string;
}

interface TitleMetadataUpdateArgs {
  readonly principal: Principal;
  readonly threadId: string;
  readonly patch: { readonly title: string };
  readonly eventId?: string;
}

interface ModelMetadataUpdateArgs {
  readonly expectedModelState?: {
    readonly selectedModel: string;
    readonly updatedAt: string;
  };
  readonly principal: Principal;
  readonly threadId: string;
  readonly patch: {
    readonly model: string | null;
    readonly reasoningEffort?: ReasoningEffort;
  };
  readonly codexServiceTier:
    | { readonly kind: "preserve" }
    | { readonly kind: "set"; readonly value: CodexServiceTier | null };
  readonly eventIds?: {
    readonly model?: string;
    readonly serviceTier?: string;
  };
}

type ChatThreadMetadataUpdateArgs =
  TitleMetadataUpdateArgs | ModelMetadataUpdateArgs;

type ChatThreadMetadataUpdateResult =
  | { readonly kind: "ok" }
  | { readonly kind: "not_found" }
  | {
      readonly kind: "response";
      readonly response: { readonly status: number; readonly body: unknown };
    };

interface CurrentModelState {
  readonly modelSettings: ModelSettings;
  readonly codexServiceTier: CodexServiceTier | null;
}

interface ModelColumns {
  readonly fastSupported: boolean;
  readonly selectedModel: string;
  readonly modelSettingsPatch: ModelSettingsPatch | undefined;
}

const currentSelection = Object.freeze({
  modelSettings: chatThreads.modelSettings,
  codexServiceTier: chatThreads.codexServiceTier,
});

function threadCondition(args: {
  readonly principal: Principal;
  readonly threadId: string;
  readonly expectedModelState?: {
    readonly selectedModel: string;
    readonly updatedAt: string;
  };
}) {
  return and(
    eq(chatThreads.id, args.threadId),
    eq(chatThreads.userId, args.principal.userId),
    chatThreadOrganizationPredicate(args.principal.orgId),
    args.expectedModelState
      ? and(
          eq(chatThreads.selectedModel, args.expectedModelState.selectedModel),
          sql`${chatThreads.updatedAt} = ${args.expectedModelState.updatedAt}::timestamp`,
        )
      : undefined,
  );
}

type PreparedPin =
  ModelFirstPin | { readonly status: number; readonly body: unknown } | null;

function resolveModelColumns(
  catalog: ModelCatalog,
  args: ModelMetadataUpdateArgs,
  current: CurrentModelState,
  preparedPin: PreparedPin,
):
  | { readonly kind: "ok"; readonly columns: ModelColumns }
  | Extract<ChatThreadMetadataUpdateResult, { readonly kind: "response" }> {
  const pin = args.patch.model === null ? autoSelectionPin() : preparedPin;
  if (pin === null) {
    throw new Error("Prepared model selection is missing");
  }
  if ("status" in pin) {
    return { kind: "response", response: pin };
  }
  const effort = resolveChatReasoningEffort({
    catalog,
    selectedModel: pin.selectedModel,
    modelProviderType: pin.modelProviderType,
    modelSettings: modelSettingsSchema.parse(current.modelSettings),
    requested: args.patch.reasoningEffort,
  });
  if ("status" in effort) {
    return { kind: "response", response: effort };
  }
  const codexServiceTier =
    args.codexServiceTier.kind === "preserve"
      ? current.codexServiceTier
      : args.codexServiceTier.value;
  const tierError = validateCodexServiceTier({
    catalog,
    pin,
    codexServiceTier,
  });
  if (tierError) {
    return { kind: "response", response: tierError };
  }
  return {
    kind: "ok",
    columns: {
      fastSupported:
        validateCodexServiceTier({ catalog, pin, codexServiceTier: "fast" }) ===
        undefined,
      selectedModel: pin.selectedModel,
      modelSettingsPatch: effort.modelSettingsPatch,
    },
  };
}

interface PreparedMetadataModel {
  readonly catalog: ModelCatalog;
  readonly pin: PreparedPin;
}

type PreparedMetadataOutcome =
  | { readonly ok: true; readonly value: PreparedMetadataModel }
  | { readonly ok: false; readonly error: unknown };

/** Capture one catalog snapshot and resolve routing before the SQL write. */
const prepareMetadataModel$ = command(
  async (
    { set },
    args: ModelMetadataUpdateArgs,
    signal: AbortSignal,
  ): Promise<PreparedMetadataModel> => {
    const catalog = await set(loadModelCatalog$, signal);
    signal.throwIfAborted();
    if (args.patch.model === null) {
      return { catalog, pin: null };
    }
    const pin = await set(
      resolveModelSelectionPin$,
      {
        purpose: "configure",
        ...args.principal,
        catalog,
        modelSelection: {
          modelProviderId: MODEL_FIRST_SELECTION_PROVIDER_ID,
          selectedModel: args.patch.model,
        },
      },
      signal,
    );
    return { catalog, pin };
  },
);

function metadataPreparationDisposition(prepared: PreparedMetadataOutcome) {
  if (!prepared.ok) {
    return { kind: "error" as const, error: prepared.error };
  }
  const pin = prepared.value.pin;
  if (pin !== null && "status" in pin) {
    return { kind: "response" as const, response: pin };
  }
  return { kind: "ready" as const, value: prepared.value };
}

const updatedRowSchema = object({ id: uuid() });

const commitMetadata$ = command(
  async (
    { get, set },
    args: ModelMetadataUpdateArgs,
    prepared: PreparedMetadataOutcome,
    signal: AbortSignal,
  ): Promise<ChatThreadMetadataUpdateResult> => {
    signal.throwIfAborted();
    const readDb = get(db$);
    const proposal = metadataPreparationDisposition(prepared);
    if (proposal.kind !== "ready") {
      const [owned] = await readDb
        .select({ id: chatThreads.id })
        .from(chatThreads)
        .where(threadCondition(args))
        .limit(1);
      signal.throwIfAborted();
      if (!owned) {
        return { kind: "not_found" };
      }
      if (proposal.kind === "error") {
        throw proposal.error;
      }
      return proposal;
    }
    const [current] = await readDb
      .select(currentSelection)
      .from(chatThreads)
      .where(threadCondition(args))
      .limit(1);
    signal.throwIfAborted();
    if (!current) {
      return { kind: "not_found" };
    }
    if (
      args.patch.model !== null &&
      args.patch.model !== AUTO_SELECTED_MODEL &&
      (await set(
        isPlatformTaskThread$,
        {
          threadId: args.threadId,
          orgId: args.principal.orgId,
          userId: args.principal.userId,
        },
        signal,
      ))
    ) {
      return {
        kind: "response",
        response: badRequestMessage("Platform task threads use Okou"),
      };
    }
    const { catalog, pin } = proposal.value;
    const model = resolveModelColumns(catalog, args, current, pin);
    if (model.kind === "response") {
      return model;
    }
    const updatedAt = nowDate();
    const db = set(writeDb$);
    const columns = model.columns;
    const updated = db
      .update(chatThreads)
      .set({
        updatedAt,
        selectedModel: columns.selectedModel,
        ...(columns.modelSettingsPatch
          ? {
              modelSettings: metadataModelSettingsPatchSql(
                columns.modelSettingsPatch,
              ),
            }
          : {}),
        ...(args.codexServiceTier.kind === "set"
          ? { codexServiceTier: args.codexServiceTier.value }
          : {}),
      })
      .where(
        and(
          threadCondition(args),
          args.codexServiceTier.kind === "preserve" && !columns.fastSupported
            ? sql`${chatThreads.codexServiceTier} IS DISTINCT FROM ${sql.param("fast", chatThreads.codexServiceTier)}`
            : undefined,
        ),
      )
      .returning({
        id: chatThreads.id,
        selectedModel: chatThreads.selectedModel,
        codexServiceTier: chatThreads.codexServiceTier,
        updatedAt: chatThreads.updatedAt,
      });
    const commitQuery = metadataCommitWithEventsSql({
      updated: updated.getSQL(),
      ...args.principal,
      // The event carries the resolved model the snapshot stores, so replay
      // never restores a replaced model.
      events: [
        {
          kind: "model_selection_updated",
          modelSettingsPatch: columns.modelSettingsPatch,
          eventId: args.eventIds?.model,
        },
        {
          kind: "service_tier_updated",
          eventId: args.eventIds?.serviceTier,
        },
      ],
    });
    const [row] = parseRawRows(updatedRowSchema, await db.execute(commitQuery));
    signal.throwIfAborted();
    return row ? { kind: "ok" } : { kind: "not_found" };
  },
);

/** One statement owns a manual rename and its ordered list event. */
const commitTitleMetadata$ = command(
  async (
    { set },
    args: TitleMetadataUpdateArgs,
    signal: AbortSignal,
  ): Promise<ChatThreadMetadataUpdateResult> => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const updatedAt = nowDate();
    const updated = db
      .update(chatThreads)
      .set({
        updatedAt,
        title: args.patch.title,
        renamedAt: updatedAt,
      })
      .where(threadCondition(args))
      .returning({ id: chatThreads.id });
    const [state] = parseRawRows(
      updatedRowSchema,
      await db.execute(
        chatThreadEventInsertSql(
          {
            kind: "renamed",
            userId: args.principal.userId,
            orgId: args.principal.orgId,
            chatThreadId: args.threadId,
            title: args.patch.title,
            eventId: args.eventId,
            createdAt: updatedAt,
          },
          {
            cte: sql`updated AS (${updated.getSQL()})`,
            gate: sql`EXISTS (SELECT 1 FROM updated)`,
            result: sql`SELECT id FROM updated`,
          },
        ),
      ),
    );
    signal.throwIfAborted();
    return state ? { kind: "ok" } : { kind: "not_found" };
  },
);

export const updateChatThreadMetadata$ = command(
  async (
    { set },
    args: ChatThreadMetadataUpdateArgs,
    signal: AbortSignal,
  ): Promise<ChatThreadMetadataUpdateResult> => {
    signal.throwIfAborted();
    if (!("codexServiceTier" in args)) {
      return await set(commitTitleMetadata$, args, signal);
    }
    // Ownership remains the first returned refusal even if independent model
    // preparation fails. No preparation error reaches the write statement.
    const prepared = await settle(
      set(prepareMetadataModel$, args, signal),
      signal,
    );
    signal.throwIfAborted();
    return await set(commitMetadata$, args, prepared, signal);
  },
);
