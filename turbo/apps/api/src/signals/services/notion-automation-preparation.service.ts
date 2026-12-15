import { accept, HttpStatusError } from "@okouai/connectors/accept";
import {
  notionChildPageCreatedEventConfigSchema,
  notionDatabaseItemCreatedEventConfigSchema,
  notionPageContentUpdatedEventConfigSchema,
  type NotionAutomationEventConfig,
  type NotionChildPageCreatedEventCreateConfig,
  type NotionDatabaseItemCreatedEventCreateConfig,
  type NotionDataSourceReference,
  type NotionPageContentUpdatedEventCreateConfig,
  type NotionPageReference,
} from "@okouai/api-contracts/contracts/workflows";
import { BRAND_PRESENTATION } from "@okouai/core/brand-presentation";
import { command } from "ccstate";
import {
  array,
  boolean,
  iso,
  literal,
  object,
  record,
  string,
  union,
  uuid,
  unknown as zUnknown,
  url as zUrl,
  type infer as zInfer,
  type ZodType,
} from "zod";

import { resolveNotionCredentialAccess$ } from "./automation-connector-access.service";
import { settle, safeJsonParse, safeUrlParse, tapError } from "../utils";

const NOTION_API_BASE = "https://api.notion.com/v1";

const NOTION_VERSION = "2026-03-11";

const notionPageParentSchema = union([
  object({ type: literal("page_id"), page_id: uuid() }),
  object({
    type: literal("data_source_id"),
    data_source_id: uuid(),
    database_id: uuid().optional(),
  }),
  object({ type: literal("database_id"), database_id: uuid() }),
  object({ type: literal("block_id"), block_id: uuid() }),
  object({ type: literal("workspace") }).passthrough(),
]);

const notionPageResponseSchema = object({
  object: literal("page"),
  id: uuid(),
  created_time: iso.datetime().optional(),
  last_edited_time: iso.datetime().optional(),
  archived: boolean().optional(),
  in_trash: boolean().optional(),
  url: zUrl().optional(),
  parent: notionPageParentSchema,
  properties: record(string(), zUnknown()).optional(),
}).passthrough();

const notionDataSourceResponseSchema = object({
  object: literal("data_source"),
  id: uuid(),
  name: string().nullable().optional(),
  url: zUrl().optional(),
  parent: object({
    type: literal("database_id"),
    database_id: uuid(),
  }).passthrough(),
}).passthrough();

const notionDatabaseResponseSchema = object({
  object: literal("database"),
  id: uuid(),
  url: zUrl().optional(),
  title: array(
    object({
      plain_text: string().optional(),
    }).passthrough(),
  ).default([]),
  data_sources: array(
    object({
      id: uuid(),
      name: string().nullable().optional(),
    }).passthrough(),
  ).default([]),
}).passthrough();

export type NotionPageResponse = zInfer<typeof notionPageResponseSchema>;

type NotionDataSourceResponse = zInfer<typeof notionDataSourceResponseSchema>;

type NotionDatabaseResponse = zInfer<typeof notionDatabaseResponseSchema>;

type NotionFetchResult<T> =
  | { readonly kind: "ok"; readonly value: T }
  | { readonly kind: "not_found" }
  | { readonly kind: "unauthorized" }
  | {
      readonly kind: "transient_error";
      readonly status: number | null;
      readonly message: string;
    };

export type NotionAutomationEventType =
  | "notion-child-page-created"
  | "notion-database-item-created"
  | "notion-page-content-updated";

export function normalizeNotionUuid(value: string): string | null {
  const compact = value.replaceAll("-", "").toLowerCase();
  if (!/^[0-9a-f]{32}$/.test(compact)) {
    return null;
  }
  return [
    compact.slice(0, 8),
    compact.slice(8, 12),
    compact.slice(12, 16),
    compact.slice(16, 20),
    compact.slice(20),
  ].join("-");
}

function parseStandardNotionUrlId(value: string): string | null {
  const url = safeUrlParse(value.trim());
  if (!url) {
    return null;
  }
  if (url.protocol !== "https:") {
    return null;
  }
  if (url.hostname !== "notion.so" && url.hostname !== "www.notion.so") {
    return null;
  }

  const path = url.pathname.replace(/\/+$/, "");
  const match = path.match(
    /([0-9a-fA-F]{32}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})$/,
  );
  return match ? normalizeNotionUuid(match[1]!) : null;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export function notionTitleFromProperties(
  properties: Record<string, unknown> | undefined,
): string | null {
  for (const property of Object.values(properties ?? {})) {
    if (!isRecord(property) || property.type !== "title") {
      continue;
    }
    const titleItems = property.title;
    if (!Array.isArray(titleItems)) {
      continue;
    }
    const title = titleItems
      .flatMap((item) => {
        if (!isRecord(item)) {
          return [];
        }
        const plainText = item.plain_text;
        return typeof plainText === "string" ? [plainText] : [];
      })
      .join("")
      .trim();
    if (title.length > 0) {
      return title;
    }
  }
  return null;
}

export function notionPageReference(
  page: NotionPageResponse,
  rawUrl?: string,
): NotionPageReference {
  return {
    id: page.id,
    url: page.url ?? rawUrl ?? `https://www.notion.so/${page.id}`,
    title: notionTitleFromProperties(page.properties),
    ...(rawUrl ? { rawUrl } : {}),
  };
}

function notionDatabaseTitle(database: NotionDatabaseResponse): string | null {
  const title = database.title
    .map((item) => {
      return item.plain_text ?? "";
    })
    .join("")
    .trim();
  return title.length > 0 ? title : null;
}

export function notionDataSourceReference(args: {
  readonly dataSource: NotionDataSourceResponse;
  readonly title: string | null;
  readonly rawUrl?: string;
}): NotionDataSourceReference {
  return {
    id: args.dataSource.id,
    url:
      args.dataSource.url ??
      args.rawUrl ??
      `https://www.notion.so/${args.dataSource.id}`,
    title: args.title,
    ...(args.rawUrl ? { rawUrl: args.rawUrl } : {}),
  };
}

export function pageIsUsable(page: NotionPageResponse): boolean {
  return page.archived !== true && page.in_trash !== true;
}

export function notionPageParentDataSourceId(page: NotionPageResponse) {
  return page.parent.type === "data_source_id"
    ? page.parent.data_source_id
    : null;
}

async function notionFetchJson<T>(
  schema: ZodType<T>,
  accessToken: string,
  url: string,
  signal: AbortSignal,
): Promise<NotionFetchResult<T>> {
  const fetched = await settle(
    accept(
      fetch(url, {
        method: "GET",
        headers: {
          Authorization: `Bearer ${accessToken}`,
          "Notion-Version": NOTION_VERSION,
        },
      }),
      [200, 401, 403, 404],
    ),
  );
  signal.throwIfAborted();
  if (!fetched.ok) {
    if (fetched.error instanceof HttpStatusError) {
      return {
        kind: "transient_error",
        status: fetched.error.status,
        message: await fetched.error.response.text(),
      };
    }
    return {
      kind: "transient_error",
      status: null,
      message: "Failed to reach Notion API",
    };
  }
  const response = fetched.value;
  if (response.status === 401) {
    return { kind: "unauthorized" };
  }
  if (response.status === 403 || response.status === 404) {
    return { kind: "not_found" };
  }

  const responseText = await tapError(response.text());
  signal.throwIfAborted();
  const json = safeJsonParse(responseText ?? "");
  if (json === undefined) {
    return {
      kind: "transient_error",
      status: response.status,
      message: "Failed to parse Notion API response",
    };
  }
  const parsed = schema.safeParse(json);
  if (!parsed.success) {
    return {
      kind: "transient_error",
      status: response.status,
      message: "Unexpected Notion API response",
    };
  }
  return { kind: "ok", value: parsed.data };
}

export async function retrieveNotionPage(
  args: {
    readonly accessToken: string;
    readonly pageId: string;
  },
  signal: AbortSignal,
): Promise<NotionFetchResult<NotionPageResponse>> {
  return await notionFetchJson(
    notionPageResponseSchema,
    args.accessToken,
    `${NOTION_API_BASE}/pages/${args.pageId}`,
    signal,
  );
}

export async function retrieveNotionDataSource(
  args: {
    readonly accessToken: string;
    readonly dataSourceId: string;
  },
  signal: AbortSignal,
): Promise<NotionFetchResult<NotionDataSourceResponse>> {
  return await notionFetchJson(
    notionDataSourceResponseSchema,
    args.accessToken,
    `${NOTION_API_BASE}/data_sources/${args.dataSourceId}`,
    signal,
  );
}

async function retrieveNotionDatabase(
  args: {
    readonly accessToken: string;
    readonly databaseId: string;
  },
  signal: AbortSignal,
): Promise<NotionFetchResult<NotionDatabaseResponse>> {
  return await notionFetchJson(
    notionDatabaseResponseSchema,
    args.accessToken,
    `${NOTION_API_BASE}/databases/${args.databaseId}`,
    signal,
  );
}

type NotionCreateEventConfig =
  | NotionChildPageCreatedEventCreateConfig
  | NotionDatabaseItemCreatedEventCreateConfig
  | NotionPageContentUpdatedEventCreateConfig;

type NotionPrepareFailure = {
  readonly kind: "bad-request";
  readonly message: string;
};

type NotionOwnerTarget = {
  readonly orgId: string;
  readonly userId: string;
  readonly connectorId: string;
};

function mapNotionFetchFailure(
  result: Exclude<NotionFetchResult<unknown>, { readonly kind: "ok" }>,
  resource: "page" | "database",
): NotionPrepareFailure {
  return {
    kind: "bad-request",
    message:
      result.kind === "not_found" || result.kind === "unauthorized"
        ? `${BRAND_PRESENTATION.assistantName} cannot access this Notion ${resource}`
        : `Failed to validate Notion ${resource} URL`,
  };
}

const prepareNotionPageReference$ = command(
  async (
    { set },
    args: NotionOwnerTarget & { readonly pageUrl: string },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly kind: "ok";
        readonly connectorId: string;
        readonly page: NotionPageReference;
      }
    | NotionPrepareFailure
  > => {
    const pageId = parseStandardNotionUrlId(args.pageUrl);
    if (!pageId) {
      return {
        kind: "bad-request",
        message: "Enter a standard notion.so page URL",
      };
    }
    const accessResult = await set(
      resolveNotionCredentialAccess$,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (accessResult.kind !== "ok") {
      return { kind: "bad-request", message: accessResult.message };
    }
    const pageResult = await retrieveNotionPage(
      { accessToken: accessResult.access.accessToken, pageId },
      signal,
    );
    signal.throwIfAborted();
    if (pageResult.kind !== "ok") {
      return mapNotionFetchFailure(pageResult, "page");
    }
    if (!pageIsUsable(pageResult.value)) {
      return {
        kind: "bad-request",
        message: "Notion page is archived or in trash",
      };
    }
    return {
      kind: "ok",
      connectorId: accessResult.access.connectorId,
      page: notionPageReference(pageResult.value, args.pageUrl),
    };
  },
);

const prepareNotionDataSourceReference$ = command(
  async (
    { set },
    args: NotionOwnerTarget & { readonly databaseUrl: string },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly kind: "ok";
        readonly connectorId: string;
        readonly dataSource: NotionDataSourceReference;
      }
    | NotionPrepareFailure
  > => {
    const notionId = parseStandardNotionUrlId(args.databaseUrl);
    if (!notionId) {
      return {
        kind: "bad-request",
        message: "Enter a standard notion.so database URL",
      };
    }
    const accessResult = await set(
      resolveNotionCredentialAccess$,
      args,
      signal,
    );
    signal.throwIfAborted();
    if (accessResult.kind !== "ok") {
      return { kind: "bad-request", message: accessResult.message };
    }
    const { accessToken, connectorId } = accessResult.access;
    const databaseResult = await retrieveNotionDatabase(
      { accessToken, databaseId: notionId },
      signal,
    );
    signal.throwIfAborted();
    if (databaseResult.kind === "transient_error") {
      return mapNotionFetchFailure(databaseResult, "database");
    }
    let dataSourceId = notionId;
    let firstDataSourceName: string | null = null;
    let databaseTitle: string | null = null;
    if (databaseResult.kind === "ok") {
      const [firstDataSource] = databaseResult.value.data_sources;
      if (!firstDataSource) {
        return {
          kind: "bad-request",
          message: "Notion database does not expose a data source",
        };
      }
      dataSourceId = firstDataSource.id;
      firstDataSourceName = firstDataSource.name ?? null;
      databaseTitle = notionDatabaseTitle(databaseResult.value);
    }
    const dataSourceResult = await retrieveNotionDataSource(
      { accessToken, dataSourceId },
      signal,
    );
    signal.throwIfAborted();
    if (dataSourceResult.kind !== "ok") {
      return mapNotionFetchFailure(dataSourceResult, "database");
    }
    return {
      kind: "ok",
      connectorId,
      dataSource: notionDataSourceReference({
        dataSource: dataSourceResult.value,
        title:
          firstDataSourceName ?? dataSourceResult.value.name ?? databaseTitle,
        rawUrl: args.databaseUrl,
      }),
    };
  },
);

export const prepareNotionEventConfigForPersist$ = command(
  async (
    { set },
    args: NotionOwnerTarget & {
      readonly eventConfig: NotionCreateEventConfig;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly kind: "ok";
        readonly eventConfig: NotionAutomationEventConfig;
      }
    | NotionPrepareFailure
  > => {
    const owner = {
      orgId: args.orgId,
      userId: args.userId,
      connectorId: args.connectorId,
    };
    const { eventConfig } = args;
    if (eventConfig.event === "child_page_created") {
      const resolved = await set(
        prepareNotionPageReference$,
        { ...owner, pageUrl: eventConfig.parentPageUrl },
        signal,
      );
      return resolved.kind !== "ok"
        ? resolved
        : {
            kind: "ok",
            eventConfig: {
              provider: "notion",
              event: "child_page_created",
              connectorId: resolved.connectorId,
              parentPage: resolved.page,
            },
          };
    }
    if (eventConfig.event === "database_item_created") {
      const resolved = await set(
        prepareNotionDataSourceReference$,
        { ...owner, databaseUrl: eventConfig.databaseUrl },
        signal,
      );
      return resolved.kind !== "ok"
        ? resolved
        : {
            kind: "ok",
            eventConfig: {
              provider: "notion",
              event: "database_item_created",
              connectorId: resolved.connectorId,
              dataSource: resolved.dataSource,
            },
          };
    }
    if (eventConfig.pageUrl !== undefined) {
      const resolved = await set(
        prepareNotionPageReference$,
        { ...owner, pageUrl: eventConfig.pageUrl },
        signal,
      );
      return resolved.kind !== "ok"
        ? resolved
        : {
            kind: "ok",
            eventConfig: {
              provider: "notion",
              event: "page_content_updated",
              connectorId: resolved.connectorId,
              scope: { type: "page", page: resolved.page },
            },
          };
    }
    if (eventConfig.databaseUrl === undefined) {
      return {
        kind: "bad-request",
        message: "Provide exactly one of pageUrl or databaseUrl",
      };
    }
    const resolved = await set(
      prepareNotionDataSourceReference$,
      { ...owner, databaseUrl: eventConfig.databaseUrl },
      signal,
    );
    return resolved.kind !== "ok"
      ? resolved
      : {
          kind: "ok",
          eventConfig: {
            provider: "notion",
            event: "page_content_updated",
            connectorId: resolved.connectorId,
            scope: { type: "data_source", dataSource: resolved.dataSource },
          },
        };
  },
);

const NOTION_RESOURCE_VALIDATION_UNAVAILABLE = {
  kind: "provider-unavailable",
  message: "Failed to validate the Notion automation resource",
} as const;

const NOTION_WEBHOOK_OUTSIDE_DATA_SOURCE = {
  kind: "scope-mismatch",
  message: "Notion could not confirm that the page belongs to the data source",
} as const;

async function validateNotionEventPageDataSource(
  args: {
    readonly accessToken: string;
    readonly pageId: string;
    readonly dataSourceId: string;
  },
  signal: AbortSignal,
) {
  const page = await retrieveNotionPage(args, signal);
  signal.throwIfAborted();
  if (page.kind === "transient_error") {
    return NOTION_RESOURCE_VALIDATION_UNAVAILABLE;
  }
  return page.kind === "ok" &&
    notionPageParentDataSourceId(page.value) === args.dataSourceId
    ? null
    : NOTION_WEBHOOK_OUTSIDE_DATA_SOURCE;
}

function notionValidationResource(
  eventType: NotionAutomationEventType,
  eventConfig: unknown,
  connectorId: string,
):
  | { readonly kind: "page"; readonly id: string }
  | {
      readonly kind: "data_source";
      readonly id: string;
      readonly verifyPageParent: boolean;
    }
  | null {
  if (eventType === "notion-child-page-created") {
    const parsed =
      notionChildPageCreatedEventConfigSchema.safeParse(eventConfig);
    return parsed.success && parsed.data.connectorId === connectorId
      ? { kind: "page", id: parsed.data.parentPage.id }
      : null;
  }
  if (eventType === "notion-database-item-created") {
    const parsed =
      notionDatabaseItemCreatedEventConfigSchema.safeParse(eventConfig);
    return parsed.success && parsed.data.connectorId === connectorId
      ? {
          kind: "data_source",
          id: parsed.data.dataSource.id,
          verifyPageParent: false,
        }
      : null;
  }
  const parsed =
    notionPageContentUpdatedEventConfigSchema.safeParse(eventConfig);
  if (!parsed.success || parsed.data.connectorId !== connectorId) {
    return null;
  }
  return parsed.data.scope.type === "page"
    ? { kind: "page", id: parsed.data.scope.page.id }
    : {
        kind: "data_source",
        id: parsed.data.scope.dataSource.id,
        verifyPageParent: true,
      };
}

export const validateNotionEventConfigForConnector$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly connectorId: string;
      readonly eventType: NotionAutomationEventType;
      readonly eventConfig: unknown;
      readonly dataSourcePageId?: string;
    },
    signal: AbortSignal,
  ): Promise<
    | { readonly kind: "ok" }
    | { readonly kind: "bad-request"; readonly message: string }
    | typeof NOTION_RESOURCE_VALIDATION_UNAVAILABLE
    | typeof NOTION_WEBHOOK_OUTSIDE_DATA_SOURCE
  > => {
    const { orgId, userId, connectorId } = args;
    const accessResult = await set(
      resolveNotionCredentialAccess$,
      { orgId, userId, connectorId },
      signal,
    );
    signal.throwIfAborted();
    if (accessResult.kind !== "ok") {
      return args.dataSourcePageId === undefined
        ? { kind: "bad-request", message: accessResult.message }
        : NOTION_WEBHOOK_OUTSIDE_DATA_SOURCE;
    }
    const resource = notionValidationResource(
      args.eventType,
      args.eventConfig,
      connectorId,
    );
    if (resource === null) {
      return {
        kind: "bad-request",
        message: "Notion automation account projection is out of date",
      };
    }
    const { accessToken } = accessResult.access;
    if (
      resource.kind === "data_source" &&
      resource.verifyPageParent &&
      args.dataSourcePageId !== undefined
    ) {
      const mismatch = await validateNotionEventPageDataSource(
        {
          accessToken,
          pageId: args.dataSourcePageId,
          dataSourceId: resource.id,
        },
        signal,
      );
      if (mismatch !== null) {
        return mismatch;
      }
    }
    const resourceResult: NotionFetchResult<
      NotionPageResponse | NotionDataSourceResponse
    > =
      resource.kind === "page"
        ? await retrieveNotionPage({ accessToken, pageId: resource.id }, signal)
        : await retrieveNotionDataSource(
            { accessToken, dataSourceId: resource.id },
            signal,
          );
    signal.throwIfAborted();
    if (
      resourceResult.kind === "ok" &&
      (resourceResult.value.object !== "page" ||
        pageIsUsable(resourceResult.value))
    ) {
      return { kind: "ok" };
    }
    if (resourceResult.kind === "transient_error") {
      return NOTION_RESOURCE_VALIDATION_UNAVAILABLE;
    }
    return {
      kind: "bad-request",
      message:
        "The selected Notion account cannot access the automation resource",
    };
  },
);
