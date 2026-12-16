import type { WorkspaceSkill } from "@okouai/api-contracts/validators/workspaces";

export type ComputerUseSupportedCapabilities = string[];
export type ComputerUseHostPersonalSkills = WorkspaceSkill[];

export interface ComputerUseIrohLocalBridge {
  readonly wtPort: number;
  readonly wsPort: number;
  readonly wtCertSha256: string;
  readonly wtCertExp: number;
  readonly bridgeSig: string;
}

export interface ComputerUseIrohTransport {
  readonly endpointId: string;
  readonly relayUrls: readonly string[];
  readonly directAddrs: readonly string[];
  readonly localBridge?: ComputerUseIrohLocalBridge | null;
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
