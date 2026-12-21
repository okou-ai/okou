import type {
  ConnectorAccountConnection,
  connectorAccountFieldMetadataSchema,
} from "@okouai/api-contracts/contracts/connector-accounts";
import {
  customConnectorFieldSchema,
  type CustomConnectorAuthMode,
  type CustomConnectorMcpTransport,
} from "@okouai/api-contracts/contracts/custom-connectors";
import {
  connectorCredentialReconnectReasonSchema,
  type ConnectorCredentialReconnectReason,
} from "@okouai/api-contracts/contracts/connector-schemas";
import type { ConnectorRuntimeMethod } from "./connector-catalog-runtime.service";
import type { StoredConnectorConnectionRow } from "./connector-connection-write.service";
import { builtinConnectorCredentialStorageIsCompatible } from "./builtin-connector-credential-access.service";
import {
  builtinConnectorCredentialStatusWithMethod,
  builtinConnectorCredentialReconnectReasonWithMethod,
} from "./connector-credential-status.service";
import {
  customConnectorAccountAuthMethodIsCompatible,
  customConnectorDefinitionFieldCompatibility,
  customConnectorAccountStorageIsCompatible,
} from "./custom-connector-credential-access.service";
import type { infer as zInfer } from "zod";

interface CustomSetupInput {
  readonly authMethod: string;
  readonly storageVersion: number;
  readonly definitionStorageVersion: number | null;
  readonly definitionAuthMode: CustomConnectorAuthMode | null;
  readonly definitionMcpTransport: CustomConnectorMcpTransport | null;
  readonly definitionFields: unknown;
}

type ConnectorAccountSetup = zInfer<
  typeof connectorAccountFieldMetadataSchema
> & {
  readonly reconnectReason:
    "configuration_incomplete" | "configuration_invalid" | null;
};

/** Configuration attention is derived; it never changes stored credential state. */
export function connectorAccountStatus(
  credential: Pick<
    ConnectorAccountConnection,
    "connectionStatus" | "reconnectReason"
  >,
  setup: ConnectorAccountSetup,
): Pick<
  ConnectorAccountConnection,
  | "connectionStatus"
  | "reconnectReason"
  | "missingRequiredFields"
  | "configuredFieldKeys"
> {
  return {
    ...setup,
    connectionStatus:
      credential.connectionStatus === "connected" &&
      setup.reconnectReason === null
        ? "connected"
        : "reconnect-required",
    reconnectReason:
      setup.reconnectReason === "configuration_invalid"
        ? setup.reconnectReason
        : (credential.reconnectReason ?? setup.reconnectReason),
  };
}

export function parseReconnectReason(
  value: string | null,
): ConnectorCredentialReconnectReason | null {
  if (value === null) {
    return null;
  }
  const parsed = connectorCredentialReconnectReasonSchema.safeParse(value);
  return parsed.success ? parsed.data : null;
}

type BuiltinAccountStatusRow = Pick<
  StoredConnectorConnectionRow,
  | "automaticAuthType"
  | "storageVersion"
  | "needsReconnect"
  | "reconnectReason"
  | "tokenExpiresAt"
>;

export function builtinAccountCredential(
  row: BuiltinAccountStatusRow,
  runtimeMethod: ConnectorRuntimeMethod | undefined,
  now: Date,
) {
  const storageCompatible =
    runtimeMethod !== undefined &&
    builtinConnectorCredentialStorageIsCompatible({
      runtimeMethod,
      automaticAuthType: row.automaticAuthType,
      storageVersion: row.storageVersion,
    });
  const check = runtimeMethod && {
    method: runtimeMethod.method,
    automaticAuthType: row.automaticAuthType,
    storedNeedsReconnect: row.needsReconnect,
    tokenExpiresAt: row.tokenExpiresAt,
    now,
  };
  const available =
    storageCompatible &&
    check &&
    builtinConnectorCredentialStatusWithMethod(check) === "available";
  const credential: Pick<
    ConnectorAccountConnection,
    "connectionStatus" | "reconnectReason"
  > = {
    connectionStatus: available ? "connected" : "reconnect-required",
    reconnectReason:
      !available && storageCompatible && check
        ? (parseReconnectReason(row.reconnectReason) ??
          builtinConnectorCredentialReconnectReasonWithMethod(check))
        : null,
  };
  return { credential, storageCompatible };
}
export function builtinAccountStatus(
  row: BuiltinAccountStatusRow,
  runtimeMethod: ConnectorRuntimeMethod | undefined,
  now: Date,
  present: ReadonlySet<string>,
) {
  const { credential, storageCompatible } = builtinAccountCredential(
    row,
    runtimeMethod,
    now,
  );
  const fields =
    runtimeMethod?.method.grant.kind === "manual"
      ? Object.entries(runtimeMethod.method.grant.fields).map(
          ([privateName, field]) => {
            return {
              key: field.publicId,
              privateName,
              kind: field.storage ?? "secret",
              required: field.required,
            };
          },
        )
      : [];

  return connectorAccountStatus(
    credential,
    fieldSetup(fields, storageCompatible, present),
  );
}

export function customAccountSetup(
  account: CustomSetupInput,
  present: ReadonlySet<string>,
) {
  const parsed = customConnectorFieldSchema
    .array()
    .safeParse(account.definitionFields);
  let valid =
    parsed.success &&
    account.definitionAuthMode !== null &&
    account.definitionStorageVersion !== null &&
    customConnectorDefinitionFieldCompatibility({
      authMode: account.definitionAuthMode,
      kind: account.definitionMcpTransport === null ? "http" : "mcp",
      fields: parsed.data,
    }) === null &&
    customConnectorAccountAuthMethodIsCompatible(
      account.definitionAuthMode,
      account.authMethod,
    ) &&
    customConnectorAccountStorageIsCompatible({
      storageVersion: account.storageVersion,
      definitionStorageVersion: account.definitionStorageVersion,
    });
  const fields = parsed.success
    ? parsed.data.map((field) => {
        return { ...field, privateName: field.key };
      })
    : [];
  if (
    new Set(
      fields.map((field) => {
        return field.key;
      }),
    ).size !== fields.length
  ) {
    valid = false;
  }

  return fieldSetup(fields, valid, present);
}
function fieldSetup(
  fields: readonly {
    readonly key: string;
    readonly privateName: string;
    readonly kind: "secret" | "variable";
    readonly required: boolean;
  }[],
  valid: boolean,
  present: ReadonlySet<string>,
): ConnectorAccountSetup {
  const configuredFieldKeys: string[] = [];
  const missingRequiredFields: string[] = [];
  for (const field of fields) {
    if (valid && present.has(`${field.kind}:${field.privateName}`)) {
      configuredFieldKeys.push(field.key);
    } else if (field.required) {
      missingRequiredFields.push(field.key);
    }
  }
  return {
    reconnectReason: !valid
      ? "configuration_invalid"
      : missingRequiredFields.length > 0
        ? "configuration_incomplete"
        : null,
    missingRequiredFields: missingRequiredFields.sort(),
    configuredFieldKeys: configuredFieldKeys.sort(),
  };
}
