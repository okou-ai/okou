import {
  runActivitySchema,
  runDiagnosticsSchema,
  runnerActivityEntriesSchema,
} from "../validators/run-diagnostics";
import {
  array,
  boolean,
  json,
  strictObject,
  literal,
  number,
  object,
  record,
  string,
  union,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { connectorSlugSchema } from "./connector-identity";
import { apiErrorSchema } from "./errors";
import {
  customConnectorNetworkIntentSchema,
  customConnectorNetworkRequestSchema,
} from "../validators/custom-connector-network";
import { runFailureReasonTokenSchema } from "./run-failure-reasons";
import { secretConnectorMetadataMapSchema } from "./runners";
import { eventSequenceNumberSchema, runStorageOutputSchema } from "./runs";
import { presignedUploadSchema, storageManifestFilesSchema } from "./storages";
import {
  X_RESOURCE_USAGE_MAX_IDS,
  xResourceUsageEventSchema,
} from "./x-resource-usage";

const c = initContract();

const thirdPartyWebhookErrorSchema = object({ error: string() });
const thirdPartyWebhookOkSchema = union([
  string(),
  object({ message: literal("pong") }),
]);

/**
 * Clerk third-party webhook contract for /api/webhooks/clerk.
 */
export const webhookClerkContract = c.router({
  post: {
    method: "POST",
    path: "/api/webhooks/clerk",
    body: c.type<string>(),
    responses: {
      200: thirdPartyWebhookOkSchema,
      401: thirdPartyWebhookErrorSchema,
      503: thirdPartyWebhookErrorSchema,
    },
    summary: "Handle Clerk organization and user webhooks",
  },
});

/**
 * GitHub App third-party webhook contract for /api/webhooks/github.
 */
export const webhookGithubContract = c.router({
  post: {
    method: "POST",
    path: "/api/webhooks/github",
    body: c.type<string>(),
    responses: {
      200: thirdPartyWebhookOkSchema,
      400: thirdPartyWebhookErrorSchema,
      401: thirdPartyWebhookErrorSchema,
      503: thirdPartyWebhookErrorSchema,
    },
    summary: "Handle GitHub App webhooks",
  },
});

/**
 * Stripe third-party webhook contract for /api/webhooks/stripe.
 */
export const webhookStripeContract = c.router({
  post: {
    method: "POST",
    path: "/api/webhooks/stripe",
    body: c.type<string>(),
    responses: {
      200: thirdPartyWebhookOkSchema,
      401: thirdPartyWebhookErrorSchema,
      503: thirdPartyWebhookErrorSchema,
    },
    summary: "Handle Stripe billing webhooks",
  },
});

// Connect account notifications keep their configured URL and signing secret.
export const webhookStripeConnectContract = c.router({
  post: {
    method: "POST",
    path: "/api/webhooks/stripe-automation-events",
    body: c.type<string>(),
    responses: {
      200: thirdPartyWebhookOkSchema,
      400: thirdPartyWebhookErrorSchema,
      401: thirdPartyWebhookErrorSchema,
      500: thirdPartyWebhookErrorSchema,
      503: thirdPartyWebhookErrorSchema,
    },
    summary: "Handle Stripe Connect account notifications",
  },
});

const gmailWebhookResponseSchema = object({
  success: literal(true),
  watchStates: number(),
  dispatched: number(),
  duplicates: number(),
});

const googleCalendarWebhookResponseSchema = object({
  success: literal(true),
  watchStates: number(),
  dispatched: number(),
  duplicates: number(),
});

const googleFormsWebhookResponseSchema = object({
  success: literal(true),
  watchStates: number(),
  dispatched: number(),
  duplicates: number(),
});

const googleWorkspaceEventsWebhookResponseSchema = object({
  success: literal(true),
  watchStates: number(),
  dispatched: number(),
  duplicates: number(),
});

const notionWebhookResponseSchema = object({
  success: literal(true),
  kind: zEnum(["verification", "event"]),
  pending: number(),
  refreshed: number(),
  duplicates: number(),
});

const workflowAutomationWebhookResponseSchema = object({
  success: literal(true),
  duplicate: boolean(),
  runId: uuid().optional(),
});

/**
 * Gmail Pub/Sub push webhook contract for /api/webhooks/gmail.
 */
export const webhookGmailContract = c.router({
  post: {
    method: "POST",
    path: "/api/webhooks/gmail",
    body: c.type<string>(),
    responses: {
      200: gmailWebhookResponseSchema,
      400: thirdPartyWebhookErrorSchema,
      401: thirdPartyWebhookErrorSchema,
      429: thirdPartyWebhookErrorSchema,
      503: thirdPartyWebhookErrorSchema,
    },
    summary: "Handle Gmail Pub/Sub push notifications",
  },
});

/**
 * Google Forms Pub/Sub push webhook contract.
 */
export const webhookGoogleFormsContract = c.router({
  post: {
    method: "POST",
    path: "/api/webhooks/google-forms",
    body: c.type<string>(),
    responses: {
      200: googleFormsWebhookResponseSchema,
      400: thirdPartyWebhookErrorSchema,
      401: thirdPartyWebhookErrorSchema,
      429: thirdPartyWebhookErrorSchema,
      503: thirdPartyWebhookErrorSchema,
    },
    summary: "Handle Google Forms Pub/Sub push notifications",
  },
});

/**
 * Google Calendar push webhook contract for /api/webhooks/google-calendar.
 */
export const webhookGoogleCalendarContract = c.router({
  post: {
    method: "POST",
    path: "/api/webhooks/google-calendar",
    body: c.type<string>(),
    responses: {
      200: googleCalendarWebhookResponseSchema,
      400: thirdPartyWebhookErrorSchema,
      401: thirdPartyWebhookErrorSchema,
      429: thirdPartyWebhookErrorSchema,
      503: thirdPartyWebhookErrorSchema,
    },
    summary: "Handle Google Calendar push notifications",
  },
});

/**
 * Google Workspace Events Pub/Sub push webhook contract for
 * /api/webhooks/google-workspace-events.
 */
export const webhookGoogleWorkspaceEventsContract = c.router({
  post: {
    method: "POST",
    path: "/api/webhooks/google-workspace-events",
    body: c.type<string>(),
    responses: {
      200: googleWorkspaceEventsWebhookResponseSchema,
      400: thirdPartyWebhookErrorSchema,
      401: thirdPartyWebhookErrorSchema,
      429: thirdPartyWebhookErrorSchema,
      503: thirdPartyWebhookErrorSchema,
    },
    summary: "Handle Google Workspace Events Pub/Sub push notifications",
  },
});

/**
 * Notion webhook contract for /api/webhooks/notion.
 */
export const webhookNotionContract = c.router({
  post: {
    method: "POST",
    path: "/api/webhooks/notion",
    body: c.type<string>(),
    responses: {
      200: notionWebhookResponseSchema,
      400: thirdPartyWebhookErrorSchema,
      401: thirdPartyWebhookErrorSchema,
      503: thirdPartyWebhookErrorSchema,
    },
    summary: "Handle Notion webhook events",
  },
});

const workflowAutomationWebhookPostRoute = {
  method: "POST" as const,
  pathParams: object({
    token: string().min(1),
  }),
  body: c.type<string>(),
  responses: {
    200: workflowAutomationWebhookResponseSchema,
    400: thirdPartyWebhookErrorSchema,
    401: thirdPartyWebhookErrorSchema,
    404: thirdPartyWebhookErrorSchema,
    413: thirdPartyWebhookErrorSchema,
    429: thirdPartyWebhookErrorSchema,
    500: thirdPartyWebhookErrorSchema,
  },
};

/**
 * Workflow automation inbound webhook contract for
 * /api/webhooks/workflow-automations/:token.
 */
export const webhookWorkflowAutomationContract = c.router({
  post: {
    ...workflowAutomationWebhookPostRoute,
    path: "/api/webhooks/workflow-automations/:token",
    summary: "Handle inbound workflow automation webhooks",
  },
});

export const webhookBuiltInGenerationFalContract = c.router({
  post: {
    method: "POST",
    path: "/api/webhooks/built-in-generations/fal/:generationId",
    pathParams: object({
      generationId: uuid(),
    }),
    query: object({
      token: string().min(1),
      visualKey: string().min(1).optional(),
    }),
    body: c.type<string>(),
    responses: {
      200: thirdPartyWebhookOkSchema,
      400: thirdPartyWebhookErrorSchema,
      401: thirdPartyWebhookErrorSchema,
      503: thirdPartyWebhookErrorSchema,
    },
    summary: "Handle fal built-in generation webhooks",
  },
});

const storageOutputsSchema = array(runStorageOutputSchema);

const runCompletionMetadataSchema = object({
  // Versions of the run's authorized writeback mounts after publication.
  storageOutputs: storageOutputsSchema.optional(),
}).strict();

const webhookCompleteBodySchema = object({
  finalActivityFollows: boolean().optional(),
  diagnostics: runDiagnosticsSchema.optional(),
  runId: string().min(1, "runId is required"),
  exitCode: number(),
  error: string().optional(),
  failureReason: runFailureReasonTokenSchema.optional(),
  lastEventSequence: eventSequenceNumberSchema.optional(),
  // Sandbox id the run executed against, still sent by runners. Optional
  // because a run that fails before sandbox creation has no sandbox. The API
  // accepts it for runner compatibility and does not store it.
  sandboxId: string().max(255).optional(),
  completion: runCompletionMetadataSchema.optional(),
});

/**
 * Agent event schema for webhook events
 * Note: Claude Code JSONL events have varying structures with different fields
 * depending on the event type (system, assistant, user, result, etc.)
 * We require `type` and `sequenceNumber`, and allow any other fields to pass through
 */
const agentEventSchema = object({
  type: string(),
  sequenceNumber: eventSequenceNumberSchema,
}).passthrough();

const webhookSessionOutputBodySchema = object({
  runId: uuid(),
  threadId: uuid(),
  runEventId: string().min(1).max(512),
  chunkIndex: number().int().nonnegative().max(4_294_967_295),
  delta: string().min(1).max(4096),
}).strict();

const webhookEventsBodySchema = object({
  runId: string().min(1, "runId is required"),
  events: array(agentEventSchema).min(1, "events array cannot be empty"),
});

const firewallAuthErrorSchema = object({
  error: object({
    message: string(),
    code: string(),
    connectors: array(string()).optional(),
    failureReason: zEnum([
      "upstream_provider",
      "reconnect_required",
    ]).optional(),
  }),
});

const firewallAwsSigv4AuthSchema = object({
  accessKeyId: string().min(1),
  secretAccessKey: string().min(1),
  sessionToken: string().min(1).optional(),
}).strict();

// Ordinary credential requests identify the endpoint only. A saved provider
// answer must be bound to the exact continuation buffered by the host.
const firewallMcpRequestSchema = strictObject({
  endpoint: string().min(1),
  confirmation: strictObject({
    name: string().min(1).max(128),
    arguments: record(string(), json()),
    confirmationId: uuid(),
    inputResponses: record(string(), json()),
    requestState: string().optional(),
  }).optional(),
});
export type FirewallMcpRequest = zInfer<typeof firewallMcpRequestSchema>;
const firewallAuthResponseSchema = object({
  mcpAdmitted: literal(true).optional(),
  networkAdmission: customConnectorNetworkIntentSchema.optional(),
  headers: record(string(), string()),
  base: string().optional(),
  query: record(string(), string()).optional(),
  awsSigv4: firewallAwsSigv4AuthSchema.optional(),
  // Effective expiry as Unix seconds: refreshable token expiry minus the API's
  // refresh buffer, capped by other authorization limits such as credit leases.
  // Remaining lifetime must be positive; null is non-expiring only for non-billable auth.
  expiresAt: number().nullable(),
  resolvedSecrets: array(string()),
  refreshedConnectors: array(string()),
  refreshedSecrets: array(string()),
});

const matchedFirewallAuthContextSchema = object({
  name: string().min(1),
  apiId: string().min(1),
  base: string().min(1).optional(),
  connectorSlug: connectorSlugSchema.optional(),
  customConnectorId: uuid().optional(),
  sourceId: uuid().optional(),
  routingVariables: record(string(), string()),
}).refine(
  (context) => {
    return (
      Number(context.connectorSlug !== undefined) +
        Number(context.customConnectorId !== undefined) ===
      1
    );
  },
  { message: "Matched firewall must identify exactly one connector" },
);

export const webhookFirewallAuthContract = c.router({
  /**
   * POST /api/webhooks/run/firewall/auth
   * Resolve firewall auth templates and refresh access tokens on demand.
   */
  resolve: {
    method: "POST",
    path: "/api/webhooks/run/firewall/auth",
    headers: authHeadersSchema,
    body: object({
      authHeaders: record(string(), string()),
      authBase: string().optional(),
      authQuery: record(string(), string()).optional(),
      authAwsSigv4: firewallAwsSigv4AuthSchema.optional(),
      // Maps firewall auth secret env aliases (the `NAME` in `${{ secrets.NAME }}`)
      // to the connector or provider owner that can refresh/resolve access.
      secretConnectorMap: record(string(), string()).optional(),
      // Same keys as secretConnectorMap; adds source details when the owner
      // alone is not enough to locate access storage.
      secretConnectorMetadataMap: secretConnectorMetadataMapSchema.optional(),
      vars: record(string(), string()).optional(),
      // Stable matched-firewall identity plus exact routing inputs.
      // Inline and model-provider firewalls do not identify a connector.
      matchedFirewall: matchedFirewallAuthContextSchema.optional(),
      mcpRequest: firewallMcpRequestSchema.optional(),
      // Set by mitm from billableFirewalls. Server uses this only to bound
      // auth cache lifetime by the current credit authorization lease.
      firewallBillable: boolean().optional(),
      dataRouterReceipts: literal(true).optional(),
      forceRefresh: boolean().optional(),
      networkAdmission: literal(true).optional(),
      networkRequest: customConnectorNetworkRequestSchema.optional(),
      // Capability carried by app-auth requests, never a network result cache.
      networkIntent: customConnectorNetworkIntentSchema.optional(),
    }),
    responses: {
      200: firewallAuthResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      402: apiErrorSchema,
      403: apiErrorSchema,
      424: firewallAuthErrorSchema,
      502: firewallAuthErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Resolve firewall auth templates",
  },
});

/**
 * Best-effort Sandbox session output contract.
 *
 * The sandbox token, rather than body fields, supplies the user and
 * organization that own the realtime channel. The thread ID is only a client
 * display hint inside that run-scoped channel. This path never enters durable
 * event ingestion.
 */
export const webhookSessionOutputContract = c.router({
  send: {
    method: "POST",
    path: "/api/webhooks/run/session-output",
    headers: authHeadersSchema,
    body: webhookSessionOutputBodySchema,
    responses: {
      204: c.noBody(),
      400: apiErrorSchema,
      401: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Publish transient session output from sandbox",
  },
});

/**
 * Webhook events contract for /api/webhooks/run/events
 */
export const webhookEventsContract = c.router({
  /**
   * POST /api/webhooks/run/events
   * Receive agent events from sandbox
   */
  send: {
    method: "POST",
    path: "/api/webhooks/run/events",
    headers: authHeadersSchema,
    body: webhookEventsBodySchema,
    responses: {
      200: object({
        received: number(),
        firstSequence: number(),
        lastSequence: number(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Receive agent events from sandbox",
  },
});

/**
 * Webhook complete contract for /api/webhooks/run/complete
 */
export const webhookCompleteContract = c.router({
  /**
   * POST /api/webhooks/run/complete
   * Handle agent run completion (success or failure)
   */
  complete: {
    method: "POST",
    path: "/api/webhooks/run/complete",
    headers: authHeadersSchema,
    body: webhookCompleteBodySchema,
    responses: {
      200: object({
        success: boolean(),
        status: zEnum(["completed", "failed"]),
        provisionalActivity: runActivitySchema.optional(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Handle agent run completion",
  },
});

/**
 * Webhook heartbeat contract for /api/webhooks/run/heartbeat
 */
export const webhookHeartbeatContract = c.router({
  /**
   * POST /api/webhooks/run/heartbeat
   * Receive heartbeat signals from sandbox
   */
  send: {
    method: "POST",
    path: "/api/webhooks/run/heartbeat",
    headers: authHeadersSchema,
    body: object({
      runId: string().min(1, "runId is required"),
      checkSubscriptionUsage: boolean().optional(),
    }),
    responses: {
      200: object({
        ok: boolean(),
        fetchSubscriptionUsage: boolean().optional(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Receive heartbeat from sandbox",
  },
});

// ============================================================================
// Direct Upload Contracts (Webhook endpoints for sandbox)
// ============================================================================

const memoryMergeSnapshotSchema = object({
  versionId: string(),
  empty: boolean(),
  manifestUrl: string().optional(),
  archiveUrl: string().optional(),
});
const memoryMergeContextSchema = object({
  base: memoryMergeSnapshotSchema,
  head: memoryMergeSnapshotSchema,
});
export type MemoryMergeContext = zInfer<typeof memoryMergeContextSchema>;

/**
 * Webhook storage prepare contract for /api/webhooks/run/storages/prepare
 *
 * Sandbox version of storage prepare endpoint.
 * Uses JWT sandbox token authentication and verifies runId matches token.
 */
export const webhookStoragesPrepareContract = c.router({
  prepare: {
    method: "POST",
    path: "/api/webhooks/run/storages/prepare",
    headers: authHeadersSchema,
    body: object({
      runId: string().min(1, "runId is required"), // Required for webhook auth
      /**
       * Canonical Storage identity authorized against the run's writeback
       * mounts.
       */
      storageId: uuid(),
      files: storageManifestFilesSchema,
      /** Request immutable inputs to recover a Memory commit conflict. */
      includeMemoryMerge: boolean().optional(),
    }),
    responses: {
      200: object({
        versionId: string(),
        existing: boolean(),
        uploads: object({
          archive: presignedUploadSchema,
          manifest: presignedUploadSchema,
        }).optional(),
        memoryMerge: memoryMergeContextSchema.optional(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      413: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Prepare for direct S3 upload from sandbox",
  },
});

/**
 * Webhook storage commit contract for /api/webhooks/run/storages/commit
 *
 * Sandbox version of storage commit endpoint.
 * Uses JWT sandbox token authentication and verifies runId matches token.
 */
export const webhookStoragesCommitContract = c.router({
  commit: {
    method: "POST",
    path: "/api/webhooks/run/storages/commit",
    headers: authHeadersSchema,
    body: object({
      runId: string().min(1, "runId is required"), // Required for webhook auth
      /**
       * Canonical Storage identity authorized against the run's writeback
       * mounts.
       */
      storageId: uuid(),
      versionId: string().min(1, "Version ID is required"),
      parentVersionId: string().optional(),
      files: storageManifestFilesSchema,
      message: string().optional(),
    }),
    responses: {
      200: object({
        success: literal(true),
        versionId: string(),
        storageName: string(),
        size: number(),
        fileCount: number(),
        deduplicated: boolean().optional(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      413: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Commit uploaded storage from sandbox",
  },
});

export type WebhookEventsContract = typeof webhookEventsContract;
export type WebhookClerkContract = typeof webhookClerkContract;
export type WebhookGithubContract = typeof webhookGithubContract;
export type WebhookGmailContract = typeof webhookGmailContract;
export type WebhookGoogleFormsContract = typeof webhookGoogleFormsContract;
export type WebhookGoogleCalendarContract =
  typeof webhookGoogleCalendarContract;
export type WebhookGoogleWorkspaceEventsContract =
  typeof webhookGoogleWorkspaceEventsContract;
export type WebhookStripeContract = typeof webhookStripeContract;
export type WebhookStripeConnectContract = typeof webhookStripeConnectContract;
export type WebhookWorkflowAutomationContract =
  typeof webhookWorkflowAutomationContract;
export type WebhookBuiltInGenerationFalContract =
  typeof webhookBuiltInGenerationFalContract;
export type WebhookFirewallAuthContract = typeof webhookFirewallAuthContract;
export type WebhookCompleteContract = typeof webhookCompleteContract;
export type WebhookHeartbeatContract = typeof webhookHeartbeatContract;
export type WebhookStoragesPrepareContract =
  typeof webhookStoragesPrepareContract;
export type WebhookStoragesCommitContract =
  typeof webhookStoragesCommitContract;

/**
 * Webhook usage event contract for /api/webhooks/run/usage-event
 *
 * The server prices sandbox `{ runId, events }` batches from its pricing table.
 * Only signed supplier receipts carry pre-priced credits. A sandbox forwarding
 * a receipt also supplies its runId. Direct supplier delivery uses the stored
 * billing reference to identify the owner.
 */
const webhookUsageEventItemSchema = object({
  idempotencyKey: uuid(),
  kind: zEnum(["connector", "model", "image"]),
  // Runtime model identities share active_agent_runs.model_runtime_model's 255 limit.
  provider: string().min(1).max(255),
  category: string().min(1).max(100),
  quantity: number().int().min(0).max(Number.MAX_SAFE_INTEGER),
}).strict();

const webhookUsageBatchSchema = object({
  runId: string().min(1, "runId is required"),
  events: array(union([webhookUsageEventItemSchema, xResourceUsageEventSchema]))
    .min(1)
    .max(100),
})
  .strict()
  .superRefine((body, ctx) => {
    let resourceCount = 0;
    let hasResourceObservation = false;
    for (const event of body.events) {
      if ("protocol" in event) {
        hasResourceObservation = true;
        resourceCount += event.resources.length;
      }
    }
    if (resourceCount > X_RESOURCE_USAGE_MAX_IDS) {
      ctx.addIssue({
        code: "custom",
        path: ["events"],
        message: "At most 1000 resource identities are allowed per batch",
      });
    }
    if (hasResourceObservation && !uuid().safeParse(body.runId).success) {
      ctx.addIssue({
        code: "custom",
        path: ["runId"],
        message: "Resource observations require a UUID run ID",
      });
    }
  });
export type WebhookUsageBatch = zInfer<typeof webhookUsageBatchSchema>;

export const webhookUsageEventContract = c.router({
  send: {
    method: "POST",
    path: "/api/webhooks/run/usage-event",
    headers: authHeadersSchema,
    body: union([
      // Only an authenticated supplier receipt may carry a pre-priced charge.
      strictObject({
        dataRouterReceipt: string().min(1).max(256),
        runId: uuid().optional(),
      }),
      webhookUsageBatchSchema,
    ]),
    responses: {
      200: object({
        success: boolean(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      413: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Receive billing usage event data from sandbox",
  },
});

export type WebhookUsageEventContract = typeof webhookUsageEventContract;

const committedMemoryArchiveSchema = object({
  versionId: string(),
  archiveSize: number().int().positive(),
  archiveUrl: string(),
});

export type CommittedMemoryArchive = zInfer<
  typeof committedMemoryArchiveSchema
>;

export const webhookMemoryArchiveContract = c.router({
  read: {
    method: "GET",
    path: "/api/webhooks/run/storages/memory-archive",
    headers: authHeadersSchema,
    responses: {
      200: object({
        archive: committedMemoryArchiveSchema.optional(),
      }),
      401: apiErrorSchema,
    },
    summary: "Read the current Memory archive published by a completed Run",
  },
});

const WEBHOOK_SUBSCRIPTION_USAGE_RESPONSE_BODY_MAX_BYTES = 16 * 1024;

const webhookSubscriptionUsageBodySchema = object({
  accountId: uuid(),
  endpoint: zEnum([
    "claude_code_usage",
    "codex_usage",
    "codex_reset_credits",
    "antigravity_load_code_assist",
    "antigravity_quota_summary",
  ]),
  observedAtMs: number().int().positive().max(Number.MAX_SAFE_INTEGER),
  httpStatus: number().int().min(100).max(599),
  responseBody: string()
    .min(1)
    .max(WEBHOOK_SUBSCRIPTION_USAGE_RESPONSE_BODY_MAX_BYTES)
    .optional(),
}).strict();

const webhookSubscriptionUsageResponseSchema = object({
  status: zEnum(["published", "auth_rejected", "ignored"]),
}).strict();

export type WebhookSubscriptionUsageRequest = zInfer<
  typeof webhookSubscriptionUsageBodySchema
>;
export type WebhookSubscriptionUsageResponse = zInfer<
  typeof webhookSubscriptionUsageResponseSchema
>;

export const webhookSubscriptionUsageContract = c.router({
  publish: {
    method: "POST",
    path: "/api/webhooks/subscription-usage",
    headers: authHeadersSchema.extend({
      "x-upstream-retry-after": string().max(128).optional(),
    }),
    body: webhookSubscriptionUsageBodySchema,
    responses: {
      200: webhookSubscriptionUsageResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary:
      "Publish a host-MITM-observed subscription-usage HTTP response from a sandbox",
  },
});

export type WebhookSubscriptionUsageContract =
  typeof webhookSubscriptionUsageContract;

export const runWebhookContract = c.router({
  events: webhookEventsContract.send,
  complete: webhookCompleteContract.complete,
  activity: {
    method: "POST",
    path: "/api/webhooks/run/activity",
    headers: authHeadersSchema,
    body: object({
      runId: uuid(),
      entries: runnerActivityEntriesSchema,
      provisionalActivity: runActivitySchema.optional(),
    }).strict(),
    responses: {
      200: object({ activity: runActivitySchema.nullable() }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary: "Generate and save the calling run's plan from Guest activity",
  },
  heartbeat: webhookHeartbeatContract.send,
  firewallAuth: webhookFirewallAuthContract.resolve,
  gmailDraftUpdated: {
    method: "POST",
    path: "/api/webhooks/run/gmail-draft-updated",
    headers: authHeadersSchema,
    body: object({
      runId: uuid(),
      connectionId: uuid(),
      gmailDraftId: string().min(1).max(1024),
    }).strict(),
    responses: {
      204: c.noBody(),
      400: apiErrorSchema,
      401: apiErrorSchema,
    },
    summary: "Notify a linked preview after Gmail updates its draft",
  },
  usageEvent: webhookUsageEventContract.send,
  sessionOutput: webhookSessionOutputContract.send,
  storagePrepare: webhookStoragesPrepareContract.prepare,
  storageCommit: webhookStoragesCommitContract.commit,
});
