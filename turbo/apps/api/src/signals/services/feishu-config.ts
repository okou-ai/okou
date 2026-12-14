import {
  featureSwitchContextFromRows,
  userFeatureSwitchRowCondition,
  type UserFeatureSwitchOverrideRow,
} from "./feature-switch-scope";
import { userFeatureSwitches } from "@okouai/db/schema/user-feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";

import {
  FEISHU_PLATFORMS,
  type FeishuPlatform,
} from "@okouai/core/feishu-platform";
import { command } from "ccstate";
import { eq } from "drizzle-orm";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";

import { apiBackendUrl } from "../../lib/api-backend-url";
import { env } from "../../lib/env";
import { db$, writeDb$ } from "../external/db";
import { decryptPersistentSecretValue } from "./crypto.utils";

export interface FeishuInstallationConfig {
  readonly id: string;
  readonly orgId: string;
  readonly ownerUserId: string | null;
  readonly appId: string;
  readonly installationType: "custom" | "official";
  readonly setupCompletedAt: Date | null;
  readonly platform: FeishuPlatform;
  readonly botOpenId: string | null;
  readonly tenantKey: string | null;
  readonly encryptedAppSecret: string;
  readonly appSecret: string;
  readonly verificationToken: string;
  readonly encryptKey: string;
  readonly callbackVerified: boolean;
}

type FeishuInstallationConfigRow = Pick<
  typeof feishuOrgInstallations.$inferSelect,
  | "id"
  | "orgId"
  | "ownerUserId"
  | "appId"
  | "installationType"
  | "setupCompletedAt"
  | "platform"
  | "botOpenId"
  | "feishuTenantKey"
  | "encryptedAppSecret"
  | "encryptedVerificationToken"
  | "encryptedEncryptKey"
  | "callbackVerifiedAt"
>;

function feishuInstallationConfigReadPlan(installationId: string) {
  return {
    columns: {
      id: feishuOrgInstallations.id,
      orgId: feishuOrgInstallations.orgId,
      ownerUserId: feishuOrgInstallations.ownerUserId,
      appId: feishuOrgInstallations.appId,
      installationType: feishuOrgInstallations.installationType,
      setupCompletedAt: feishuOrgInstallations.setupCompletedAt,
      removedAt: feishuOrgInstallations.removedAt,
      platform: feishuOrgInstallations.platform,
      botOpenId: feishuOrgInstallations.botOpenId,
      feishuTenantKey: feishuOrgInstallations.feishuTenantKey,
      encryptedAppSecret: feishuOrgInstallations.encryptedAppSecret,
      encryptedVerificationToken:
        feishuOrgInstallations.encryptedVerificationToken,
      encryptedEncryptKey: feishuOrgInstallations.encryptedEncryptKey,
      callbackVerifiedAt: feishuOrgInstallations.callbackVerifiedAt,
    },
    condition: eq(feishuOrgInstallations.id, installationId),
  };
}

export function feishuInstallationConfigFromSecrets(
  installation: FeishuInstallationConfigRow,
  secrets: readonly [string, string, string],
): FeishuInstallationConfig {
  const [appSecret, verificationToken, encryptKey] = secrets;
  return {
    id: installation.id,
    orgId: installation.orgId,
    ownerUserId: installation.ownerUserId,
    appId: installation.appId,
    installationType: installation.installationType,
    setupCompletedAt: installation.setupCompletedAt,
    platform: installation.platform,
    botOpenId: installation.botOpenId,
    tenantKey: installation.feishuTenantKey,
    encryptedAppSecret: installation.encryptedAppSecret,
    appSecret,
    verificationToken,
    encryptKey,
    callbackVerified: Boolean(installation.callbackVerifiedAt),
  };
}

/**
 * The event subscription URL an operator registers in their own Feishu Open
 * Platform app. The configured callback origin determines the hostname;
 * the path and installation ID remain provider-compatible.
 */
export function feishuCallbackUrl(installationId: string): string {
  return new URL(
    `/api/webhooks/feishu/events/${encodeURIComponent(installationId)}`,
    env("FEISHU_CALLBACK_BASE_URL"),
  ).toString();
}

/**
 * The redirect URI for the OAuth branch that does not hand off to the frontend,
 * reached only when `callbackTarget` is absent. The Feishu console holds
 * `feishuOAuthAppCallbackUrl()` instead, so nothing outside this service pins
 * this path. It uses the neutral path declared by its contract.
 */
export function feishuOAuthCallbackUrl(): string {
  return new URL(
    "/api/integrations/feishu/oauth/callback",
    env("FEISHU_CALLBACK_BASE_URL"),
  ).toString();
}

export function feishuOAuthAppCallbackUrl(
  platform: FeishuPlatform = "feishu",
): string {
  return new URL(
    FEISHU_PLATFORMS[platform].callbackPath,
    env("APP_URL"),
  ).toString();
}

/**
 * App callback URI used by the legacy signed-state completion path.
 * The signed state format remains compatible with historical states.
 */
export function legacyFeishuOAuthAppCallbackUrl(): string {
  return new URL("/connectors/feishu/callback", env("APP_URL")).toString();
}

export function feishuOAuthConnectUrl(state: string): string {
  const url = new URL("/api/feishu/oauth/connect", apiBackendUrl());
  url.searchParams.set("state", state);
  return url.toString();
}

export function feishuBotOpenUrl(
  appId: string,
  platform: FeishuPlatform = "feishu",
): string {
  const url = new URL(
    "/client/bot/open",
    FEISHU_PLATFORMS[platform].appLinkOrigin,
  );
  url.searchParams.set("appId", appId);
  return url.toString();
}

export function buildFeishuChatOpenUrl(
  chatId: string,
  platform: FeishuPlatform = "feishu",
): string {
  const url = new URL(
    "/client/chat/open",
    FEISHU_PLATFORMS[platform].appLinkOrigin,
  );
  url.searchParams.set("openChatId", chatId);
  return url.toString();
}

export function feishuInstallationAvailabilityReadPlan(installation: {
  readonly platform: FeishuPlatform;
  readonly orgId: string;
  readonly ownerUserId: string | null;
  readonly installationType: "custom" | "official";
  readonly setupCompletedAt: Date | null;
  readonly removedAt: Date | null;
}) {
  if (installation.removedAt) {
    return { kind: "resolved", enabled: false } as const;
  }
  if (
    installation.installationType === "official" &&
    !installation.setupCompletedAt
  ) {
    return { kind: "resolved", enabled: false } as const;
  }
  if (
    installation.platform === "feishu" &&
    installation.installationType !== "official"
  ) {
    return { kind: "resolved", enabled: true } as const;
  }
  if (!installation.ownerUserId) {
    return { kind: "resolved", enabled: false } as const;
  }
  return {
    kind: "read",
    scope: {
      orgId: installation.orgId,
      userId: installation.ownerUserId,
      installationType: installation.installationType,
    },
    columns: {
      userId: userFeatureSwitches.userId,
      switches: userFeatureSwitches.switches,
    },
    condition: userFeatureSwitchRowCondition(
      installation.orgId,
      installation.ownerUserId,
    ),
  } as const;
}

export function feishuInstallationEnabledFromRows(
  scope: {
    readonly orgId: string;
    readonly userId: string;
    readonly installationType?: "custom" | "official";
  },
  rows: readonly UserFeatureSwitchOverrideRow[],
): boolean {
  return isFeishuInstallationFeatureEnabled(
    scope.installationType,
    featureSwitchContextFromRows(scope.orgId, scope.userId, rows),
  );
}

export function isFeishuInstallationFeatureEnabled(
  installationType: "custom" | "official" | undefined,
  context: FeatureSwitchContext,
): boolean {
  return isFeatureEnabled(
    installationType === "official"
      ? FeatureSwitchKey.LarkOfficialBot
      : FEISHU_PLATFORMS.lark.featureSwitch,
    context,
  );
}

export const isFeishuInstallationEnabled$ = command(
  async (
    { get, set },
    installation: Parameters<typeof feishuInstallationAvailabilityReadPlan>[0],
    signal?: AbortSignal,
    options?: { readonly useWriteDb?: boolean },
  ): Promise<boolean> => {
    const plan = feishuInstallationAvailabilityReadPlan(installation);
    if (plan.kind === "resolved") {
      return plan.enabled;
    }
    const db = options?.useWriteDb ? set(writeDb$) : get(db$);
    const rows = await db
      .select(plan.columns)
      .from(userFeatureSwitches)
      .where(plan.condition);
    signal?.throwIfAborted();
    return feishuInstallationEnabledFromRows(plan.scope, rows);
  },
);

export const loadFeishuInstallationConfig$ = command(
  async (
    { get, set },
    installationId: string,
    signal?: AbortSignal,
    options?: { readonly useWriteDb?: boolean },
  ): Promise<FeishuInstallationConfig | null> => {
    const db = options?.useWriteDb ? set(writeDb$) : get(db$);
    const plan = feishuInstallationConfigReadPlan(installationId);
    const [installation] = await db
      .select(plan.columns)
      .from(feishuOrgInstallations)
      .where(plan.condition)
      .limit(1);
    signal?.throwIfAborted();
    if (
      !installation ||
      !(await set(isFeishuInstallationEnabled$, installation, signal, options))
    ) {
      return null;
    }
    const context = { orgId: installation.orgId };
    const secrets = await Promise.all([
      decryptPersistentSecretValue(installation.encryptedAppSecret, context),
      decryptPersistentSecretValue(
        installation.encryptedVerificationToken,
        context,
      ),
      decryptPersistentSecretValue(installation.encryptedEncryptKey, context),
    ]);
    signal?.throwIfAborted();
    return feishuInstallationConfigFromSecrets(installation, secrets);
  },
);
