import { chatThreadMutation } from "@okouai/db/operations/chat-thread-mutation";
import { sql, type SQL, and, eq } from "drizzle-orm";
import {
  chatInputModelSelectionSchema,
  type ChatInputModelSelection,
} from "@okouai/api-contracts/contracts/chat-input-model";
import { AUTO_SELECTED_MODEL } from "@okouai/core/auto-run-model";
import type { CodexServiceTier } from "@okouai/api-contracts/contracts/chat-threads";
import {
  modelSettingsSchema,
  type ModelSettings,
  type ReasoningEffort,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { badRequestMessage } from "../../lib/error";
import { command } from "ccstate";
import { db$ } from "../external/db";
import { resolveChatModelSettings } from "./chat-reasoning-effort.service";
import {
  loadModelRouting$,
  resolveModelSelectionPin,
  isReplacedModelSelection,
  replacementSubscriptionRequired,
  type ModelRouting,
  type ModelFirstPin,
} from "./model-selection.service";
import {
  loadModelCatalog$,
  resolveCatalogRunModel,
  type ModelCatalog,
} from "./model-catalog.service";

function isUnavailablePersonalCapture(
  catalog: ModelCatalog,
  selected: ModelFirstPin,
): boolean {
  return (
    selected.modelProviderCredentialScope === "member" &&
    resolveCatalogRunModel(catalog, selected.selectedModel) === null
  );
}

/** Any account of the subscription type, including a disconnected one. */
const hasPersonalSubscriptionAccount$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly type: string;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const [account] = await get(db$)
      .select({ id: modelProviderAccounts.id })
      .from(modelProviderAccounts)
      .where(
        and(
          eq(modelProviderAccounts.orgId, args.orgId),
          eq(modelProviderAccounts.userId, args.userId),
          eq(modelProviderAccounts.type, args.type),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return account !== undefined;
  },
);

/**
 * The captured pin of a resolved selection, or its explicit error. A replaced
 * model never falls back to the system default or to Built-in billing.
 */
const capturedPin$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly catalog: ModelCatalog;
      readonly selectedModel: string;
      readonly selected: ModelFirstPin | ReturnType<typeof badRequestMessage>;
    },
    signal: AbortSignal,
  ): Promise<ModelFirstPin | ReturnType<typeof badRequestMessage>> => {
    const { catalog, selectedModel, selected } = args;
    if ("status" in selected) {
      return isReplacedModelSelection(catalog, selectedModel)
        ? badRequestMessage(
            `Model "${selectedModel}" was replaced and its replacement has no compatible route`,
          )
        : selected;
    }
    const subscriptionRequired = replacementSubscriptionRequired(
      catalog,
      selectedModel,
      selected,
    );
    // A disconnected account that is still retained keeps the subscription;
    // its queued input reports the reconnect error instead.
    if (
      subscriptionRequired &&
      !(await set(
        hasPersonalSubscriptionAccount$,
        {
          orgId: args.orgId,
          userId: args.userId,
          type: subscriptionRequired.subscriptionType,
        },
        signal,
      ))
    ) {
      return subscriptionRequired.response;
    }
    // A retained personal catalog row identifies ownership, not runtime permission.
    return isUnavailablePersonalCapture(catalog, selected)
      ? badRequestMessage(
          "The selected personal subscription model is unavailable",
        )
      : selected;
  },
);

/**
 * Capture an input's model once. Only Auto or an available personal
 * subscription model is accepted; every other selection fails explicitly.
 */
export const resolveChatInputModelSelection$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly selectedModel: string | null;
      readonly codexServiceTier: CodexServiceTier | null;
      readonly modelSettings: ModelSettings;
      readonly reasoningEffort?: ReasoningEffort;
      readonly routing: ModelRouting;
      readonly storedTier: boolean;
    },
    signal: AbortSignal,
  ) => {
    const { catalog } = args.routing;
    const selectedModel = args.selectedModel ?? AUTO_SELECTED_MODEL;
    const selected = resolveModelSelectionPin(
      args.routing,
      selectedModel,
      "capture",
    );
    const pin = await set(
      capturedPin$,
      { ...args, catalog, selectedModel, selected },
      signal,
    );
    signal.throwIfAborted();
    if ("status" in pin) {
      return pin;
    }
    const settings = resolveChatModelSettings({
      catalog,
      pin,
      modelSettings: args.modelSettings,
      requested: args.reasoningEffort,
      codexServiceTier: args.codexServiceTier,
      storedTier: args.storedTier,
    });
    if ("status" in settings) {
      return settings;
    }
    const modelSelection = chatInputModelSelectionSchema.parse({
      selectedModel: settings.selectedModel,
      codexServiceTier: settings.codexServiceTier,
      reasoningEffort: settings.reasoningEffort ?? null,
    });
    return { modelSelection, settings };
  },
);

/**
 * The successor a captured input runs for a thread selection of a replaced
 * model, or null when the thread already stores what the input runs.
 */
export function capturedModelReplacement(
  catalog: ModelCatalog,
  storedModel: string | null,
  captured: ChatInputModelSelection,
): string | null {
  return storedModel !== null &&
    captured.selectedModel !== storedModel &&
    isReplacedModelSelection(catalog, storedModel)
    ? captured.selectedModel
    : null;
}

/** A thread selection of a replaced model, rewritten when its input enqueues. */
export interface ThreadModelReplacement {
  readonly chatThreadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly replacedModel: string;
  readonly selectedModel: string;
  readonly replacedCodexServiceTier: CodexServiceTier | null;
  readonly codexServiceTier: CodexServiceTier | null;
}

export interface EnqueuedChatInputModel {
  readonly modelSelection: ChatInputModelSelection;
  readonly threadModelReplacement: ThreadModelReplacement | null;
}

/**
 * Guarded snapshot update for the atomic enqueue owner, after its input
 * event. Only a thread still on the replaced selection changes, so a concurrent
 * model change wins. The owner appends model/tier events only after this wins.
 */
export function threadModelReplacementWritePlan(
  replacement: ThreadModelReplacement,
  updatedAt: Date,
  extraCondition?: SQL,
) {
  // The tier is written only with its event, so a concurrent tier change the
  // replacement does not clear stays with the snapshot that recorded it.
  const tierChanged =
    replacement.codexServiceTier !== replacement.replacedCodexServiceTier;
  return chatThreadMutation({
    kind: "update",
    name: "model_changed",
    eventName: "model_events",
    set: {
      selectedModel: replacement.selectedModel,
      ...(tierChanged
        ? { codexServiceTier: replacement.codexServiceTier }
        : {}),
      updatedAt,
    },
    where: sql`${and(
      eq(chatThreads.id, replacement.chatThreadId),
      eq(chatThreads.userId, replacement.userId),
      eq(chatThreads.orgId, replacement.orgId),
      eq(chatThreads.selectedModel, replacement.replacedModel),
      sql`EXISTS (SELECT 1 FROM inserted)`,
      extraCondition,
    )}`,
    events: [
      { kind: "model_selection_updated", createdAt: updatedAt },
      ...(tierChanged
        ? [{ kind: "service_tier_updated" as const, createdAt: updatedAt }]
        : []),
    ],
  }).sql;
}

/**
 * Integration and automation inputs follow the same existing-thread rule. A
 * stored selection of a replaced model captures its successor, and the
 * enqueue transaction rewrites the thread to it. A stored selection that no
 * longer captures is enqueued unchanged so the queue pick rejects it visibly
 * instead of silently switching models.
 */
export const resolveEnqueuedChatInputModel$ = command(
  async (
    { get, set },
    args: {
      readonly threadId: string;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<EnqueuedChatInputModel> => {
    const db = get(db$);
    const [[thread], catalog] = await Promise.all([
      db
        .select({
          userId: chatThreads.userId,
          selectedModel: chatThreads.selectedModel,
          codexServiceTier: chatThreads.codexServiceTier,
          modelSettings: chatThreads.modelSettings,
        })
        .from(chatThreads)
        .where(eq(chatThreads.id, args.threadId))
        .limit(1),
      set(loadModelCatalog$, signal),
    ]);
    signal.throwIfAborted();
    if (!thread) {
      throw new Error("Chat thread not found while enqueuing input");
    }
    const routing = await set(
      loadModelRouting$,
      { ...args, model: thread.selectedModel },
      signal,
    );
    const result = await set(
      resolveChatInputModelSelection$,
      {
        ...args,
        selectedModel: thread.selectedModel,
        codexServiceTier: thread.codexServiceTier,
        modelSettings: modelSettingsSchema.parse(thread.modelSettings),
        routing,
        storedTier: true,
      },
      signal,
    );
    if (!("status" in result)) {
      const { modelSelection: selection } = result;
      const successor = capturedModelReplacement(
        catalog,
        thread.selectedModel,
        selection,
      );
      return {
        modelSelection: selection,
        threadModelReplacement:
          successor && thread.selectedModel
            ? {
                chatThreadId: args.threadId,
                userId: thread.userId,
                orgId: args.orgId,
                replacedModel: thread.selectedModel,
                selectedModel: successor,
                replacedCodexServiceTier: thread.codexServiceTier,
                codexServiceTier: selection.codexServiceTier,
              }
            : null,
      };
    }
    if (!thread.selectedModel) {
      throw new Error(result.body.error.message);
    }
    return {
      modelSelection: chatInputModelSelectionSchema.parse({
        selectedModel: thread.selectedModel,
        codexServiceTier: thread.codexServiceTier,
        reasoningEffort: null,
      }),
      threadModelReplacement: null,
    };
  },
);
