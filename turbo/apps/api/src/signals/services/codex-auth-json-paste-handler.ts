import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command } from "ccstate";

import {
  upsertPersonalModelProviderAccount$,
  type PersonalProviderAccountMutation,
} from "./model-provider-account.service";
import type { DeviceAuthSessionPublication } from "./model-provider-device-session-publication";
import {
  parseCodexAuthJson,
  extractCodexAccountEmailFromIdToken,
  isCodexAuthJsonShapeError,
  isCodexAuthJsonFreePlanError,
} from "./codex-auth-json-parser";
import {
  fetchCodexUsageMetadata,
  isCodexUsageRequestError,
} from "./codex-usage.service";
import {
  invalidateCodexResetCreditExpiry,
  prepareCodexResetCreditExpiryRead,
} from "./codex-reset-credit-expiry.service";
import { usageAuthRetryAfterMs } from "./subscription-usage-cache";
import { refreshPersonalModelProviderSubscriptionUsage$ } from "./model-provider-subscription-usage.service";
import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import { settle, throwIfAbort } from "../utils";

const L = logger("api:personal-model-providers");

interface CodexImport {
  readonly orgId: string;
  readonly userId: string;
  readonly rawAuthJson: string;
  readonly mode: PersonalProviderAccountMutation;
  readonly authSession?: DeviceAuthSessionPublication;
  readonly featureSwitchContext: FeatureSwitchContext;
}

type ParsedCodexAuthJson = ReturnType<typeof parseCodexAuthJson>;

function codexSecretValues(parsed: ParsedCodexAuthJson) {
  return {
    CHATGPT_ACCESS_TOKEN: parsed.accessToken,
    CHATGPT_REFRESH_TOKEN: parsed.refreshToken,
    CHATGPT_ACCOUNT_ID: parsed.accountId,
    CHATGPT_ID_TOKEN: parsed.idToken,
  };
}

const importCodexEphemeral$ = command(
  async (
    { set },
    args: {
      readonly input: CodexImport;
      readonly parsed: ParsedCodexAuthJson;
      readonly invalidateExpiry: () => void;
    },
    signal: AbortSignal,
  ) => {
    const { input, parsed, invalidateExpiry } = args;
    const upserted = await set(
      upsertPersonalModelProviderAccount$,
      {
        orgId: input.orgId,
        userId: input.userId,
        type: "codex-oauth-token",
        mode: input.mode,
        authSession: input.authSession,
        featureSwitchContext: input.featureSwitchContext,
        authMethod: "auth_json",
        secretValues: codexSecretValues(parsed),
        metadata: {
          externalAccountId: parsed.accountId,
          accountEmail: extractCodexAccountEmailFromIdToken(parsed.idToken),
          tokenExpiresAt: parsed.tokenExpiresAt,
          workspaceName: parsed.workspaceName,
          planType: parsed.planType,
        },
      },
      signal,
    ).finally(invalidateExpiry);
    signal.throwIfAborted();
    if ("status" in upserted) {
      if (!input.authSession) {
        throw new Error(upserted.body.error.message);
      }
      return upserted;
    }
    const refreshed = await settle(
      set(
        refreshPersonalModelProviderSubscriptionUsage$,
        {
          orgId: input.orgId,
          userId: input.userId,
          accountId: upserted.provider.id,
          forceRefresh: false,
          featureSwitchContext: input.featureSwitchContext,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!refreshed.ok) {
      L.warn("failed to refresh codex subscription usage after bind", {
        error: refreshed.error,
        orgId: input.orgId,
        userId: input.userId,
        modelProviderAccountId: upserted.provider.id,
      });
    }
    const refreshedProvider = refreshed.ok
      ? refreshed.value.modelProviders[0]
      : undefined;
    return refreshedProvider
      ? { ...upserted, provider: refreshedProvider }
      : upserted;
  },
);

const importCodexDirect$ = command(
  async (
    { set },
    args: {
      readonly input: CodexImport;
      readonly parsed: ParsedCodexAuthJson;
      readonly invalidateExpiry: () => void;
    },
    signal: AbortSignal,
  ) => {
    const { input, parsed, invalidateExpiry } = args;
    const readResetCreditExpiry = prepareCodexResetCreditExpiryRead(
      { orgId: input.orgId, userId: input.userId },
      "connect",
    );
    const usageResult = await settle(
      fetchCodexUsageMetadata(
        {
          accessToken: parsed.accessToken,
          accountId: parsed.accountId,
          idToken: parsed.idToken,
          readResetCreditExpiry,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    const usageMetadata = usageResult.ok ? usageResult.value : null;
    const usageAuthRejected =
      !usageResult.ok &&
      isCodexUsageRequestError(usageResult.error) &&
      usageResult.error.status === 401;

    const upserted = await set(
      upsertPersonalModelProviderAccount$,
      {
        orgId: input.orgId,
        userId: input.userId,
        type: "codex-oauth-token",
        mode: input.mode,
        authSession: input.authSession,
        featureSwitchContext: input.featureSwitchContext,
        authMethod: "auth_json",
        secretValues: codexSecretValues(parsed),
        metadata: {
          externalAccountId: parsed.accountId,
          accountEmail:
            usageMetadata?.accountEmail ??
            extractCodexAccountEmailFromIdToken(parsed.idToken),
          tokenExpiresAt: usageAuthRejected ? null : parsed.tokenExpiresAt,
          workspaceName: usageMetadata?.workspaceName ?? parsed.workspaceName,
          planType: usageMetadata?.planType ?? parsed.planType,
          ...(usageMetadata
            ? {
                subscriptionResetPeriod: usageMetadata.subscriptionResetPeriod,
                subscriptionNextResetAt: usageMetadata.subscriptionNextResetAt,
              }
            : usageAuthRejected
              ? {
                  subscriptionUsageCache: {
                    usageRetryAfterMs: usageAuthRetryAfterMs(now()),
                  },
                }
              : {}),
        },
      },
      signal,
    ).finally(invalidateExpiry);
    signal.throwIfAborted();
    if ("status" in upserted && !input.authSession) {
      throw new Error(upserted.body.error.message);
    }
    return upserted;
  },
);

// Paste and device sign-in store the four derived secrets, never the raw auth.json.
export const importCodexAuthJson$ = command(
  async ({ set }, args: CodexImport, signal: AbortSignal) => {
    const logContext = { orgId: args.orgId, userId: args.userId };

    const pasteResult = await settle(
      (async () => {
        const parsed = parseCodexAuthJson(args.rawAuthJson);
        const invalidateExpiry = () => {
          invalidateCodexResetCreditExpiry(logContext, {
            accountId: parsed.accountId,
          });
        };
        invalidateExpiry();
        const commandToRun = isFeatureEnabled(
          FeatureSwitchKey.CodexEphemeralSubscriptionUsage,
          args.featureSwitchContext,
        )
          ? importCodexEphemeral$
          : importCodexDirect$;
        return await set(
          commandToRun,
          { input: args, parsed, invalidateExpiry },
          signal,
        );
      })(),
      signal,
    );

    if (pasteResult.ok) {
      return pasteResult.value;
    }

    const { error } = pasteResult;
    throwIfAbort(error);
    if (isCodexAuthJsonFreePlanError(error)) {
      L.debug("rejected personal codex auth_json paste: free plan", logContext);
      return createErrorResponse(
        "CODEX_FREE_PLAN_REJECTED",
        "ChatGPT free plan is not supported — upgrade to Plus or higher.",
      );
    }
    if (isCodexAuthJsonShapeError(error)) {
      L.warn("rejected personal codex auth_json paste: shape", {
        ...logContext,
        errorMessage: error.message,
      });
      return createErrorResponse(
        "CODEX_AUTH_JSON_SHAPE_INVALID",
        error.message,
      );
    }
    throw error;
  },
);
