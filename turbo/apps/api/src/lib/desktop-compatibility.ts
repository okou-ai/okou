import {
  CLIENT_TYPE_DESKTOP,
  CLIENT_TYPE_HEADER,
  CLIENT_VERSION_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { hasComputerUpdate } from "@okouai/api-contracts/validators/computer-version";
import { object, string } from "zod";

import compatibilityConfig from "./desktop-compatibility.json";
import nodeCompatibilityConfig from "./node-compatibility.json";
import { desktopVersionIsSupported } from "./desktop-version";

const desktopCompatibilityConfigSchema = object({
  minimumSupportedVersion: string()
    .refine((value) => {
      return desktopVersionIsSupported(value, "0.51.0");
    }, "The Desktop floor must be a stable version at least 0.51.0")
    .nullable(),
});

const nodeCompatibilityConfigSchema = object({
  minimumSupportedVersion: string()
    .refine((value) => {
      return desktopVersionIsSupported(value, "0.61.0");
    }, "The okou-node floor must be a stable version at least 0.61.0")
    .nullable(),
});

desktopCompatibilityConfigSchema.parse(compatibilityConfig);
nodeCompatibilityConfigSchema.parse(nodeCompatibilityConfig);

// Global source-controlled policy; changes require a PR and an API release.
// Keep null until the replacement is published and serving/rollback APIs support
// admission and draining. #38098 owns activation; #37997 owns token retirement.
export function desktopMinimumSupportedVersion(): string | null {
  return desktopCompatibilityConfigSchema.parse(compatibilityConfig)
    .minimumSupportedVersion;
}

export function nodeMinimumSupportedVersion(): string | null {
  return nodeCompatibilityConfigSchema.parse(nodeCompatibilityConfig)
    .minimumSupportedVersion;
}

// Device and Run requests share the v3 routes. Only a known old Desktop
// version can select the upgrade path before the device body is validated.
export function desktopHostUpgradeMinimum(headers: Headers): string | null {
  if (headers.get(CLIENT_TYPE_HEADER) !== CLIENT_TYPE_DESKTOP) {
    return null;
  }
  const version = headers.get(CLIENT_VERSION_HEADER);
  const minimum = desktopMinimumSupportedVersion();
  return version && hasComputerUpdate(version, minimum) ? minimum : null;
}

export function desktopUpgradeRequired(minimumSupportedVersion: string) {
  return {
    status: 426 as const,
    body: {
      error: {
        code: "DESKTOP_UPDATE_REQUIRED" as const,
        message: `Update Okou to ${minimumSupportedVersion} or later to continue Computer Use.`,
      },
      minimumSupportedVersion,
    },
  };
}
