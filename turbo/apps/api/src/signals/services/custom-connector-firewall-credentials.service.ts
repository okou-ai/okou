import { command } from "ccstate";

import { db$ } from "../external/db";
import {
  connectorAccountTargetKey,
  readConnectorAccountResolutions,
} from "./connector-account-resolution.service";
import {
  CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_RUNTIME_KEY,
  customConnectorSecretKey,
  customConnectorRuntimeDefinitionReadPlan,
  customConnectorRuntimeStorageReadInput,
  customConnectorRuntimeDataFromRows,
} from "./custom-connector.service";
import {
  customConnectorRuntimeStorageReadQuery,
  customConnectorRuntimeStorageSnapshot,
} from "./custom-connector-credential-access.service";

export type CurrentCustomConnectorAuthRef =
  | {
      readonly secretName: string;
      readonly memberConnectorId: string;
      readonly kind: "secret";
      readonly key: string;
      readonly encryptedValue: string | null;
    }
  | {
      readonly secretName: string;
      readonly memberConnectorId: string;
      readonly kind: "variable";
      readonly key: string;
      readonly value: string | null;
    };

type CurrentCustomConnectorAuthRefsResolution =
  | {
      readonly kind: "available";
      readonly authRefs: readonly CurrentCustomConnectorAuthRef[];
      readonly runtimeAvailable: boolean;
    }
  | { readonly kind: "unavailable" };

export const readCurrentCustomConnectorAuthRefs$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly customConnectorId: string;
      readonly sourceId: string;
      readonly accountUpdatedAt?: Date;
      readonly definitionUpdatedAt?: Date;
    },
  ): Promise<CurrentCustomConnectorAuthRefsResolution> => {
    const db = get(db$);
    const target = {
      kind: "custom" as const,
      customConnectorId: args.customConnectorId,
    };
    const accountResolution = (
      await readConnectorAccountResolutions(db, {
        orgId: args.orgId,
        userId: args.userId,
        requests: [
          {
            target,
            selection: { kind: "exact", sourceId: args.sourceId },
          },
        ],
      })
    ).get(connectorAccountTargetKey(target));
    if (accountResolution?.kind !== "resolved") {
      return { kind: "unavailable" };
    }
    const memberConnectorId = accountResolution.account.connectorId;
    const memberConnectorIdsByCustomConnectorId = new Map([
      [args.customConnectorId, memberConnectorId],
    ]);
    const definitionPlan = customConnectorRuntimeDefinitionReadPlan({
      userId: args.userId,
      orgId: args.orgId,
      connectorIds: [args.customConnectorId],
    });
    const connectorRows = await db
      .select(definitionPlan.columns)
      .from(definitionPlan.from)
      .leftJoin(definitionPlan.join.table, definitionPlan.join.on)
      .where(definitionPlan.where);
    if (
      connectorRows.length === 0 ||
      (args.definitionUpdatedAt &&
        connectorRows[0]?.connector.updatedAt.getTime() !==
          args.definitionUpdatedAt.getTime())
    ) {
      return { kind: "unavailable" };
    }
    const { definitions, connectorIds, memberConnectorIds } =
      customConnectorRuntimeStorageReadInput(
        connectorRows,
        memberConnectorIdsByCustomConnectorId,
      );
    let storageRows: readonly Awaited<
      ReturnType<typeof readCustomRuntimeStorageRows>
    >[number][] = [];
    if (memberConnectorIds.length > 0) {
      storageRows = await readCustomRuntimeStorageRows(db, {
        orgId: args.orgId,
        userId: args.userId,
        connectorIds,
        memberConnectorIds,
      });
    }
    if (
      args.accountUpdatedAt &&
      storageRows[0]?.updatedAt.getTime() !== args.accountUpdatedAt.getTime()
    ) {
      return { kind: "unavailable" };
    }
    const [runtime] = customConnectorRuntimeDataFromRows(
      connectorRows,
      customConnectorRuntimeStorageSnapshot(
        definitions,
        storageRows,
        memberConnectorIdsByCustomConnectorId,
      ),
    );
    return currentCustomConnectorAuthRefsFromRuntime(
      runtime,
      memberConnectorId,
    );
  },
);

async function readCustomRuntimeStorageRows(
  db: ReturnType<typeof db$.read>,
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly connectorIds: readonly string[];
    readonly memberConnectorIds: readonly string[];
  },
) {
  const captured = db
    .$with("captured_custom_runtime_storage")
    .as(customConnectorRuntimeStorageReadQuery(args));
  return await db.with(captured).select().from(captured);
}

function currentCustomConnectorAuthRefsFromRuntime(
  runtime:
    ReturnType<typeof customConnectorRuntimeDataFromRows>[number] | undefined,
  memberConnectorId: string,
): CurrentCustomConnectorAuthRefsResolution {
  if (
    !runtime ||
    runtime.credentialAccess.kind === "incompatible" ||
    runtime.credentialAccess.kind === "absent" ||
    runtime.credentialAccess.memberConnectorId !== memberConnectorId
  ) {
    return { kind: "unavailable" };
  }

  const valuesBySecretName = new Map(
    runtime.values.map((value) => {
      return [
        customConnectorSecretKey({
          connectorId: runtime.connector.id,
          kind: value.kind,
          key: value.key,
        }),
        value,
      ] as const;
    }),
  );
  const refs = new Map<string, CurrentCustomConnectorAuthRef>();
  for (const field of runtime.connector.fields) {
    // Stored values survive definition edits, so iterate declared fields to
    // keep only the executable credential contract and default unset fields.
    const secretName = customConnectorSecretKey({
      connectorId: runtime.connector.id,
      kind: field.kind,
      key: field.key,
    });
    const stored = valuesBySecretName.get(secretName);
    refs.set(
      secretName,
      field.kind === "secret"
        ? {
            secretName,
            memberConnectorId,
            kind: "secret",
            key: field.key,
            encryptedValue:
              stored?.kind === "secret" ? stored.encryptedValue : null,
          }
        : {
            secretName,
            memberConnectorId,
            kind: "variable",
            key: field.key,
            value: stored?.kind === "variable" ? stored.value : null,
          },
    );
  }
  if (
    runtime.connector.authMode === "oauth" ||
    (runtime.connector.authMode === "automatic" &&
      runtime.credentialAccess.resolvedAuthMethod === "oauth")
  ) {
    const secretName = customConnectorSecretKey({
      connectorId: runtime.connector.id,
      kind: "secret",
      key: CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_RUNTIME_KEY,
    });
    refs.set(secretName, {
      secretName,
      memberConnectorId,
      kind: "secret",
      key: CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_RUNTIME_KEY,
      encryptedValue: null,
    });
  }
  return {
    kind: "available",
    authRefs: [...refs.values()],
    runtimeAvailable: runtime.credentialAccess.runtimeAvailable,
  };
}
