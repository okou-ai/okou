import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { command, computed, type Computed } from "ccstate";
import { sandboxNodeSources } from "./run-execution-defaults";
import { generateOkouToken } from "../auth/tokens";
import type { AgentRunContextSignals } from "./agent-run-context.signals";
import type { ThreadContext } from "./thread-context.signals";
import type { PickedThreadInputEvent } from "./thread-run-prompt/types";

interface OkouTokenInput {
  readonly userId: string;
  readonly runId: string;
  readonly orgId: string;
  readonly featureOverrides: FeatureSwitchContext["overrides"];
  readonly options: NonNullable<Parameters<typeof generateOkouToken>[4]> & {
    readonly nodeAccess: boolean;
  };
}

/** Capture token facts from the owning picked-event graph before signing. */
export function createOkouTokenInputSignals(
  bootstrap: AgentRunContextSignals,
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
  threadContext: ThreadContext,
) {
  return computed(async (get): Promise<OkouTokenInput> => {
    const [event, features, snapshot] = await Promise.all([
      get(pickedEvent$),
      get(bootstrap.featureSwitches$),
      get(threadContext.connectorSnapshot$),
    ]);
    if (!event) {
      throw new Error("The Okou run token requires a picked event");
    }
    if ("status" in snapshot) {
      throw new Error("The Okou run token requires a connector snapshot");
    }
    const customConnectorSourceIds = Object.fromEntries(
      snapshot.customConnectorContext.targets.flatMap((target) => {
        return target.kind === "custom" && target.sourceId
          ? [[target.customConnectorId, target.sourceId] as const]
          : [];
      }),
    );
    const { mcpConnectorSlugs, connectorSourceIdBySlug } =
      snapshot.storedConnectorMetadataContext;
    const builtinConnectorSourceIds = Object.fromEntries(
      mcpConnectorSlugs.flatMap((connectorSlug) => {
        const sourceId = connectorSourceIdBySlug[connectorSlug];
        return sourceId === undefined ? [] : [[connectorSlug, sourceId]];
      }),
    );
    return {
      userId: bootstrap.userId,
      runId: get(threadContext.runIds$).runId,
      orgId: bootstrap.orgId,
      featureOverrides: features.overrides,
      options: {
        chatThreadId: event.chatThreadId,
        // A queued child can outlive its parent. Only a verified server-side
        // receipt may carry the parent's access into a new agent Run.
        nodeAccess:
          event.contextType === "agent_run"
            ? event.sourceNodeAccess === true
            : event.contextType !== null &&
              sandboxNodeSources.includes(event.contextType),
        personalExecution: true,
        ...(event.contextType === "proactive"
          ? { dataSearchEnabled: false }
          : {}),
        ...(Object.keys(customConnectorSourceIds).length === 0
          ? {}
          : { customConnectorSourceIds }),
        ...(Object.keys(builtinConnectorSourceIds).length === 0
          ? {}
          : { builtinConnectorSourceIds }),
      },
    };
  });
}

/** Sign the authorization receipt from the selected admission facts. */
export const prepareOkouToken$ = command(
  (_store, input: OkouTokenInput, signal: AbortSignal): string => {
    signal.throwIfAborted();
    const features = {
      userId: input.userId,
      orgId: input.orgId,
      overrides: input.featureOverrides,
    };
    return generateOkouToken(
      input.userId,
      input.runId,
      input.orgId,
      (key) => {
        return isFeatureEnabled(key, features);
      },
      input.options,
    );
  },
);
