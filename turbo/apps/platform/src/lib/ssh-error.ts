import { SSH_ERROR_CODES } from "@okouai/api-contracts/contracts/ssh-errors";
import { i18n } from "../i18n/index.ts";
import { localizedCloudflareAccessError } from "./cloudflare-access-error.ts";
import { localizedTailscaleError } from "./tailscale-error.ts";

export function localizedSshError(code: string): string | undefined {
  switch (code) {
    case SSH_ERROR_CODES.RESOURCE_ID_CONFLICT: {
      return i18n.t("ssh.saveRecovery.resourceIdConflict");
    }
    case SSH_ERROR_CODES.CREDENTIAL_NOT_FOUND: {
      return i18n.t("ssh.errors.credentialUnavailable");
    }
    case SSH_ERROR_CODES.CREDENTIAL_IN_USE: {
      return i18n.t("ssh.errors.credentialInUse");
    }
    case SSH_ERROR_CODES.CREDENTIAL_REVISION_CONFLICT: {
      return i18n.t("ssh.errors.credentialChanged");
    }
    case SSH_ERROR_CODES.REVISION_EXHAUSTED: {
      return i18n.t("ssh.errors.revisionExhausted");
    }
    case SSH_ERROR_CODES.UNAVAILABLE: {
      return i18n.t("ssh.unavailable");
    }
    case SSH_ERROR_CODES.INVALID_INPUT: {
      return i18n.t("ssh.errors.invalidInput");
    }
    case SSH_ERROR_CODES.INVALID_HOST: {
      return i18n.t("ssh.errors.invalidHost");
    }
    case SSH_ERROR_CODES.CONNECTION_NOT_FOUND: {
      return i18n.t("ssh.errors.hostUnavailable");
    }
    case SSH_ERROR_CODES.CONNECTION_IN_USE: {
      return i18n.t("ssh.errors.hostInUse");
    }
    case SSH_ERROR_CODES.GENERATION_CONFLICT: {
      return i18n.t("ssh.errors.configurationChanged");
    }
    default: {
      return (
        localizedCloudflareAccessError(code) ?? localizedTailscaleError(code)
      );
    }
  }
}
