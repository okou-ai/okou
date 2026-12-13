import { VNC_ERROR_CODES } from "@okouai/api-contracts/contracts/vnc-errors";
import { i18n } from "../i18n/index.ts";

export function localizedVncError(code: string): string | undefined {
  switch (code) {
    case VNC_ERROR_CODES.UNAVAILABLE: {
      return i18n.t("vnc.unavailable");
    }
    case VNC_ERROR_CODES.INVALID_INPUT: {
      return i18n.t("vnc.errors.invalidInput");
    }
    case VNC_ERROR_CODES.PROFILE_MISMATCH: {
      return i18n.t("vnc.errors.invalidInput");
    }
    case VNC_ERROR_CODES.INVALID_APPLE_VNC_PASSWORD_ROUTE: {
      return i18n.t("vnc.transport.appleVncPasswordDestinationHelp");
    }
    case VNC_ERROR_CODES.INVALID_APPLE_DH_ROUTE: {
      return i18n.t("vnc.transport.appleDhDestinationHelp");
    }
    case VNC_ERROR_CODES.INVALID_APPLE_SRP_ROUTE: {
      return i18n.t("vnc.transport.appleSrpDestinationHelp");
    }
    case VNC_ERROR_CODES.INVALID_APPLE_RSA_SRP_ROUTE: {
      return i18n.t("vnc.transport.appleRsaSrpDestinationHelp");
    }
    case VNC_ERROR_CODES.INVALID_HOST: {
      return i18n.t("vnc.errors.invalidHost");
    }
    case VNC_ERROR_CODES.INVALID_CLIENT_IDENTITY: {
      return i18n.t("vnc.errors.invalidInput");
    }
    case VNC_ERROR_CODES.INVALID_TRUST: {
      return i18n.t("vnc.errors.invalidTrust");
    }
    case VNC_ERROR_CODES.CREDENTIAL_NOT_FOUND: {
      return i18n.t("vnc.errors.credentialUnavailable");
    }
    case VNC_ERROR_CODES.CREDENTIAL_IN_USE: {
      return i18n.t("vnc.credential.inUse");
    }
    case VNC_ERROR_CODES.CREDENTIAL_REVISION_CONFLICT: {
      return i18n.t("vnc.errors.credentialChanged");
    }
    case VNC_ERROR_CODES.CONNECTION_NOT_FOUND: {
      return i18n.t("vnc.errors.hostUnavailable");
    }
    case VNC_ERROR_CODES.GENERATION_CONFLICT: {
      return i18n.t("vnc.errors.configurationChanged");
    }
    case VNC_ERROR_CODES.RESOURCE_ID_CONFLICT: {
      return i18n.t("vnc.saveRecovery.resourceIdConflict");
    }
    case VNC_ERROR_CODES.REVISION_EXHAUSTED: {
      return i18n.t("vnc.errors.revisionExhausted");
    }
    default: {
      return undefined;
    }
  }
}
