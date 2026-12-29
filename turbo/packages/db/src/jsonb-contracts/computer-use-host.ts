import type { WorkspaceSkill } from "@okouai/api-contracts/validators/workspaces";

export type ComputerUseSupportedCapabilities = string[];
export type ComputerUseHostPersonalSkills = WorkspaceSkill[];

export interface ComputerUseIrohTransport {
  readonly endpointId: string;
  readonly endpointRegistration?: boolean;
  readonly relayUrls: readonly string[];
  readonly directAddrs: readonly string[];
}

export interface ComputerUsePermissions {
  readonly accessibility: boolean;
  readonly screenRecording: boolean;
  readonly automation?: {
    readonly chrome: {
      readonly status:
        "unknown" | "granted" | "denied" | "not_installed" | "not_running";
      readonly updatedAt: string | null;
      readonly reason: string | null;
    };
    readonly safari: {
      readonly status:
        "unknown" | "granted" | "denied" | "not_installed" | "not_running";
      readonly updatedAt: string | null;
      readonly reason: string | null;
    };
  };
}
