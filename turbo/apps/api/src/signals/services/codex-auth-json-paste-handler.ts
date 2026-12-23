import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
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
import { logger } from "../../lib/log";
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

// Paste and device sign-in store the four derived secrets, never the raw auth.json.
export const importCodexAuthJson$ = command(
  async ({ set }, args: CodexImport, signal: AbortSignal) => {
    const logContext = { orgId: args.orgId, userId: args.userId };

    const pasteResult = await settle(
      (async () => {
        const parsed = parseCodexAuthJson(args.rawAuthJson);
        const upserted = await set(
          upsertPersonalModelProviderAccount$,
          {
            orgId: args.orgId,
            userId: args.userId,
            type: "codex-oauth-token",
            mode: args.mode,
            authSession: args.authSession,
            featureSwitchContext: args.featureSwitchContext,
            authMethod: "auth_json",
            secretValues: {
              CHATGPT_ACCESS_TOKEN: parsed.accessToken,
              CHATGPT_REFRESH_TOKEN: parsed.refreshToken,
              CHATGPT_ACCOUNT_ID: parsed.accountId,
              CHATGPT_ID_TOKEN: parsed.idToken,
            },
            metadata: {
              externalAccountId: parsed.accountId,
              accountEmail: extractCodexAccountEmailFromIdToken(parsed.idToken),
              tokenExpiresAt: parsed.tokenExpiresAt,
              workspaceName: parsed.workspaceName,
              planType: parsed.planType,
            },
          },
          signal,
        );
        signal.throwIfAborted();
        if ("status" in upserted && !args.authSession) {
          throw new Error(upserted.body.error.message);
        }
        return upserted;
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
