import { runDataRouterRequestContract } from "../contracts/data-router";
import { integrationsHeartbeatContract } from "../contracts/integrations-heartbeat";
import { runnerRealtimeTokenContract } from "../contracts/realtime";
import { runnersRunStartupContract } from "../contracts/runner-startup";
import { runnerHomeBackupsContract } from "../contracts/runner-home-backups";
import {
  runnersBuiltinFirewallCatalogContract,
  runnersConnectorRuntimeSyncContract,
  runnersHeartbeatContract,
} from "../contracts/runners";
import {
  runWebhookContract,
  webhookMemoryArchiveContract,
  webhookSubscriptionUsageContract,
} from "../contracts/webhooks";
import { iosRouteBindings } from "./ios-routes";
import { androidRouteBindings } from "./android-routes";
import { swiftRouteBindings } from "../swift-bindings/routes";

export interface RuntimeApiRouteLike {
  readonly method?: unknown;
  readonly path?: unknown;
  readonly summary?: unknown;
  readonly headers?: unknown;
  readonly query?: unknown;
  readonly pathParams?: unknown;
  readonly body?: unknown;
  readonly contentType?: unknown;
  readonly responses?: unknown;
}

export const runtimeApiRouteOwners = [
  "runner",
  "guest-agent",
  "mitm-addon",
  "desktop",
  "ios",
  "android",
] as const;

export type RuntimeApiRouteOwner = (typeof runtimeApiRouteOwners)[number];

export interface RuntimeApiRouteBinding {
  readonly id: string;
  readonly owner: RuntimeApiRouteOwner;
  readonly route: RuntimeApiRouteLike;
}

const runtimeServiceRouteBindings = [
  {
    id: "runners.homeBackups.access",
    owner: "runner",
    route: runnerHomeBackupsContract.access,
  },
  {
    id: "runners.runs.startup",
    owner: "runner",
    route: runnersRunStartupContract.setStartup,
  },
  {
    id: "runners.heartbeat",
    owner: "runner",
    route: runnersHeartbeatContract.heartbeat,
  },
  {
    id: "runners.realtime.token",
    owner: "runner",
    route: runnerRealtimeTokenContract.create,
  },
  {
    id: "runners.builtinFirewalls.get",
    owner: "runner",
    route: runnersBuiltinFirewallCatalogContract.get,
  },
  {
    id: "runners.connectorRuntime.sync",
    owner: "runner",
    route: runnersConnectorRuntimeSyncContract.sync,
  },
  {
    id: "webhooks.run.events",
    owner: "guest-agent",
    route: runWebhookContract.events,
  },
  {
    id: "webhooks.run.complete",
    owner: "guest-agent",
    route: runWebhookContract.complete,
  },
  {
    id: "webhooks.run.finalActivity",
    owner: "guest-agent",
    route: runWebhookContract.finalActivity,
  },
  {
    id: "webhooks.run.heartbeat",
    owner: "guest-agent",
    route: runWebhookContract.heartbeat,
  },
  {
    id: "integrations.heartbeat",
    owner: "guest-agent",
    route: integrationsHeartbeatContract.send,
  },
  {
    id: "webhooks.run.sessionOutput",
    owner: "guest-agent",
    route: runWebhookContract.sessionOutput,
  },
  {
    id: "webhooks.run.telemetry",
    owner: "guest-agent",
    route: runWebhookContract.telemetry,
  },
  {
    id: "webhooks.run.storages.prepare",
    owner: "guest-agent",
    route: runWebhookContract.storagePrepare,
  },
  {
    id: "webhooks.run.storages.commit",
    owner: "guest-agent",
    route: runWebhookContract.storageCommit,
  },
  {
    id: "webhooks.run.storages.memoryArchive",
    owner: "runner",
    route: webhookMemoryArchiveContract.read,
  },
  {
    id: "webhooks.run.firewall.auth",
    owner: "mitm-addon",
    route: runWebhookContract.firewallAuth,
  },
  {
    id: "webhooks.run.usageEvent",
    owner: "mitm-addon",
    route: runWebhookContract.usageEvent,
  },
  {
    id: "webhooks.run.dataRequest",
    owner: "mitm-addon",
    route: runDataRouterRequestContract.register,
  },
  {
    id: "webhooks.subscriptionUsage",
    owner: "mitm-addon",
    route: webhookSubscriptionUsageContract.publish,
  },
] as const satisfies readonly RuntimeApiRouteBinding[];

/**
 * Desktop-consumed routes, derived from the Swift binding list so that list
 * stays the single source of truth. Breaking changes on these routes are
 * gated by `cli.ts lint --block-owner desktop`; see
 * docs/deployment-compatibility.md#desktop-contract-gate.
 */
const desktopRouteBindings: readonly RuntimeApiRouteBinding[] =
  swiftRouteBindings.map(({ swiftName, route }) => {
    return { id: `desktop.${swiftName}`, owner: "desktop", route };
  });

export const runtimeApiRouteBindings: readonly RuntimeApiRouteBinding[] = [
  ...androidRouteBindings,
  ...runtimeServiceRouteBindings,
  ...desktopRouteBindings,
  ...iosRouteBindings,
];
