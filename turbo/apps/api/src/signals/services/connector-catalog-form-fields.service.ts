import type {
  ConnectorAuthMethodRuntimeConfig,
  ConnectorDeviceAuthStartOptions,
  ConnectorDeviceAuthStartOptionsConfig,
} from "@okouai/connectors/connector-config";
import { parseConnectorDeviceAuthStartOptionsConfig } from "@okouai/connectors/connector-auth-method";

type ManualGrantSubmittedValuesNormalizationResult =
  | {
      readonly ok: true;
      readonly values: Readonly<Record<string, string>>;
    }
  | { readonly ok: false; readonly message: string };

type DeviceAuthStartOptionsNormalizationResult =
  | {
      readonly ok: true;
      readonly options: ConnectorDeviceAuthStartOptions;
    }
  | { readonly ok: false; readonly message: string };

function formatFieldList(names: readonly string[]): string {
  return [...names].sort().join(", ");
}

export function normalizeManualGrantSubmittedValuesWithMethod(args: {
  readonly connectorSlug: string;
  readonly authMethodId: string;
  readonly method: ConnectorAuthMethodRuntimeConfig;
  readonly values: Readonly<Record<string, string>>;
}): ManualGrantSubmittedValuesNormalizationResult {
  if (args.method.grant.kind !== "manual") {
    return {
      ok: false,
      message: `${args.connectorSlug} ${args.authMethodId} auth method does not use a manual grant`,
    };
  }

  const descriptors = Object.entries(args.method.grant.fields).map(
    ([privateName, config]) => {
      return {
        publicId: config.publicId,
        privateName,
      };
    },
  );
  const descriptorByPublicId = new Map(
    descriptors.map((descriptor) => {
      return [descriptor.publicId, descriptor];
    }),
  );
  const normalizedValues = new Map<string, string>();
  let hasUnknownName = false;

  for (const [submittedName, value] of Object.entries(args.values)) {
    const descriptor = descriptorByPublicId.get(submittedName);
    if (!descriptor) {
      hasUnknownName = true;
      continue;
    }

    normalizedValues.set(descriptor.privateName, value);
  }

  if (hasUnknownName) {
    return {
      ok: false,
      message: `Unknown manual grant field(s). Expected: ${formatFieldList(
        descriptors.map((descriptor) => {
          return descriptor.publicId;
        }),
      )}`,
    };
  }

  return {
    ok: true,
    values: Object.fromEntries(normalizedValues),
  };
}

export function normalizeDeviceAuthStartOptionsWithMethod(args: {
  readonly authMethodId: string;
  readonly connectorSlug: string;
  readonly method: ConnectorAuthMethodRuntimeConfig;
  readonly options: ConnectorDeviceAuthStartOptions | undefined;
}): DeviceAuthStartOptionsNormalizationResult {
  if (args.method.grant.kind !== "device-auth") {
    return {
      ok: false,
      message: `${args.connectorSlug} ${args.authMethodId} auth method does not use a device-auth grant`,
    };
  }

  const descriptors = Object.entries(args.method.grant.startOptions ?? {}).map(
    ([privateName, config]) => {
      return {
        publicId: config.publicId,
        privateName,
        config,
      };
    },
  );

  const startOptionsByPublicId: ConnectorDeviceAuthStartOptionsConfig =
    Object.fromEntries(
      descriptors.map((descriptor) => {
        return [descriptor.publicId, descriptor.config];
      }),
    );
  const hasUnknownName = Object.keys(args.options ?? {}).some((name) => {
    return !Object.hasOwn(startOptionsByPublicId, name);
  });
  if (hasUnknownName && descriptors.length > 0) {
    return {
      ok: false,
      message: `${args.connectorSlug} ${args.authMethodId} device-auth start option(s) must use public IDs: ${formatFieldList(
        descriptors.map((descriptor) => {
          return descriptor.publicId;
        }),
      )}`,
    };
  }

  const parsed = parseConnectorDeviceAuthStartOptionsConfig({
    connectorSlug: args.connectorSlug,
    authMethodId: args.authMethodId,
    startOptions: startOptionsByPublicId,
    options: args.options,
  });
  if (!parsed.success) {
    return { ok: false, message: parsed.message };
  }

  const normalizedOptions: Record<string, string> = {};
  for (const descriptor of descriptors) {
    const value = parsed.options[descriptor.publicId];
    if (value !== undefined) {
      normalizedOptions[descriptor.privateName] = value;
    }
  }
  return { ok: true, options: normalizedOptions };
}
