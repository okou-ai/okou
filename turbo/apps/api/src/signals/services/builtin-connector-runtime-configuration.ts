import { performance } from "node:perf_hooks";
import {
  connectorAuthMethodAccessMetadata,
  connectorAuthMethodGrantMetadata,
  connectorAuthMethodRuntimeMetadata,
  type ConnectorRuntimeBindingEntry,
} from "@okouai/connectors/connector-auth-method";
import {
  canonicalizeFirewallBaseUrlVarsForExecution,
  FirewallBaseUrlResolutionError,
  type Firewall,
} from "@okouai/connectors/firewall-types";
import { safeSync } from "../utils";
import type { ConnectorRuntimeMethod } from "./connector-catalog-runtime.service";
import type {
  ConnectorServerFirewallExecutionMetadata,
  ConnectorServerFirewallSelection,
} from "./connector-server-firewall-catalog.service";

export interface BuiltinRuntimeValues {
  readonly automaticAuthType: "none" | "oauth" | null;
  readonly secretNames: readonly string[];
  readonly variableValues: Readonly<Record<string, string>>;
}

export interface BuiltinTargetTiming {
  metadataLookupMs: number;
  baseUrlValidationMs: number;
}

export interface BuiltinRuntimeConfiguration {
  readonly runtimeBindings: readonly ConnectorRuntimeBindingEntry[];
  readonly vars: Readonly<Record<string, string>>;
  readonly metadata: ConnectorServerFirewallExecutionMetadata | null;
  readonly baseUrlVars: Record<string, string> | undefined;
}

// Matches guest-contracts/src/exec_limits.rs, including KEY= and excluding the trailing NUL.
const EXECVE_STRING_MAX_BYTES = 128 * 1024 - 1;

const BASE_URL_VALIDATION_SECRET_TEMPLATE = [
  "$",
  "{{ secrets.__OKOU_FIREWALL_BASE_URL_VALIDATION }}",
].join("");

function baseUrlValidationAuth(
  credentialed: boolean,
): Firewall["apis"][number]["auth"] {
  return credentialed
    ? {
        headers: {
          Authorization: `Bearer ${BASE_URL_VALIDATION_SECRET_TEMPLATE}`,
        },
      }
    : {};
}

function validateBuiltinBaseUrlVars(
  metadata: ConnectorServerFirewallExecutionMetadata,
  vars: Record<string, string> | undefined,
): Record<string, string> {
  const validationFirewall: Firewall = {
    name: metadata.connectorSlug,
    apis: metadata.baseUrlTemplates.map((template) => {
      return {
        base: template.base,
        ...(template.hostPolicy !== undefined
          ? { hostPolicy: template.hostPolicy }
          : {}),
        auth: baseUrlValidationAuth(template.credentialed),
        permissions: [],
      };
    }),
  };
  return canonicalizeFirewallBaseUrlVarsForExecution(
    [validationFirewall],
    vars,
  );
}

// Manual grants may store inputs (e.g. an app ID and secret) and mint the
// actual access token only when the firewall needs it.
function missingGrantInput(
  method: ConnectorRuntimeMethod["method"],
  values: BuiltinRuntimeValues,
) {
  if (method.grant.kind === "manual") {
    for (const [name, field] of Object.entries(method.grant.fields)) {
      if (!field.required) {
        continue;
      }
      if (field.storage === "variable") {
        if (!values.variableValues[name]?.trim()) {
          return "missing_required_variable";
        }
      } else if (!values.secretNames.includes(name)) {
        return "missing_required_secret";
      }
    }
  }
  if (
    method.grant.kind === "automatic" &&
    values.automaticAuthType === "oauth"
  ) {
    const token =
      connectorAuthMethodGrantMetadata(method).outputs.accessToken?.target;
    if (
      token?.kind !== "connector-secret" ||
      !values.secretNames.includes(token.name)
    ) {
      return "missing_required_secret";
    }
  }
  return undefined;
}

// A cached token may be absent, but the firewall still needs every input
// to mint it. Do not require refresh credentials for an existing token.
function canRefreshMissingSecret(
  method: ConnectorRuntimeMethod["method"],
  secret: string,
  values: BuiltinRuntimeValues,
) {
  const access = connectorAuthMethodAccessMetadata(method);
  return (
    access.kind === "refresh-token" &&
    access.refreshableSecrets.includes(secret) &&
    Object.values(access.inputs).every(({ source }) => {
      return source.kind === "connector-secret"
        ? values.secretNames.includes(source.name)
        : Boolean(values.variableValues[source.name]?.trim());
    })
  );
}

function resolveAccountBindings(
  method: ConnectorRuntimeMethod,
  values: BuiltinRuntimeValues,
  firewalls: ConnectorServerFirewallSelection,
):
  | Pick<BuiltinRuntimeConfiguration, "runtimeBindings" | "vars">
  | {
      readonly reason:
        | "missing_required_variable"
        | "missing_required_secret"
        | "invalid_environment_variable";
    } {
  const { connectorSlug } = method;
  const missingInput = missingGrantInput(method.method, values);
  if (missingInput) {
    return { reason: missingInput };
  }
  const { runtimeBindings } = connectorAuthMethodRuntimeMetadata(method.method);
  const vars: Record<string, string> = {};
  for (const { envName, source, optional } of runtimeBindings) {
    if (
      source.kind === "connector-secret" &&
      !optional &&
      !values.secretNames.includes(source.name) &&
      !canRefreshMissingSecret(method.method, source.name, values)
    ) {
      return { reason: "missing_required_secret" };
    }
    if (source.kind !== "connector-variable") {
      continue;
    }
    const value = values.variableValues[source.name];
    if (value === undefined) {
      if (!optional) {
        return { reason: "missing_required_variable" };
      }
      continue;
    }
    if (
      (!optional && !value.trim()) ||
      (Buffer.byteLength(envName) + 1 + Buffer.byteLength(value) >
        EXECVE_STRING_MAX_BYTES &&
        !firewalls.isMcp(connectorSlug))
    ) {
      return { reason: "invalid_environment_variable" };
    }
    vars[envName] = value;
  }
  return { runtimeBindings, vars };
}

/** Use only the selected account's fields. Secret contents stay at the network boundary. */
export function resolveBuiltinRuntimeConfiguration(
  method: ConnectorRuntimeMethod,
  values: BuiltinRuntimeValues,
  firewalls: ConnectorServerFirewallSelection,
  timing?: BuiltinTargetTiming,
):
  | BuiltinRuntimeConfiguration
  | {
      readonly reason:
        | "missing_required_variable"
        | "missing_required_secret"
        | "invalid_environment_variable"
        | "invalid_base_url_configuration";
    } {
  const { connectorSlug } = method;
  const bindings = resolveAccountBindings(method, values, firewalls);
  if ("reason" in bindings) {
    return bindings;
  }
  const { runtimeBindings, vars } = bindings;
  const startedAt = performance.now();
  const metadata = firewalls.getExecutionMetadata(connectorSlug);
  if (timing) {
    timing.metadataLookupMs += performance.now() - startedAt;
  }
  if (!metadata && firewalls.has(connectorSlug)) {
    throw new Error(
      `Missing connector server firewall execution metadata: ${connectorSlug}`,
    );
  }
  if (!metadata?.baseUrlVarNames.length) {
    return { runtimeBindings, vars, metadata, baseUrlVars: undefined };
  }
  const validationStartedAt = performance.now();
  const validation = safeSync(() => {
    return validateBuiltinBaseUrlVars(metadata, vars);
  });
  if (timing) {
    timing.baseUrlValidationMs += performance.now() - validationStartedAt;
  }
  if ("error" in validation) {
    if (!(validation.error instanceof FirewallBaseUrlResolutionError)) {
      throw validation.error;
    }
    return { reason: "invalid_base_url_configuration" };
  }
  return { runtimeBindings, vars, metadata, baseUrlVars: validation.ok };
}
