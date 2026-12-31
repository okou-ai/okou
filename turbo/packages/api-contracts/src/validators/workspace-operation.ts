import {
  array,
  boolean,
  discriminatedUnion,
  email,
  enum as zEnum,
  int,
  iso,
  literal,
  null as zNull,
  number,
  object,
  string,
  union,
  uuid,
  type infer as Infer,
} from "zod";

// Only operations missing from the official Workspace tools. Never accept a
// URL, HTTP verb, query string, untyped update mask or provider request body.
const text = string()
  .trim()
  .min(1)
  .max(512)
  .regex(/^[^\p{Cc}\p{Cf}\p{Cs}]+$/u);
const id = string().regex(/^[a-zA-Z0-9_-]{1,256}$/u);
const contact = string().regex(/^people\/[a-zA-Z0-9_-]{1,128}$/u);
const group = string().regex(/^contactGroups\/[a-zA-Z0-9_-]{1,128}$/u);
const page = {
  pageToken: text.optional(),
  pageSize: int().min(1).max(100).optional(),
};
const name = object({ givenName: text, familyName: text.optional() }).strict();
const fields = object({
  names: array(name).max(1).optional(),
  emailAddresses: array(object({ value: email().max(254) }).strict())
    .max(10)
    .optional(),
  phoneNumbers: array(object({ value: text }).strict())
    .max(10)
    .optional(),
  organizations: array(object({ name: text, title: text.optional() }).strict())
    .max(5)
    .optional(),
})
  .strict()
  .refine((values) => {
    return Object.keys(values).length > 0;
  });
const contacts = [
  object({ kind: literal("contacts.list"), ...page }).strict(),
  object({
    kind: literal("contacts.create"),
    fields: fields.refine((input) => {
      return Object.values(input).some((items) => {
        return items.length > 0;
      });
    }),
  }).strict(),
  object({
    kind: literal("contacts.update"),
    person: contact,
    sourceEtag: text,
    fields,
  }).strict(),
  object({ kind: literal("contacts.delete"), person: contact }).strict(),
  object({ kind: literal("groups.list"), ...page }).strict(),
  object({ kind: literal("groups.get"), group }).strict(),
  object({ kind: literal("groups.create"), name: text }).strict(),
  object({
    kind: literal("groups.rename"),
    group,
    name: text,
    etag: text,
  }).strict(),
  object({ kind: literal("groups.delete"), group }).strict(),
  object({
    kind: literal("groups.members"),
    group,
    change: zEnum(["add", "remove"]),
    people: array(contact).min(1).max(50),
  }).strict(),
] as const;

const calendarId = string()
  .regex(/^(?:primary|[A-Za-z0-9_+#.@-]{1,320})$/u)
  .refine((value) => {
    return value !== "." && value !== "..";
  });
const secondary = calendarId.refine((value) => {
  return value.toLowerCase() !== "primary";
});
const instant = iso.datetime({ offset: true });
const role = zEnum(["freeBusyReader", "reader", "writer"]);
const ruleId = string().regex(
  /^(?:(?:user|group|domain):[a-zA-Z0-9_.@+#-]{1,320}|default)$/u,
);
const calendar = [
  object({
    kind: literal("calendar.freeBusy"),
    calendarIds: array(calendarId).min(1).max(50),
    timeMin: instant,
    timeMax: instant,
  })
    .strict()
    .refine(({ timeMin, timeMax }) => {
      return Date.parse(timeMin) < Date.parse(timeMax);
    }),
  object({ kind: literal("calendar.get"), calendarId }).strict(),
  object({
    kind: literal("calendar.create"),
    summary: text,
    timeZone: text.optional(),
  }).strict(),
  object({
    kind: literal("calendar.update"),
    calendarId,
    changes: object({
      summary: text.optional(),
      description: text.optional(),
      timeZone: text.optional(),
      location: text.optional(),
    })
      .strict()
      .refine((data) => {
        return Object.keys(data).length > 0;
      }),
  }).strict(),
  object({ kind: literal("calendar.delete"), calendarId: secondary }).strict(),
  object({ kind: literal("acl.list"), calendarId, ...page }).strict(),
  object({
    kind: literal("acl.add"),
    calendarId,
    role,
    scope: object({
      type: zEnum(["user", "group"]),
      value: email().max(254),
    }).strict(),
  }).strict(),
  object({ kind: literal("acl.update"), calendarId, role, ruleId }).strict(),
  object({ kind: literal("acl.delete"), calendarId, ruleId }).strict(),
] as const;

const permission = { fileId: id, permissionId: id };
const drive = [
  object({ kind: literal("drive.revoke"), ...permission }).strict(),
  object({
    kind: literal("drive.reduce"),
    ...permission,
    role: zEnum(["reader", "commenter"]),
  }).strict(),
  object({
    kind: literal("drive.transfer"),
    ...permission,
    recipient: email().max(254),
  }).strict(),
  object({ kind: literal("drive.restore"), fileId: id }).strict(),
] as const;

const index = int().min(0).max(2147483647);
const gridRange = object({
  sheetId: index,
  startRowIndex: index.optional(),
  endRowIndex: index.optional(),
  startColumnIndex: index.optional(),
  endColumnIndex: index.optional(),
}).strict();
const metadata = object({
  developerMetadataLookup: object({
    metadataId: index.optional(),
    metadataKey: text.optional(),
    metadataValue: text.optional(),
    visibility: zEnum(["DOCUMENT", "PROJECT"]).optional(),
    locationType: zEnum(["ROW", "COLUMN", "SHEET", "SPREADSHEET"]).optional(),
  })
    .strict()
    .refine((lookup) => {
      return Object.keys(lookup).length > 0;
    }),
}).strict();
const filter = union([metadata, object({ gridRange }).strict()]);
const filters = {
  spreadsheetId: id,
  dataFilters: array(filter).min(1).max(20),
};
const cell = union([
  string()
    .max(2048)
    .regex(/^[^\p{Cf}\p{Cs}]*$/u)
    .refine((value) => {
      return !value.includes("\0");
    }),
  number(),
  boolean(),
  zNull(),
]);
const sheets = [
  object({
    kind: literal("sheets.metadata.get"),
    spreadsheetId: id,
    metadataId: index,
  }).strict(),
  object({
    kind: literal("sheets.metadata.search"),
    spreadsheetId: id,
    dataFilters: array(metadata).min(1).max(20),
  }).strict(),
  object({
    kind: literal("sheets.getByDataFilter"),
    ...filters,
    includeGridData: boolean().optional(),
  }).strict(),
  object({
    kind: literal("sheets.values.batchGetByDataFilter"),
    ...filters,
  }).strict(),
  object({
    kind: literal("sheets.values.batchClearByDataFilter"),
    ...filters,
  }).strict(),
  object({
    kind: literal("sheets.values.batchUpdateByDataFilter"),
    spreadsheetId: id,
    data: array(
      object({
        dataFilter: filter,
        values: array(array(cell).min(1).max(100)).min(1).max(100),
      }).strict(),
    )
      .min(1)
      .max(20),
  }).strict(),
] as const;

export const workspaceOperationSchema = discriminatedUnion("kind", [
  ...contacts,
  ...calendar,
  ...drive,
  ...sheets,
]).refine((op) => {
  const serialized = JSON.stringify(op);
  return new TextEncoder().encode(serialized).length <= 8192;
}, "Review one small operation at a time");
export type WorkspaceOperation = Infer<typeof workspaceOperationSchema>;
export const workspaceAction = object({
  actionType: literal("google.workspace"),
  arguments: object({
    connectionId: uuid(),
    operation: workspaceOperationSchema,
  }).strict(),
}).strict();

export const workspaceOAuthSchema = object({
  accountBinding: uuid(),
  connectorSlug: zEnum([
    "google-contacts",
    "google-calendar",
    "google-drive",
    "google-sheets",
  ]),
  intent: zEnum(["ready", "add", "reconnect"]),
  connectionId: uuid().optional(),
}).strict();
export type WorkspaceOAuth = Infer<typeof workspaceOAuthSchema>;
