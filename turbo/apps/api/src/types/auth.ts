import type { Capability } from "@okouai/api-contracts/contracts/capabilities";
import type { WorkflowImportSource } from "@okouai/api-contracts/contracts/workflows";

export type ApiOrgRole = "admin" | "member";

type SessionAuthContext =
  | {
      readonly tokenType: "session";
      readonly userId: string;
      readonly sessionId?: string;
      readonly orgId: string;
      readonly orgRole: ApiOrgRole;
    }
  | {
      readonly tokenType: "session";
      readonly userId: string;
      readonly sessionId?: string;
      readonly orgId?: undefined;
      readonly orgRole?: undefined;
    };

type PatAuthContext =
  | {
      readonly tokenType: "pat";
      readonly userId: string;
      readonly orgId: string;
      readonly orgRole: ApiOrgRole;
    }
  | {
      readonly tokenType: "pat";
      readonly userId: string;
      readonly orgId?: undefined;
      readonly orgRole?: undefined;
    };

interface SandboxAuthContext {
  readonly tokenType: "sandbox";
  readonly userId: string;
  readonly orgId: string;
  readonly orgRole?: undefined;
  readonly runId: string;
}

export type AgentAuthContext =
  | {
      readonly tokenType: "agent";
      readonly userId: string;
      readonly orgId: string;
      readonly orgRole?: ApiOrgRole;
      readonly runId: string;
      readonly capabilities: readonly Capability[];
      readonly phoneUseDeviceId?: string;
      readonly phoneUseGrantId?: string;
      readonly computerUseHostId?: string;
      readonly customConnectorSourceIds?: Readonly<Record<string, string>>;
      readonly builtinConnectorSourceIds?: Readonly<Record<string, string>>;
    }
  | {
      readonly tokenType: "agent";
      readonly userId: string;
      readonly runId: string;
      readonly orgId?: undefined;
      readonly orgRole?: undefined;
      readonly capabilities?: undefined;
    };

export type AuthContext =
  | {
      readonly tokenType: "oauth";
      readonly expiresAt: number;
      readonly scopes: readonly string[];
      readonly clientId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly orgRole: ApiOrgRole;
    }
  | SessionAuthContext
  | PatAuthContext
  | SandboxAuthContext
  | AgentAuthContext;

export type AuthTokenType = AuthContext["tokenType"];

export interface CliTokenRecord {
  readonly userId: string;
  readonly orgId: string;
}

interface RunIdentity {
  readonly userId: string;
  readonly runId: string;
  readonly orgId: string;
}

export interface SandboxAuth extends RunIdentity {
  readonly scope: "sandbox";
  /** Present on Release 1+ sandbox JWTs; undefined on legacy JWTs issued before Release 1. */
  readonly threadId?: string | null;
  /** Present on Release 1+ sandbox JWTs; undefined on legacy JWTs issued before Release 1. */
  readonly modelBillable?: boolean;
  /** Present on Release 1+ sandbox JWTs; undefined on legacy JWTs issued before Release 1. */
  readonly modelUsageProvider?: string | null;
}

export interface FirewallAuth extends RunIdentity {
  readonly scope: "firewall";
}

export interface AgentAuth {
  readonly userId: string;
  readonly runId: string;
  readonly orgId: string;
  readonly capabilities: readonly Capability[];
  readonly phoneUseDeviceId?: string;
  readonly phoneUseGrantId?: string;
  readonly computerUseHostId?: string;
  readonly cloudBrowserEnabled?: true;
  readonly customConnectorSourceIds?: Readonly<Record<string, string>>;
  readonly builtinConnectorSourceIds?: Readonly<Record<string, string>>;
}

export interface CliAuth {
  readonly userId: string;
  readonly orgId: string;
  readonly tokenId: string;
}

/**
 * A skill import session. Deliberately absent from `AuthContext`: only the
 * skill import upload handler verifies this credential, so it cannot
 * authenticate any other route.
 */
export interface SkillImportAuth {
  readonly userId: string;
  readonly orgId: string;
  /** The tool the session's prompt was written for, tagged on each import. */
  readonly provider: WorkflowImportSource;
  readonly sessionId: string;
}
