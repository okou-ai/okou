import { and, eq, exists, gt, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { desktopShellAuthorizations } from "@okouai/db/schema/desktop-shell-authorization";
import { computerUseCommands } from "@okouai/db/schema/computer-use-host";
import { computerUseDeviceCommandAllowed } from "./computer-use-device-access";
import { remoteDeviceMode } from "./remote-device-access";

/** In legacy mode, queued commands require the exact grant captured at admission. */
function computerUseCommandHasShellGrant(now: Date) {
  return exists(
    new QueryBuilder()
      .select({ id: desktopShellAuthorizations.id })
      .from(desktopShellAuthorizations)
      .where(
        and(
          eq(
            desktopShellAuthorizations.id,
            computerUseCommands.shellAuthorizationId,
          ),
          eq(desktopShellAuthorizations.orgId, computerUseCommands.orgId),
          eq(desktopShellAuthorizations.userId, computerUseCommands.userId),
          eq(
            desktopShellAuthorizations.computerUseHostId,
            computerUseCommands.hostId,
          ),
          eq(desktopShellAuthorizations.status, "approved"),
          gt(desktopShellAuthorizations.grantExpiresAt, now),
        ),
      ),
  );
}

export function queuedShellCommandAllowed(now: Date) {
  return sql`CASE WHEN ${remoteDeviceMode(computerUseCommands)}
    THEN ${computerUseDeviceCommandAllowed(computerUseCommands)}
    ELSE ${computerUseCommandHasShellGrant(now)} END`;
}

const shellAccessDeniedResult = Object.freeze({
  error: Object.freeze({
    code: "permission_denied",
    message:
      "Shell access changed before dispatch. No input was delivered. Confirm access before retrying.",
  }),
});

export function queuedShellAccessDeniedValues(now: Date) {
  return {
    status: "failed",
    result: shellAccessDeniedResult,
    error: shellAccessDeniedResult.error.message,
    completedAt: now,
    updatedAt: now,
  };
}

export function queuedShellCommandCondition() {
  return and(
    eq(computerUseCommands.status, "queued"),
    sql`${computerUseCommands.kind} LIKE 'shell.%'`,
  );
}
