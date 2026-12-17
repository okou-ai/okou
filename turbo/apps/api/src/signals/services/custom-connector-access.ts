import { eq, isNull, or, inArray, type SQLWrapper } from "drizzle-orm";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";

export function customConnectorVisibleTo(userId: string | SQLWrapper) {
  return or(
    isNull(orgCustomConnectors.accessMode),
    inArray(orgCustomConnectors.accessMode, ["viewer", "editor"]),
    eq(orgCustomConnectors.createdBy, userId),
  );
}

export function connectorAccess(
  row: {
    createdBy: string;
    accessMode?: typeof orgCustomConnectors.$inferSelect.accessMode;
  },
  userId: string,
) {
  return {
    access: {
      mode: row.accessMode ?? "viewer",
      owner: row.createdBy === userId,
    },
  } as const;
}
