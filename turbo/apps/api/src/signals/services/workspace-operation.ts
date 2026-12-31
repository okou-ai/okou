import type {
  WorkspaceOperation,
  WorkspaceOAuth,
} from "@okouai/api-contracts/validators/workspace-operation";
import { object, string } from "zod";
import { readBoundedResponseText, safeJsonParse } from "../utils";

// Show all approved inputs, including replacement values and server-side
// filters. Quote strings so empty cells and whitespace stay visible.
export function operationDetails(operation: WorkspaceOperation) {
  return Object.entries(operation)
    .filter(([key]) => {
      return key !== "kind";
    })
    .map(([key, value]) => {
      const label = key
        .replaceAll(/([A-Z])/gu, " $1")
        .toLowerCase()
        .replace(/ ids?$/u, (suffix) => {
          return suffix === " id" ? " ID" : " IDs";
        });
      return (
        label.charAt(0).toUpperCase() +
        label.slice(1) +
        " · " +
        JSON.stringify(value)
      );
    });
}

interface OperationPlan {
  readonly connector: WorkspaceOAuth["connectorSlug"];
  readonly title: string;
  readonly permissions: readonly string[];
  readonly method: "GET" | "POST" | "PATCH" | "DELETE" | "PUT";
  readonly url: URL;
  readonly body?: object;
  readonly warning?: string;
}

const segment = encodeURIComponent;
function page(op: { pageSize?: number; pageToken?: string }, key = "pageSize") {
  const params = new URLSearchParams({ [key]: String(op.pageSize ?? 50) });
  if (op.pageToken) {
    params.set("pageToken", op.pageToken);
  }
  return params;
}

const peopleFields = "names,emailAddresses,phoneNumbers,organizations,metadata";
const peopleApi = "https://people.googleapis.com/v1/";
const calendarApi = "https://www.googleapis.com/calendar/v3/";
const driveApi = "https://www.googleapis.com/drive/v3/files/";
const sheetsApi = "https://sheets.googleapis.com/v4/spreadsheets/";

const make = (connector: OperationPlan["connector"], base: string) => {
  return (
    title: string,
    permissions: readonly string[],
    method: OperationPlan["method"],
    path: string,
    options?: { body?: object; warning?: string },
  ): OperationPlan => {
    return {
      connector,
      title,
      permissions,
      method,
      url: new URL(base + path),
      ...options,
    };
  };
};
const people = make("google-contacts", peopleApi);
const calendar = make("google-calendar", calendarApi);
const drive = make("google-drive", driveApi);
const sheets = make("google-sheets", sheetsApi);
type ContactsOperation = Extract<
  WorkspaceOperation,
  { kind: `contacts.${string}` | `groups.${string}` }
>;
function isContactsOperation(op: WorkspaceOperation): op is ContactsOperation {
  return op.kind.startsWith("contacts.") || op.kind.startsWith("groups.");
}
function contactsPlan(op: ContactsOperation): OperationPlan {
  switch (op.kind) {
    case "contacts.list": {
      return people(
        "Read a page of contacts",
        ["contacts.read", "search_contacts"],
        "GET",
        "people/me/connections?personFields=" + peopleFields + "&" + page(op),
        {
          warning:
            "Includes names, emails, phone numbers, organizations and record metadata.",
        },
      );
    }
    case "contacts.create": {
      return people(
        "Create a Google contact",
        ["contacts.create"],
        "POST",
        "people:createContact?personFields=" + peopleFields,
        { body: op.fields },
      );
    }
    case "contacts.update": {
      return people(
        "Replace selected contact fields",
        ["contacts.update"],
        "PATCH",
        op.person +
          ":updateContact?updatePersonFields=" +
          Object.keys(op.fields).sort().join(",") +
          "&personFields=" +
          peopleFields,
        {
          body: {
            ...op.fields,
            metadata: { sources: [{ type: "CONTACT", etag: op.sourceEtag }] },
          },
          warning: "Each listed field replaces all its previous values.",
        },
      );
    }
    case "contacts.delete": {
      return people(
        "Delete a Google contact",
        ["contacts.delete"],
        "DELETE",
        op.person + ":deleteContact",
        { warning: "This removes the contact from your address book." },
      );
    }
    case "groups.list": {
      return people(
        "List contact groups",
        ["contact-groups.read"],
        "GET",
        "contactGroups?" + page(op),
      );
    }
    case "groups.get": {
      return people(
        "Read a contact group",
        ["contact-groups.read", "contacts.read"],
        "GET",
        op.group + "?maxMembers=100",
        { warning: "Includes up to 100 member IDs." },
      );
    }
    case "groups.create": {
      return people(
        "Create a contact group",
        ["contact-groups.create"],
        "POST",
        "contactGroups",
        { body: { contactGroup: { name: op.name } } },
      );
    }
    case "groups.rename": {
      return people(
        "Rename a contact group",
        ["contact-groups.update"],
        "PUT",
        op.group,
        {
          body: {
            contactGroup: {
              resourceName: op.group,
              name: op.name,
              etag: op.etag,
            },
            updateGroupFields: "name",
          },
        },
      );
    }
    case "groups.delete": {
      return people(
        "Delete a contact group",
        ["contact-groups.delete"],
        "DELETE",
        op.group + "?deleteContacts=false",
        { warning: "The contacts will be kept." },
      );
    }
    case "groups.members": {
      return people(
        op.change === "add"
          ? "Add contacts to a group"
          : "Remove contacts from a group",
        ["contact-groups.update"],
        "POST",
        op.group + "/members:modify",
        {
          body:
            op.change === "add"
              ? { resourceNamesToAdd: op.people }
              : { resourceNamesToRemove: op.people },
        },
      );
    }
  }
}

type CalendarOperation = Extract<
  WorkspaceOperation,
  { kind: `calendar.${string}` | `acl.${string}` }
>;
function isCalendarOperation(op: WorkspaceOperation): op is CalendarOperation {
  return op.kind.startsWith("calendar.") || op.kind.startsWith("acl.");
}
function calendarPlan(op: CalendarOperation): OperationPlan {
  switch (op.kind) {
    case "calendar.freeBusy": {
      return calendar(
        "Check calendar free and busy times",
        ["freebusy.query", "suggest_time"],
        "POST",
        "freeBusy",
        {
          body: {
            timeMin: op.timeMin,
            timeMax: op.timeMax,
            items: op.calendarIds.map((id) => {
              return { id };
            }),
          },
        },
      );
    }
    case "calendar.get": {
      return calendar(
        "Read calendar settings",
        ["calendars.read", "list_calendars"],
        "GET",
        "calendars/" + segment(op.calendarId),
      );
    }
    case "calendar.create": {
      return calendar(
        "Create a secondary calendar",
        ["calendars.write"],
        "POST",
        "calendars",
        { body: { summary: op.summary, timeZone: op.timeZone } },
      );
    }
    case "calendar.update": {
      return calendar(
        "Change calendar settings",
        ["calendars.write"],
        "PATCH",
        "calendars/" + segment(op.calendarId),
        { body: op.changes },
      );
    }
    case "calendar.delete": {
      return calendar(
        "Delete a secondary calendar",
        ["calendars.delete", "events.delete", "delete_event"],
        "DELETE",
        "calendars/" + segment(op.calendarId),
        {
          warning: "This permanently deletes the calendar and all its events.",
        },
      );
    }
    case "acl.list": {
      return calendar(
        "List calendar access rules",
        ["acl.read"],
        "GET",
        "calendars/" +
          segment(op.calendarId) +
          "/acl?" +
          page(op, "maxResults"),
      );
    }
    case "acl.add": {
      return calendar(
        "Grant calendar access",
        ["acl.write"],
        "POST",
        "calendars/" + segment(op.calendarId) + "/acl?sendNotifications=false",
        { body: { scope: op.scope, role: op.role } },
      );
    }
    case "acl.update": {
      return calendar(
        "Change calendar access",
        ["acl.write"],
        "PATCH",
        "calendars/" +
          segment(op.calendarId) +
          "/acl/" +
          segment(op.ruleId) +
          "?sendNotifications=false",
        { body: { role: op.role } },
      );
    }
    case "acl.delete": {
      return calendar(
        "Revoke calendar access",
        ["acl.delete"],
        "DELETE",
        "calendars/" + segment(op.calendarId) + "/acl/" + segment(op.ruleId),
      );
    }
  }
}

type DriveOperation = Extract<WorkspaceOperation, { kind: `drive.${string}` }>;
function isDriveOperation(op: WorkspaceOperation): op is DriveOperation {
  return op.kind.startsWith("drive.");
}
function drivePlan(op: DriveOperation): OperationPlan {
  switch (op.kind) {
    case "drive.restore": {
      return drive(
        "Restore a file from Drive trash",
        ["files.write", "files.delete", "update_file", "trash_file"],
        "PATCH",
        op.fileId + "?supportsAllDrives=true&fields=id,trashed",
        { body: { trashed: false } },
      );
    }
    case "drive.revoke": {
      return drive(
        "Revoke Drive access",
        ["files.share", "share_file"],
        "DELETE",
        op.fileId +
          "/permissions/" +
          op.permissionId +
          "?supportsAllDrives=true",
      );
    }
    case "drive.reduce": {
      return drive(
        "Reduce Drive access",
        ["files.share", "share_file", "get_file_permissions"],
        "PATCH",
        op.fileId +
          "/permissions/" +
          op.permissionId +
          "?supportsAllDrives=true",
        { body: { role: op.role } },
      );
    }
    case "drive.transfer": {
      return drive(
        "Transfer Drive ownership",
        ["files.share", "share_file", "get_file_permissions"],
        "PATCH",
        op.fileId +
          "/permissions/" +
          op.permissionId +
          "?transferOwnership=true",
        {
          body: { role: "owner" },
          warning:
            "You will lose ownership. Google may notify the recipient. This requires an existing user permission.",
        },
      );
    }
  }
}

type SheetsOperation = Extract<
  WorkspaceOperation,
  { kind: `sheets.${string}` }
>;
function sheetsPlan(op: SheetsOperation): OperationPlan {
  switch (op.kind) {
    case "sheets.metadata.get": {
      return sheets(
        "Read spreadsheet developer metadata",
        ["developer-metadata.read", "spreadsheets.read", "get_spreadsheet"],
        "GET",
        op.spreadsheetId + "/developerMetadata/" + op.metadataId,
      );
    }
    case "sheets.metadata.search": {
      return sheets(
        "Find spreadsheet developer metadata",
        ["developer-metadata.search", "spreadsheets.read", "get_spreadsheet"],
        "POST",
        op.spreadsheetId + "/developerMetadata:search",
        { body: { dataFilters: op.dataFilters } },
      );
    }
    case "sheets.getByDataFilter": {
      return sheets(
        "Read a filtered spreadsheet",
        [
          "spreadsheets.read-by-data-filter",
          "spreadsheets.read",
          "get_spreadsheet",
        ],
        "POST",
        op.spreadsheetId + ":getByDataFilter",
        {
          body: {
            dataFilters: op.dataFilters,
            includeGridData: op.includeGridData,
          },
        },
      );
    }
    case "sheets.values.batchGetByDataFilter": {
      return sheets(
        "Read matching cells",
        ["values.read-by-data-filter", "values.read", "get_values"],
        "POST",
        op.spreadsheetId + "/values:batchGetByDataFilter",
        { body: { dataFilters: op.dataFilters } },
      );
    }
    case "sheets.values.batchClearByDataFilter": {
      return sheets(
        "Clear matching cell values",
        ["values.clear", "batch_clear_values"],
        "POST",
        op.spreadsheetId + "/values:batchClearByDataFilter",
        {
          body: { dataFilters: op.dataFilters },
          warning:
            "This clears every range matching the filters when you approve.",
        },
      );
    }
    case "sheets.values.batchUpdateByDataFilter": {
      return sheets(
        "Update matching cell values",
        ["values.write", "update_values"],
        "POST",
        op.spreadsheetId + "/values:batchUpdateByDataFilter",
        {
          body: { valueInputOption: "RAW", data: op.data },
          warning:
            "This writes literal values to all matching ranges when you approve.",
        },
      );
    }
  }
}

// Pair the scope shown on the card with the exact endpoint and denial keys.
// No operation may select a different account, host or verb at approval time.
export function workspacePlan(op: WorkspaceOperation): OperationPlan {
  if (isContactsOperation(op)) {
    return contactsPlan(op);
  }
  if (isCalendarOperation(op)) {
    return calendarPlan(op);
  }
  if (isDriveOperation(op)) {
    return drivePlan(op);
  }
  return sheetsPlan(op);
}
const permissionSchema = object({
  id: string(),
  type: string(),
  role: string(),
  emailAddress: string().optional(),
});
async function matchesPermission(
  op: Extract<WorkspaceOperation, { kind: "drive.reduce" | "drive.transfer" }>,
  token: string,
  signal: AbortSignal,
) {
  const response = await fetch(
    driveApi +
      op.fileId +
      "/permissions/" +
      op.permissionId +
      "?supportsAllDrives=true&fields=id,type,role,emailAddress",
    {
      headers: { Authorization: "Bearer " + token },
      redirect: "manual",
      signal,
    },
  );
  if (!response.ok) {
    return false;
  }
  const result = await readBoundedResponseText(response, 8192, signal);
  const permission = permissionSchema.safeParse(
    result.kind === "text" ? safeJsonParse(result.text) : undefined,
  ).data;
  if (!permission || permission.id !== op.permissionId) {
    return false;
  }
  if (op.kind === "drive.transfer") {
    return (
      permission.type === "user" &&
      permission.role !== "owner" &&
      permission.emailAddress?.toLowerCase() === op.recipient.toLowerCase()
    );
  }
  return (
    permission.role === "writer" ||
    (permission.role === "commenter" && op.role === "reader")
  );
}

// Exactly one dispatch. Neither a rejected request nor a lost response
// authorizes a second attempt. Never return provider error bodies to a Run.
export async function executeWorkspaceOperation(
  op: WorkspaceOperation,
  token: string,
  parent: AbortSignal,
) {
  const signal = AbortSignal.any([parent, AbortSignal.timeout(30_000)]);
  if (
    (op.kind === "drive.reduce" || op.kind === "drive.transfer") &&
    !(await matchesPermission(op, token, signal))
  ) {
    return { kind: "permissionChanged" } as const;
  }
  const plan = workspacePlan(op);
  const response = await fetch(plan.url, {
    method: plan.method,
    headers: {
      Authorization: "Bearer " + token,
      ...(plan.body ? { "Content-Type": "application/json" } : {}),
    },
    body: plan.body ? JSON.stringify(plan.body) : undefined,
    redirect: "manual",
    signal,
  });
  if (!response.ok) {
    return {
      kind:
        response.status >= 400 &&
        response.status < 500 &&
        response.status !== 408
          ? "rejected"
          : "uncertain",
    } as const;
  }
  const result = await readBoundedResponseText(
    response,
    2 * 1024 * 1024,
    signal,
  );
  if (result.kind !== "text") {
    return { kind: "incomplete" } as const;
  }
  const content = result.text.trim();
  if (content && !safeJsonParse(content)) {
    return { kind: "incomplete" } as const;
  }
  return { kind: "success", content } as const;
}
