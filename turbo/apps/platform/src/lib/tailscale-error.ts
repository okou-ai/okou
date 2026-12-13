import { TAILSCALE_ERROR_CODES } from "@okouai/api-contracts/contracts/tailscale-errors";
import { i18n } from "../i18n/index.ts";

export function localizedTailscaleError(code: string): string | undefined {
  switch (code) {
    case TAILSCALE_ERROR_CODES.NOT_FOUND: {
      return i18n.t("tailscale.missing");
    }
    case TAILSCALE_ERROR_CODES.FORBIDDEN: {
      return i18n.t("tailscale.forbidden");
    }
    case TAILSCALE_ERROR_CODES.IN_USE: {
      return i18n.t("tailscale.inUse");
    }
    case TAILSCALE_ERROR_CODES.REVISION_CONFLICT: {
      return i18n.t("tailscale.changed");
    }
    case TAILSCALE_ERROR_CODES.IMPACT_CONFLICT: {
      return i18n.t("cloudflareAccess.impactChanged");
    }
    case TAILSCALE_ERROR_CODES.RESOURCE_ID_CONFLICT: {
      return i18n.t("cloudflareAccess.resourceIdConflict");
    }
    case TAILSCALE_ERROR_CODES.REVISION_EXHAUSTED: {
      return i18n.t("cloudflareAccess.revisionExhausted");
    }
    case "invalid":
    case "INVALID_INPUT": {
      return i18n.t("tailscale.invalid");
    }
    case "uncertain": {
      return i18n.t("tailscale.uncertain");
    }
    default: {
      return undefined;
    }
  }
}
