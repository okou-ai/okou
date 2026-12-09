import { integrationsHeartbeatContract } from "../contracts/integrations-heartbeat";
import { runnerRealtimeTokenContract } from "../contracts/realtime";
import { runnerBrowserContract } from "../contracts/runner-browser";
import { runnerSshContract } from "../contracts/runner-ssh";
import { runnerRemoteAuditContract } from "../contracts/runner-remote-audit";
import { runnerVncContract } from "../contracts/runner-vnc";
import { runnersRunStartupContract } from "../contracts/runner-startup";
import {
  runnersCancellationContract,
  runnersConnectorRuntimeSyncContract,
  runnersBuiltinFirewallCatalogContract,
  runnersHeartbeatContract,
  runnersSteerContract,
} from "../contracts/runners";
import {
  runWebhookContract,
  webhookMemoryArchiveContract,
} from "../contracts/webhooks";

export interface RouteLike {
  readonly method?: unknown;
  readonly path?: unknown;
  readonly summary?: unknown;
}

export interface RustRouteBinding {
  readonly route: RouteLike;
  readonly rustModulePath: readonly string[];
  readonly rustConstName: string;
}

export const rustRouteBindings = [
  {
    route: runnerRemoteAuditContract.record,
    rustModulePath: ["runners", "runs", "by_run_id", "remote_audit"],
    rustConstName: "RECORD",
  },
  {
    route: runnersRunStartupContract.setStartup,
    rustModulePath: ["runners", "runs", "by_run_id", "startup"],
    rustConstName: "SET_STARTUP",
  },
  ...(["use", "create", "restart"] as const).map((action) => {
    return {
      route: runnerBrowserContract[action],
      rustModulePath: [
        "runners",
        "runs",
        "by_run_id",
        "browser",
        action === "use" ? "use_browser" : action,
      ],
      rustConstName: action.toUpperCase(),
    };
  }),
  ...(["resolve", "check"] as const).map((action) => {
    return {
      route: runnerVncContract[action],
      rustModulePath: ["runners", "runs", "by_run_id", "vnc", action],
      rustConstName: action.toUpperCase(),
    };
  }),
  {
    route: runnerVncContract.observe,
    rustModulePath: ["runners", "runs", "by_run_id", "vnc", "observations"],
    rustConstName: "OBSERVE",
  },
  {
    route: runnersCancellationContract.get,
    rustModulePath: ["runners", "runs", "by_run_id", "cancellation"],
    rustConstName: "GET",
  },
  {
    route: runnerSshContract.observe,
    rustModulePath: ["runners", "runs", "by_run_id", "ssh", "observations"],
    rustConstName: "OBSERVE",
  },
  {
    route: runnerSshContract.resolve,
    rustModulePath: ["runners", "runs", "by_run_id", "ssh", "resolve"],
    rustConstName: "RESOLVE",
  },
  {
    route: runnerSshContract.pin,
    rustModulePath: ["runners", "runs", "by_run_id", "ssh", "pin"],
    rustConstName: "PIN",
  },
  {
    route: runnerSshContract.check,
    rustModulePath: ["runners", "runs", "by_run_id", "ssh", "check"],
    rustConstName: "CHECK",
  },
  {
    route: runnersSteerContract.next,
    rustModulePath: [
      "runners",
      "runs",
      "by_run_id",
      "steerable_inputs",
      "next",
    ],
    rustConstName: "NEXT",
  },
  {
    route: runnersSteerContract.steered,
    rustModulePath: [
      "runners",
      "runs",
      "by_run_id",
      "steerable_inputs",
      "by_event_id",
      "steered",
    ],
    rustConstName: "STEERED",
  },
  {
    route: runnersConnectorRuntimeSyncContract.sync,
    rustModulePath: [
      "runners",
      "runs",
      "by_run_id",
      "connector_runtime",
      "sync",
    ],
    rustConstName: "SYNC",
  },
  {
    route: runnersBuiltinFirewallCatalogContract.get,
    rustModulePath: ["runners", "builtin_firewalls"],
    rustConstName: "GET",
  },
  {
    route: runnersHeartbeatContract.heartbeat,
    rustModulePath: ["runners", "heartbeat"],
    rustConstName: "HEARTBEAT",
  },
  {
    route: runnerRealtimeTokenContract.create,
    rustModulePath: ["runners", "realtime", "token"],
    rustConstName: "CREATE",
  },
  {
    route: runWebhookContract.events,
    rustModulePath: ["webhooks", "run", "events"],
    rustConstName: "SEND",
  },
  {
    route: runWebhookContract.sessionOutput,
    rustModulePath: ["webhooks", "run", "session_output"],
    rustConstName: "SEND",
  },
  {
    route: runWebhookContract.complete,
    rustModulePath: ["webhooks", "run", "complete"],
    rustConstName: "COMPLETE",
  },
  {
    route: runWebhookContract.heartbeat,
    rustModulePath: ["webhooks", "run", "heartbeat"],
    rustConstName: "SEND",
  },
  {
    route: runWebhookContract.telemetry,
    rustModulePath: ["webhooks", "run", "telemetry"],
    rustConstName: "SEND",
  },
  {
    route: runWebhookContract.storagePrepare,
    rustModulePath: ["webhooks", "run", "storages", "prepare"],
    rustConstName: "PREPARE",
  },
  {
    route: runWebhookContract.storageCommit,
    rustModulePath: ["webhooks", "run", "storages", "commit"],
    rustConstName: "COMMIT",
  },
  {
    route: webhookMemoryArchiveContract.read,
    rustModulePath: ["webhooks", "run", "storages", "memory_archive"],
    rustConstName: "READ",
  },
  {
    route: integrationsHeartbeatContract.send,
    rustModulePath: ["integrations", "by_type", "heartbeat"],
    rustConstName: "SEND",
  },
] as const satisfies readonly RustRouteBinding[];
