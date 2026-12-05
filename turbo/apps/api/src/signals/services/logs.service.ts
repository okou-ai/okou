import { computed, type Computed } from "ccstate";
import { publicRunFailureReason } from "../../lib/run-failure";
import {
  triggerSourceSchema,
  type LogDetail,
  type LogStatus,
  type TriggerSource,
} from "@okouai/api-contracts/contracts/logs";
import { isBuiltInModelProviderType } from "@okouai/api-contracts/contracts/model-provider-types";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { and, eq } from "drizzle-orm";

import { db$ } from "../external/db";
import { logDetailRunSelection } from "./log-detail-run-selection";
import { runContextObservation } from "./run-context-observation.service";
import { tapError } from "../utils";

function normalizeTriggerSource(
  source: string | null | undefined,
): TriggerSource | null {
  const parsed = triggerSourceSchema.safeParse(source);
  return parsed.success ? parsed.data : null;
}

interface LogDetailParams {
  runId: string;
  userId: string;
  orgId: string;
}

export function logDetail(
  params: LogDetailParams,
): Computed<Promise<LogDetail | null>> {
  const detail$ = computed(async (get) => {
    const db = get(db$);

    const [result] = await db
      .select({
        run: logDetailRunSelection(),
        triggerSource: agentRuns.triggerSource,
        modelProvider: agentRuns.modelProvider,
        selectedModel: agentRuns.selectedModel,
        modelRuntimeProvider: agentRuns.modelRuntimeProvider,
        modelRuntimeModel: agentRuns.modelRuntimeModel,
      })
      .from(agentRuns)
      .where(
        and(
          eq(agentRuns.id, params.runId),
          eq(agentRuns.userId, params.userId),
          eq(agentRuns.orgId, params.orgId),
        ),
      )
      .limit(1);

    return result ?? null;
  });
  const run$ = computed(async (get) => {
    return (await get(detail$))?.run ?? null;
  });
  const snapshot$ = runContextObservation({ runId: params.runId, run: run$ });

  return computed(async (get): Promise<LogDetail | null> => {
    const result = await get(detail$);
    if (!result) {
      return null;
    }

    const {
      run,
      triggerSource,
      modelProvider,
      selectedModel,
      modelRuntimeProvider,
      modelRuntimeModel,
    } = result;
    const snapshot = await tapError(get(snapshot$));
    const framework =
      snapshot?.cliAgentType ?? run.launchSnapshot?.framework ?? null;

    return {
      id: run.id,
      sessionId: run.frameworkSessionId,
      framework,
      modelProvider: isBuiltInModelProviderType(modelProvider)
        ? "built-in"
        : (modelProvider ?? null),
      selectedModel: selectedModel ?? null,
      modelRuntimeProvider: modelRuntimeProvider ?? null,
      modelRuntimeModel: modelRuntimeModel ?? null,
      triggerSource: normalizeTriggerSource(triggerSource),
      status: run.status as LogStatus,
      prompt: run.prompt,
      appendSystemPrompt: snapshot?.appendSystemPrompt ?? null,
      failureReason: publicRunFailureReason(
        run.status,
        run.failureReason,
        modelProvider,
      ),
      createdAt: run.createdAt.toISOString(),
      startedAt: run.startedAt?.toISOString() ?? null,
      completedAt: run.completedAt?.toISOString() ?? null,
    };
  });
}
