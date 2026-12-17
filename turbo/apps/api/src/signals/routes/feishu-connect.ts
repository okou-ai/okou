import { env } from "../../lib/env";
import { feishuRequestPlatform$ as feishuPlatform$ } from "../context/feishu-platform";
import { FEISHU_PLATFORMS } from "@okouai/core/feishu-platform";
import { command, computed, type Command, type Computed } from "ccstate";
import { eq } from "drizzle-orm";
import {
  feishuConnectContract,
  larkConnectContract,
} from "@okouai/api-contracts/contracts/feishu-connect";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { BRAND_PRESENTATION } from "@okouai/core/brand-presentation";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";

import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { db$ } from "../external/db";
import { InvalidFeishuCredentialsError } from "../external/feishu-client";
import type { RouteEntry } from "../route-entry";
import { userFeatureSwitchContext } from "../services/feature-switches.service";
import { settle } from "../utils";
import {
  configureFeishuInstallation$,
  type ConfigureFeishuResult,
} from "../services/feishu-installation-configuration.service";
import {
  disconnectFeishuConnection$,
  feishuConnectStatus,
  removeFeishuInstallation$,
  updateFeishuInstallationAgent$,
} from "../services/feishu-connect.service";

const feishuPlatformName$ = computed((get) => {
  return FEISHU_PLATFORMS[get(feishuPlatform$)].name;
});

const feishuIntegrationEnabled$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const context = await get(userFeatureSwitchContext(auth.orgId, auth.userId));
  return isFeatureEnabled(
    FEISHU_PLATFORMS[get(feishuPlatform$)].featureSwitch,
    context,
  );
});

function appIdInUse(platformName: string) {
  return conflict(
    `This ${platformName} App ID is already registered in ${BRAND_PRESENTATION.brandName}`,
  );
}

type ComputedValue<T> = T extends Computed<infer Value> ? Value : never;

interface FeishuRouteContext {
  readonly auth: ComputedValue<typeof organizationAuthContext$>;
  readonly platform: ComputedValue<typeof feishuPlatform$>;
  readonly platformName: string;
  readonly isAdmin: boolean;
}

function feishuGuardedCommand<Result>(
  options: { readonly requireAdmin?: boolean },
  run$: Command<Promise<Result>, [FeishuRouteContext, AbortSignal]>,
) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const platform = get(feishuPlatform$);
    const platformName = get(feishuPlatformName$);
    if (!(await get(feishuIntegrationEnabled$))) {
      return {
        status: 403 as const,
        body: {
          error: {
            message: `${platformName} integration is not enabled`,
            code: "FORBIDDEN" as const,
          },
        },
      };
    }
    signal.throwIfAborted();
    const auth = get(organizationAuthContext$);
    const isAdmin = auth.orgRole === "admin";
    if (options.requireAdmin && !isAdmin) {
      return {
        status: 403 as const,
        body: {
          error: {
            message: `Only organization admins can manage ${platformName} bots`,
            code: "FORBIDDEN" as const,
          },
        },
      };
    }
    return await set(run$, { auth, platform, platformName, isAdmin }, signal);
  });
}

const loadConnectStatus$ = command(
  ({ get }, feishu: FeishuRouteContext, preferredInstallationId?: string) => {
    return get(
      feishuConnectStatus({
        orgId: feishu.auth.orgId,
        platform: feishu.platform,
        userId: feishu.auth.userId,
        isAdmin: feishu.isAdmin,
        ...(preferredInstallationId !== undefined
          ? { preferredInstallationId }
          : {}),
      }),
    );
  },
);

const getStatus$ = feishuGuardedCommand(
  {},
  command(async ({ set }, feishu: FeishuRouteContext, signal: AbortSignal) => {
    const body = await set(loadConnectStatus$, feishu);
    signal.throwIfAborted();
    return { status: 200 as const, body };
  }),
);

const checkAppId$ = feishuGuardedCommand(
  { requireAdmin: true },
  command(async ({ get }, feishu: FeishuRouteContext, signal: AbortSignal) => {
    const query = get(queryOf(feishuConnectContract.checkAppId));
    const [installation] = await get(db$)
      .select({ id: feishuOrgInstallations.id })
      .from(feishuOrgInstallations)
      .where(eq(feishuOrgInstallations.appId, query.appId))
      .limit(1);
    signal.throwIfAborted();
    return installation || query.appId === env("LARK_OFFICIAL_APP_ID")
      ? appIdInUse(feishu.platformName)
      : { status: 200 as const, body: { available: true as const } };
  }),
);

const setup$ = feishuGuardedCommand(
  { requireAdmin: true },
  command(
    async ({ get, set }, feishu: FeishuRouteContext, signal: AbortSignal) => {
      const bodyResult = await get(bodyResultOf(feishuConnectContract.setup));
      signal.throwIfAborted();
      if (!bodyResult.ok) {
        return bodyResult.response;
      }
      const configured = await settle(
        set(
          configureFeishuInstallation$,
          {
            orgId: feishu.auth.orgId,
            platform: feishu.platform,
            userId: feishu.auth.userId,
            ...bodyResult.data,
          },
          signal,
        ),
        signal,
      );
      signal.throwIfAborted();
      if (!configured.ok) {
        if (configured.error instanceof InvalidFeishuCredentialsError) {
          return badRequestMessage(
            `Invalid App ID or App Secret. Check the credentials in ${feishu.platformName} and try again.`,
          );
        }
        throw configured.error;
      }
      const result: ConfigureFeishuResult = configured.value;
      if (result.kind === "installation_not_found") {
        return notFound(`${feishu.platformName} integration not found`);
      }
      if (result.kind === "app_identity_mismatch") {
        return conflict(
          `A configured ${feishu.platformName} installation cannot be changed to a different App ID. Add a separate installation instead.`,
        );
      }
      if (result.kind === "app_in_use") {
        return appIdInUse(feishu.platformName);
      }
      if (result.kind === "installation_exists") {
        return conflict(
          `This workspace already has a ${feishu.platformName} bot`,
        );
      }
      const status = await set(
        loadConnectStatus$,
        feishu,
        result.installationId,
      );
      signal.throwIfAborted();
      return { status: 200 as const, body: status };
    },
  ),
);

function removeInstallationHandler(usePathParam: boolean) {
  return feishuGuardedCommand(
    { requireAdmin: true },
    command(
      async ({ get, set }, feishu: FeishuRouteContext, signal: AbortSignal) => {
        const installationId = usePathParam
          ? get(pathParamsOf(feishuConnectContract.removeInstallation))
              .installationId
          : (await set(loadConnectStatus$, feishu)).installationId;
        signal.throwIfAborted();
        if (!installationId) {
          return notFound(`${feishu.platformName} integration not found`);
        }
        const removed = await set(
          removeFeishuInstallation$,
          {
            orgId: feishu.auth.orgId,
            platform: feishu.platform,
            installationId,
          },
          signal,
        );
        signal.throwIfAborted();
        return removed
          ? { status: 200 as const, body: { success: true as const } }
          : notFound(`${feishu.platformName} integration not found`);
      },
    ),
  );
}

const remove$ = removeInstallationHandler(false);
const removeInstallation$ = removeInstallationHandler(true);

const updateInstallation$ = feishuGuardedCommand(
  { requireAdmin: true },
  command(
    async ({ get, set }, feishu: FeishuRouteContext, signal: AbortSignal) => {
      const params = get(
        pathParamsOf(feishuConnectContract.updateInstallation),
      );
      const bodyResult = await get(
        bodyResultOf(feishuConnectContract.updateInstallation),
      );
      signal.throwIfAborted();
      if (!bodyResult.ok) {
        return bodyResult.response;
      }
      const updated = await set(
        updateFeishuInstallationAgent$,
        {
          orgId: feishu.auth.orgId,
          platform: feishu.platform,
          userId: feishu.auth.userId,
          installationId: params.installationId,
          setupCompleted: bodyResult.data.setupCompleted,
        },
        signal,
      );
      if (updated.kind === "installation_not_found") {
        return notFound(`${feishu.platformName} integration not found`);
      }
      if (updated.kind === "bot_identity_mismatch") {
        return conflict(
          `The ${feishu.platformName} app now resolves to a different bot identity. Restore the original app credentials or configure a separate installation.`,
        );
      }
      const status = await set(
        loadConnectStatus$,
        feishu,
        params.installationId,
      );
      signal.throwIfAborted();
      const installation = status.installations?.find((item) => {
        return item.id === params.installationId;
      });
      return installation
        ? { status: 200 as const, body: installation }
        : notFound(`${feishu.platformName} integration not found`);
    },
  ),
);

function disconnectInstallationHandler(usePathParam: boolean) {
  return feishuGuardedCommand(
    {},
    command(
      async ({ get, set }, feishu: FeishuRouteContext, signal: AbortSignal) => {
        const installationId = usePathParam
          ? get(pathParamsOf(feishuConnectContract.disconnectInstallation))
              .installationId
          : (await set(loadConnectStatus$, feishu)).installationId;
        signal.throwIfAborted();
        if (!installationId) {
          return notFound(`${feishu.platformName} connection not found`);
        }
        const disconnected = await set(
          disconnectFeishuConnection$,
          {
            orgId: feishu.auth.orgId,
            platform: feishu.platform,
            userId: feishu.auth.userId,
            installationId,
          },
          signal,
        );
        signal.throwIfAborted();
        return disconnected
          ? { status: 200 as const, body: { success: true as const } }
          : notFound(`${feishu.platformName} connection not found`);
      },
    ),
  );
}

const disconnect$ = disconnectInstallationHandler(false);
const disconnectInstallation$ = disconnectInstallationHandler(true);

const auth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

function connectRoutes(
  contract: typeof feishuConnectContract | typeof larkConnectContract,
): readonly RouteEntry[] {
  return [
    {
      route: contract.getStatus,
      handler: authRoute(auth, getStatus$),
    },
    {
      route: contract.checkAppId,
      handler: authRoute(auth, checkAppId$),
    },
    {
      route: contract.setup,
      handler: authRoute(auth, setup$),
    },
    {
      route: contract.updateInstallation,
      handler: authRoute(auth, updateInstallation$),
    },
    {
      route: contract.removeInstallation,
      handler: authRoute(auth, removeInstallation$),
    },
    {
      route: contract.disconnectInstallation,
      handler: authRoute(auth, disconnectInstallation$),
    },
    {
      route: contract.remove,
      handler: authRoute(auth, remove$),
    },
    {
      route: contract.disconnect,
      handler: authRoute(auth, disconnect$),
    },
  ];
}
export const feishuConnectRoutes: readonly RouteEntry[] = [
  ...connectRoutes(feishuConnectContract),
  ...connectRoutes(larkConnectContract),
];
