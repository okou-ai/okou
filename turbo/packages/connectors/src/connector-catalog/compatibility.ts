import { createHash } from "node:crypto";

import {
  CONNECTOR_GENERIC_AUTH_CAPABILITY_VERSIONS,
  getConnectorAuthProviderRegistrationCapabilities,
  type ConnectorAuthProviderMethodContract,
  type ConnectorAuthProviderRegistrationCapability,
} from "../auth-providers/connector-auth";
import type { CatalogEntry } from "./entry-columns";
import type { ConnectorCatalogAuthMethod } from "./artifacts/artifacts";
import type { ConnectorCatalogCompatibilityReason } from "./contracts";

const COMPATIBILITY_REASON_ORDER = [
  "unsupported-protocol",
  "missing-grant-provider",
  "missing-access-provider",
  "missing-revoke-provider",
  "provider-contract-mismatch",
  "missing-platform-configuration",
] as const satisfies readonly ConnectorCatalogCompatibilityReason[];

const EXECUTABLE_CAPABILITY_EVALUATOR_VERSION = 6;

export interface ExecutableCapabilityState {
  readonly digest: string;
  readonly configuredNames: ReadonlySet<string>;
  readonly registrations: readonly ConnectorAuthProviderRegistrationCapability[];
}

interface ExecutableCapabilityConfiguration {
  readonly name: string;
  readonly present: boolean;
}

function compareStrings(left: string, right: string): number {
  return left < right ? -1 : left > right ? 1 : 0;
}

function registrationKey(connectorSlug: string, authMethodId: string): string {
  return `${connectorSlug}\0${authMethodId}`;
}

function executableCapabilityDigest(args: {
  readonly registrations: readonly ConnectorAuthProviderRegistrationCapability[];
  readonly configuration: readonly ExecutableCapabilityConfiguration[];
}): string {
  const preimage = JSON.stringify({
    evaluatorVersion: EXECUTABLE_CAPABILITY_EVALUATOR_VERSION,
    generic: CONNECTOR_GENERIC_AUTH_CAPABILITY_VERSIONS,
    registrations: args.registrations,
    configuration: args.configuration,
  });
  return `sha256:${createHash("sha256").update(preimage).digest("hex")}`;
}

const REGISTRATION_CAPABILITIES =
  getConnectorAuthProviderRegistrationCapabilities();

const CONFIGURATION_NAMES: readonly string[] = Object.freeze(
  [
    ...new Set(
      REGISTRATION_CAPABILITIES.flatMap((registration) => {
        return registration.requiredConfigurationNames;
      }),
    ),
  ].sort(compareStrings),
);

const MAX_CAPABILITY_STATE_CACHE_ENTRIES = 64;
const capabilityStateCache = new Map<string, ExecutableCapabilityState>();

export function connectorCatalogExecutableCapabilityState(args: {
  readonly isConfigured: (name: string) => boolean;
}): ExecutableCapabilityState {
  let cacheKey = "";
  const presentFlags: boolean[] = [];
  for (const name of CONFIGURATION_NAMES) {
    const present = args.isConfigured(name);
    presentFlags.push(present);
    cacheKey += present ? "1" : "0";
  }
  const cached = capabilityStateCache.get(cacheKey);
  if (cached) {
    return cached;
  }
  const configuration: ExecutableCapabilityConfiguration[] = [];
  const configuredNames = new Set<string>();
  for (let index = 0; index < CONFIGURATION_NAMES.length; index += 1) {
    const name = CONFIGURATION_NAMES[index];
    const present = presentFlags[index] === true;
    if (name === undefined) {
      continue;
    }
    configuration.push({ name, present });
    if (present) {
      configuredNames.add(name);
    }
  }
  const state: ExecutableCapabilityState = Object.freeze({
    digest: executableCapabilityDigest({
      registrations: REGISTRATION_CAPABILITIES,
      configuration,
    }),
    configuredNames,
    registrations: REGISTRATION_CAPABILITIES,
  });
  if (capabilityStateCache.size >= MAX_CAPABILITY_STATE_CACHE_ENTRIES) {
    const oldestKey = capabilityStateCache.keys().next().value;
    if (oldestKey !== undefined) {
      capabilityStateCache.delete(oldestKey);
    }
  }
  capabilityStateCache.set(cacheKey, state);
  return state;
}

function methodClientContract(
  method: ConnectorCatalogAuthMethod,
): ConnectorAuthProviderMethodContract["client"] {
  const client = method.client;
  if (client === undefined) {
    return { kind: "none" };
  }
  if (client.clientRegistration === "dynamic") {
    return { kind: "dynamic-public" };
  }
  if (client.clientType === "confidential") {
    return "clientIdEnv" in client
      ? {
          kind: "static-confidential-env",
          clientIdEnv: client.clientIdEnv,
          clientSecretEnv: client.clientSecretEnv,
        }
      : { kind: "static-confidential-literal" };
  }
  return { kind: "static-public-literal" };
}

type ExecutableCatalogAuthMethod = ConnectorCatalogAuthMethod & {
  readonly grant: Exclude<
    ConnectorCatalogAuthMethod["grant"],
    { kind: "none" | "automatic" }
  >;
  readonly access: Exclude<
    ConnectorCatalogAuthMethod["access"],
    { kind: "none" | "automatic" }
  >;
};

function hasExecutableAuthShape(
  method: ConnectorCatalogAuthMethod,
): method is ExecutableCatalogAuthMethod {
  return (
    method.grant.kind !== "none" &&
    method.grant.kind !== "automatic" &&
    method.access.kind !== "none" &&
    method.access.kind !== "automatic"
  );
}

function methodContract(
  method: ExecutableCatalogAuthMethod,
): ConnectorAuthProviderMethodContract {
  const grantOutputNames =
    method.grant.kind === "manual"
      ? []
      : Object.keys(method.grant.outputs).sort(compareStrings);
  const startOptionNames =
    method.grant.kind === "device-auth"
      ? method.grant.startOptions
          .map((option) => {
            return option.privateName;
          })
          .sort(compareStrings)
      : [];
  return {
    client: methodClientContract(method),
    grant: {
      kind: method.grant.kind,
      callbackOrigin:
        method.grant.kind === "auth-code" || method.grant.kind === "openid-auth"
          ? method.grant.callbackOrigin
          : null,
      outputNames: grantOutputNames,
      startOptionNames,
    },
    access: {
      kind: method.access.kind,
      inputNames:
        method.access.kind === "refresh-token"
          ? Object.keys(method.access.inputs).sort(compareStrings)
          : [],
      outputNames:
        method.access.kind === "refresh-token"
          ? Object.keys(method.access.outputs).sort(compareStrings)
          : [],
      platformSecrets: [...(method.access.platformSecrets ?? [])].sort(
        compareStrings,
      ),
    },
    revoke: {
      kind: method.revoke.kind,
      inputNames:
        method.revoke.kind === "token-revoke"
          ? Object.keys(method.revoke.inputs).sort(compareStrings)
          : [],
    },
  };
}

function addProviderReasons(
  reasons: Set<ConnectorCatalogCompatibilityReason>,
  method: ConnectorCatalogAuthMethod,
  registration: ConnectorAuthProviderRegistrationCapability | undefined,
): void {
  if (
    method.grant.kind !== "none" &&
    method.grant.kind !== "manual" &&
    method.grant.kind !== "automatic" &&
    registration?.handlers.grant !== method.grant.kind
  ) {
    reasons.add("missing-grant-provider");
  }
  if (
    method.access.kind === "refresh-token" &&
    registration?.handlers.access !== "refresh-token"
  ) {
    reasons.add("missing-access-provider");
  }
  if (
    method.revoke.kind === "token-revoke" &&
    registration?.handlers.revoke !== "token-revoke"
  ) {
    reasons.add("missing-revoke-provider");
  }
}

function hasUnapprovedConfigurationIdentity(
  contract: ConnectorAuthProviderMethodContract,
): boolean {
  return (
    contract.client.kind === "static-confidential-env" ||
    contract.client.kind === "static-public-env" ||
    contract.access.platformSecrets.length > 0
  );
}

function evaluateMethod(args: {
  readonly method: ConnectorCatalogAuthMethod;
  readonly registration:
    ConnectorAuthProviderRegistrationCapability | undefined;
  readonly configuredNames: ReadonlySet<string>;
}): ConnectorCatalogCompatibilityReason[] {
  const reasons = new Set<ConnectorCatalogCompatibilityReason>();
  addProviderReasons(reasons, args.method, args.registration);

  if (!hasExecutableAuthShape(args.method)) {
    return COMPATIBILITY_REASON_ORDER.filter((reason) => {
      return reasons.has(reason);
    });
  }

  const contract = methodContract(args.method);
  const contractMatches =
    args.registration === undefined
      ? !hasUnapprovedConfigurationIdentity(contract)
      : JSON.stringify(args.registration.contract) === JSON.stringify(contract);
  if (!contractMatches) {
    reasons.add("provider-contract-mismatch");
  } else if (
    args.registration?.requiredConfigurationNames.some((name) => {
      return !args.configuredNames.has(name);
    })
  ) {
    reasons.add("missing-platform-configuration");
  }

  return COMPATIBILITY_REASON_ORDER.filter((reason) => {
    return reasons.has(reason);
  });
}

export function evaluateConnectorCatalogCompatibility(args: {
  // All routes on a connector share its registered account methods.
  readonly artifact: {
    readonly connectors: readonly Pick<CatalogEntry, "slug" | "authMethods">[];
  };
  readonly capability: ExecutableCapabilityState;
}) {
  const registrations = new Map(
    args.capability.registrations.map((registration) => {
      return [
        registrationKey(registration.connectorSlug, registration.authMethodId),
        registration,
      ];
    }),
  );
  const filtered = args.artifact.connectors.flatMap((connector) => {
    return connector.authMethods.flatMap((method) => {
      const reasons = evaluateMethod({
        method,
        registration: registrations.get(
          registrationKey(connector.slug, method.id),
        ),
        configuredNames: args.capability.configuredNames,
      });
      return reasons.length === 0
        ? []
        : [
            {
              connectorSlug: connector.slug,
              authMethodId: method.id,
              reasons,
            },
          ];
    });
  });
  return filtered.sort((left, right) => {
    return (
      compareStrings(left.connectorSlug, right.connectorSlug) ||
      compareStrings(left.authMethodId, right.authMethodId)
    );
  });
}
