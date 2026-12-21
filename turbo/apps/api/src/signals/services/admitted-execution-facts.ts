import type { IntegrationHeartbeatConfig } from "@okouai/api-contracts/contracts/runners";
import type { PaidToolId } from "@okouai/api-contracts/contracts/paid-tools";
import type { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type {
  PermissionManifest,
  ResolvedModelProviderEnvironment,
} from "./agent-run-contracts";
import type { Environment } from "./run-environment";
import type { ConnectorServerFirewallMetadataCatalog } from "./connector-server-firewall-catalog.service";
import type { ResolvedPermissionGrant } from "./connector-network-policy-refresh.service";

/** Captured policy sources; actual artifact expiry is evaluated at publication. */
export interface ExecutionNetworkPolicyInputs {
  readonly catalog: ConnectorServerFirewallMetadataCatalog;
  readonly grants: readonly ResolvedPermissionGrant[];
}

/** Process-local admission facts; this receipt itself is never serialized. */
export interface AdmittedExecutionFacts {
  /** Same member observation as the admission Prompt; later edits affect later Runs. */
  readonly userTimezone: string | undefined;
  readonly continueSession: boolean;
  readonly featureFlags: {
    readonly [FeatureSwitchKey.ThreadNodes]: boolean;
    readonly [FeatureSwitchKey.SessionOutputRpc]: boolean;
    readonly [FeatureSwitchKey.SessionRestore]: boolean;
    readonly [FeatureSwitchKey.ArtifactThreePointTiming]: boolean;
    // Runner protocol field controlled by the chatRunActivity switch.
    readonly agentLiveProgress: boolean;
    readonly [FeatureSwitchKey.ForYouInnerVoice]: boolean;
    readonly [FeatureSwitchKey.OnDemandConnectorSkills]: boolean;
  };
  readonly nodeAccess: boolean;
  readonly okouToken: string;
  readonly workspaceMcpOnly?: boolean;
  readonly limitsPresentationSlides?: boolean;
  readonly disabledPaidTools: readonly PaidToolId[];
  readonly realAgentInPreview: boolean | undefined;
  readonly apiStartTime: number | undefined;
  /** First accepted non-secret Connector environment, before source precedence. */
  readonly connectorEnvironment: Environment;
  readonly integration: string | undefined;
  readonly runContext?: string;
  readonly captureNetworkBodies: boolean;
  readonly debugRun: boolean;
  readonly integrationHeartbeat: IntegrationHeartbeatConfig | null;
  /** First accepted source and compiled environment, including its Pi configuration. */
  readonly modelProvider: ResolvedModelProviderEnvironment;
  /** Pure policy for the same accepted provider. */
  readonly modelProviderPermissions: PermissionManifest | undefined;
}
