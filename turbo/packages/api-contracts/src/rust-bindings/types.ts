import type { ZodType } from "zod";
import { modelProviderCodexRuntimeConfigSchema } from "../contracts/model-providers";
import { knownRunFailureReasonSchema } from "../contracts/run-failure-reasons";
import { runnersRunStartupContract } from "../contracts/runner-startup";
import {
  artifactMissingRootPolicySchema,
  integrationHeartbeatConfigSchema,
  piLaunchConfigSchema,
  piModelConfigV2Schema,
  piModelConfigV3Schema,
  piModelConfigV5Schema,
  runnerCancellationResponseSchema,
  runnerNextSteerableInputResponseSchema,
  runnerSteeredInputResponseSchema,
  sandboxStartupPathSchema,
} from "../contracts/runners";
import {
  integrationHeartbeatBodySchema,
  integrationHeartbeatResponseSchema,
} from "../contracts/integrations-heartbeat";
import { fileEntryWithHashSchema } from "../contracts/storages";
import {
  webhookCompleteContract,
  webhookMemoryArchiveContract,
  webhookStoragesCommitContract,
  webhookStoragesPrepareContract,
} from "../contracts/webhooks";
import { sshTypeBindings } from "./ssh-types";
import { vncTypeBindings } from "./vnc-types";

export interface RustTypeBinding {
  readonly schema: ZodType;
  readonly rustModulePath: readonly string[];
  readonly rustTypeName: string;
  readonly direction: "request" | "response";
  readonly fieldTypeOverrides?: Readonly<Record<string, string>>;
  /** Decode sensitive responses directly, without Debug/Clone/Serialize or tagged buffering. */
  readonly sensitive?: boolean;
  readonly declarations: readonly RustTypeDeclarationDoc[];
}

export interface RustTypeDeclarationDoc {
  readonly rustTypeName: string;
  readonly rustDoc: readonly string[];
  readonly fields?: Readonly<Record<string, readonly string[]>>;
  readonly variants?: Readonly<Record<string, readonly string[]>>;
}

export interface RustTypeModuleDoc {
  readonly rustModulePath: readonly string[];
  readonly rustDoc: readonly string[];
}

export const rustTypeRootDoc = [
  "Generated Rust DTOs for selected `@okouai/api-contracts` request and response bodies.",
  "Do not edit by hand; regenerate with `cd turbo && pnpm -F @okouai/api-contracts generate:rust`.",
  "These types preserve the TypeScript wire contract for Rust runner and guest-agent code.",
] as const;

export const rustTypeModuleDocs = [
  {
    rustModulePath: ["runners", "runs", "startup"],
    rustDoc: ["Run-authenticated actual sandbox startup reporting DTOs."],
  },
  {
    rustModulePath: ["runners", "runs", "cancellation"],
    rustDoc: ["Authenticated Run cancellation reconciliation DTOs."],
  },
  {
    rustModulePath: ["runners", "ssh"],
    rustDoc: ["Private Runner SSH authority DTOs."],
  },
  {
    rustModulePath: ["runners", "vnc"],
    rustDoc: ["Private Runner VNC credentials and current authorization DTOs."],
  },
  {
    rustModulePath: ["runners"],
    rustDoc: ["Runner-facing DTOs generated from TypeScript API contracts."],
  },
  {
    rustModulePath: ["runners", "storage"],
    rustDoc: [
      "Storage manifest DTOs used by runners to mount volumes and artifacts.",
    ],
  },
  {
    rustModulePath: ["runners", "runs"],
    rustDoc: [
      "Run-scoped DTOs exchanged between runners, guests, and the API.",
    ],
  },
  {
    rustModulePath: ["runners", "runs", "steerable_inputs"],
    rustDoc: [
      "DTOs for steering prompts and run-targeted budgets into a running run.",
    ],
  },
  {
    rustModulePath: ["runners", "runs", "steerable_inputs", "next"],
    rustDoc: [
      "DTOs for reading the next steerable prompt or run-targeted budget.",
    ],
  },
  {
    rustModulePath: ["runners", "runs", "steerable_inputs", "steered"],
    rustDoc: ["DTOs for declaring a prompt or run-targeted budget steered."],
  },
  {
    rustModulePath: ["webhooks"],
    rustDoc: ["Webhook DTOs generated from TypeScript API contracts."],
  },
  {
    rustModulePath: ["webhooks", "agent"],
    rustDoc: ["Agent webhook DTOs exchanged between sandboxes and the API."],
  },
  {
    rustModulePath: ["webhooks", "agent", "complete"],
    rustDoc: ["DTOs for atomically completing agent runs."],
  },
  {
    rustModulePath: ["webhooks", "agent", "storages"],
    rustDoc: [
      "Sandbox storage upload DTOs shared by guest agents and webhook handlers.",
    ],
  },
  {
    rustModulePath: ["webhooks", "agent", "storages", "commit"],
    rustDoc: ["DTOs for committing direct sandbox storage uploads."],
  },
  {
    rustModulePath: ["webhooks", "agent", "storages", "prepare"],
    rustDoc: ["DTOs for preparing direct sandbox storage uploads."],
  },
  {
    rustModulePath: ["webhooks", "run"],
    rustDoc: ["Run-scoped webhook DTOs."],
  },
  {
    rustModulePath: ["webhooks", "run", "storages"],
    rustDoc: ["Run-scoped storage webhook DTOs."],
  },
  {
    rustModulePath: ["webhooks", "run", "storages", "memory_archive"],
    rustDoc: ["Host-only responses for warming committed Memory archives."],
  },
  {
    rustModulePath: ["integrations"],
    rustDoc: ["External integration DTOs exchanged with sandboxes."],
  },
  {
    rustModulePath: ["integrations", "heartbeat"],
    rustDoc: ["DTOs for independent external-channel typing heartbeats."],
  },
] satisfies readonly RustTypeModuleDoc[];

export const rustTypeBindings = [
  {
    schema: runnersRunStartupContract.setStartup.body,
    rustModulePath: ["runners", "runs", "startup"],
    rustTypeName: "Request",
    direction: "request",
    fieldTypeOverrides: {
      sandboxStartupPath:
        "crate::generated::types::runners::SandboxStartupPath",
    },
    declarations: [
      {
        rustTypeName: "Request",
        rustDoc: ["Actual settled resource reported by the Run's Runner."],
        fields: {
          sandboxStartupPath: [
            "Canonical resource path after preparation and replacement settle.",
          ],
        },
      },
    ],
  },
  {
    schema: sandboxStartupPathSchema,
    rustModulePath: ["runners"],
    rustTypeName: "SandboxStartupPath",
    direction: "request",
    declarations: [
      {
        rustTypeName: "SandboxStartupPath",
        rustDoc: ["Actual sandbox startup resource after preparation settles."],
        variants: {
          sandbox: ["An exact retained sandbox and home."],
          home: ["A new sandbox with a cached home image."],
          blank: ["A prepared tenant-free sandbox with a fresh home."],
          cold: ["A new sandbox with a fresh home."],
        },
      },
    ],
  },
  {
    schema: runnerCancellationResponseSchema,
    rustModulePath: ["runners", "runs", "cancellation"],
    rustTypeName: "Response",
    direction: "response",
    declarations: [
      {
        rustTypeName: "Response",
        rustDoc: [
          "Stop intent or authenticated physical absence for an exact Run.",
        ],
        fields: {
          protocolVersion: ["Version of the cancellation response contract."],
          runId: ["Exact Run authorized by the request's sandbox credential."],
          mode: [
            "Explicit committed stop mode; null cannot reconstruct a historical intent.",
          ],
        },
        variants: {
          present: [
            "The matching Run exists; only an explicit mode requests cancellation.",
          ],
          gone: [
            "The authenticated Run is physically absent; stop its remaining execution.",
          ],
          unavailable: [
            "The present row does not match the expected owner or claim.",
          ],
        },
      },
      {
        rustTypeName: "ResponsePresentMode",
        rustDoc: [
          "Effective mode persisted by the API's canonical stop decision.",
        ],
        variants: {
          cooperative: ["Allow bounded cancellation recovery."],
          hard: ["Stop without waiting for cooperative recovery."],
        },
      },
    ],
  },
  ...sshTypeBindings,
  ...vncTypeBindings,
  {
    schema: modelProviderCodexRuntimeConfigSchema,
    rustModulePath: ["runners", "runs"],
    rustTypeName: "CodexRuntimeConfig",
    direction: "response",
    fieldTypeOverrides: {
      modelCatalog: "serde_json::Value",
    },
    declarations: [
      {
        rustTypeName: "CodexRuntimeConfig",
        rustDoc: [
          "API-owned provider configuration forwarded to Codex in the sandbox.",
        ],
        fields: {
          providerId: [
            "Codex provider key used in generated startup settings.",
          ],
          name: ["Display name recorded for the Codex provider."],
          baseUrl: ["Base URL for the provider's Responses API."],
          envKey: ["Environment variable containing the provider credential."],
          requiresOpenaiAuth: [
            "Optional override for Codex's built-in OpenAI authentication requirement.",
          ],
          wireApi: ["Codex wire protocol selected for the provider."],
          supportsWebsockets: [
            "Whether the provider supports the Codex websocket transport.",
          ],
          modelCatalog: [
            "Optional opaque Codex model catalog supplied by the API.",
          ],
        },
      },
    ],
  },
  {
    schema: piLaunchConfigSchema.unwrap(),
    rustModulePath: ["runners", "runs"],
    rustTypeName: "PiLaunchConfig",
    direction: "response",
    declarations: [
      {
        rustTypeName: "PiLaunchConfig",
        rustDoc: [
          "API-owned launch configuration forwarded to Pi in the sandbox.",
        ],
        fields: {
          schemaVersion: ["Pi launch contract version."],
        },
      },
    ],
  },
  {
    schema: piModelConfigV2Schema,
    rustModulePath: ["runners", "runs"],
    rustTypeName: "PiModelConfigV2",
    direction: "response",
    fieldTypeOverrides: {
      environment: "String",
      secretName: "String",
    },
    declarations: [
      {
        rustTypeName: "PiModelConfigV2",
        rustDoc: ["API-owned dialect-aware non-secret Pi model configuration."],
        fields: {
          schemaVersion: ["Pi model configuration generation."],
          dialect: ["Native Pi request dialect selected by the route."],
          transport: ["Transport policy selected by the route."],
          provider: ["Native Pi catalog provider selected by the route."],
          baseUrl: ["Exact base URL used for model requests."],
          model: ["Exact provider model identifier sent with requests."],
          catalogModel: [
            "Optional native Pi catalog model used for trusted public Responses metadata.",
          ],
          thinkingLevel: ["Explicit Pi thinking level."],
          serviceTier: ["Optional public Responses service tier."],
          credentialBindings: [
            "Bounded non-secret credential bindings materialized only at an execution edge.",
          ],
        },
      },
      {
        rustTypeName: "PiModelConfigV2Dialect",
        rustDoc: ["Native Pi request dialects supported by this generation."],
        variants: {
          "openai-responses": ["Public OpenAI Responses dialect."],
          "openai-codex-responses": ["ChatGPT Codex Responses dialect."],
        },
      },
      {
        rustTypeName: "PiModelConfigV2Provider",
        rustDoc: ["Native Pi catalog providers supported by this generation."],
        variants: {
          openrouter: ["OpenRouter provider."],
          "openai-codex": ["OpenAI Codex subscription provider."],
        },
      },
      {
        rustTypeName: "PiModelConfigV2ThinkingLevel",
        rustDoc: ["Thinking levels supported by Pi sessions."],
        variants: {
          off: ["Disable model thinking."],
          minimal: ["Minimal thinking."],
          low: ["Low thinking."],
          medium: ["Medium thinking."],
          high: ["High thinking."],
          xhigh: ["Extra-high thinking."],
          max: ["Maximum thinking."],
        },
      },
      {
        rustTypeName: "PiModelConfigV2ServiceTier",
        rustDoc: ["Public Responses request service tiers."],
        variants: {
          priority: ["OpenAI priority service tier."],
        },
      },
      {
        rustTypeName: "PiModelConfigV2CredentialBinding",
        rustDoc: ["One non-secret execution-edge credential binding."],
        fields: {
          environment: ["Sandbox environment entry containing the value."],
          secretName: ["API-owned encrypted secret containing the value."],
        },
        variants: {
          "api-key": ["Public Responses API-key binding."],
          "access-token": ["ChatGPT access-token binding."],
          "account-id": ["ChatGPT account-ID binding."],
        },
      },
    ],
  },
  {
    schema: piModelConfigV3Schema,
    rustModulePath: ["runners", "runs"],
    rustTypeName: "PiModelConfigV3",
    direction: "response",
    fieldTypeOverrides: {
      environment: "String",
      secretName: "String",
    },
    declarations: [
      {
        rustTypeName: "PiModelConfigV3",
        rustDoc: ["API-owned dialect-aware non-secret Pi model configuration."],
        variants: {
          "openai-responses": [
            "Public Responses route with optional priority tier.",
          ],
          "openai-codex-responses": [
            "Native Codex Responses route with optional fast tier.",
          ],
        },
        fields: {
          schemaVersion: ["Pi model configuration generation."],
          transport: ["Transport policy selected by the route."],
          provider: ["Native Pi catalog provider selected by the route."],
          baseUrl: ["Exact base URL used for model requests."],
          model: ["Exact provider model identifier sent with requests."],
          catalogModel: [
            "Optional native Pi catalog model used for trusted public Responses metadata.",
          ],
          thinkingLevel: ["Explicit Pi thinking level."],
          serviceTier: ["Optional dialect-constrained request service tier."],
          credentialBindings: [
            "Bounded non-secret credential bindings materialized only at an execution edge.",
          ],
        },
      },
      ...(["OpenaiResponses", "OpenaiCodexResponses"] as const).flatMap(
        (dialect): RustTypeDeclarationDoc[] => {
          return [
            {
              rustTypeName: `PiModelConfigV3${dialect}Transport`,
              rustDoc: ["Required Responses streaming transport."],
              variants: { sse: ["Server-sent events only."] },
            },
            {
              rustTypeName: `PiModelConfigV3${dialect}Provider`,
              rustDoc: ["Native Pi catalog providers for this dialect."],
              variants:
                dialect === "OpenaiResponses"
                  ? {
                      openrouter: ["OpenRouter provider."],
                    }
                  : { "openai-codex": ["OpenAI Codex subscription provider."] },
            },
            {
              rustTypeName: `PiModelConfigV3${dialect}ThinkingLevel`,
              rustDoc: ["Thinking levels supported by Pi sessions."],
              variants: {
                off: ["Disable model thinking."],
                minimal: ["Minimal thinking."],
                low: ["Low thinking."],
                medium: ["Medium thinking."],
                high: ["High thinking."],
                xhigh: ["Extra-high thinking."],
                max: ["Maximum thinking."],
              },
            },
            {
              rustTypeName: `PiModelConfigV3${dialect}ServiceTier`,
              rustDoc: ["Dialect-constrained request service tiers."],
              variants:
                dialect === "OpenaiResponses"
                  ? {
                      priority: ["Public Responses priority service tier."],
                    }
                  : {
                      fast: ["Native Codex Responses fast service tier."],
                      ultrafast: [
                        "Native Codex Responses ultrafast service tier.",
                      ],
                    },
            },
            {
              rustTypeName: `PiModelConfigV3${dialect}CredentialBinding`,
              rustDoc: ["One non-secret execution-edge credential binding."],
              fields: {
                environment: [
                  "Sandbox environment entry containing the value.",
                ],
                secretName: [
                  "API-owned encrypted secret containing the value.",
                ],
              },
              variants: {
                "api-key": ["Public Responses API-key binding."],
                "access-token": ["ChatGPT access-token binding."],
                "account-id": ["ChatGPT account-ID binding."],
              },
            },
          ];
        },
      ),
    ],
  },
  {
    schema: piModelConfigV5Schema,
    rustModulePath: ["runners", "runs"],
    rustTypeName: "PiModelConfigV5",
    direction: "response",
    fieldTypeOverrides: {
      environment: "String",
      secretName: "String",
    },
    declarations: [
      {
        rustTypeName: "PiModelConfigV5",
        rustDoc: ["API-owned non-secret OpenRouter Chat Completions Pi route."],
        fields: {
          schemaVersion: ["Pi model configuration generation."],
          dialect: ["Chat Completions request dialect."],
          transport: ["Transport policy selected by the route."],
          provider: ["Native Pi catalog provider selected by the route."],
          baseUrl: ["Exact base URL used for model requests."],
          model: ["Exact provider model identifier sent with requests."],
          catalogModel: [
            "Optional native Pi catalog model used for trusted route metadata.",
          ],
          thinkingLevel: ["Explicit Pi thinking level."],
          credentialBindings: [
            "Exactly one non-secret API-key binding materialized only at an execution edge.",
          ],
        },
      },
      {
        rustTypeName: "PiModelConfigV5ThinkingLevel",
        rustDoc: ["Thinking levels supported by Pi sessions."],
        variants: {
          off: ["Disable model thinking."],
          minimal: ["Minimal thinking."],
          low: ["Low thinking."],
          medium: ["Medium thinking."],
          high: ["High thinking."],
          xhigh: ["Extra-high thinking."],
          max: ["Maximum thinking."],
        },
      },
      {
        rustTypeName: "PiModelConfigV5CredentialBinding",
        rustDoc: ["One non-secret execution-edge credential binding."],
        fields: {
          environment: ["Sandbox environment entry containing the value."],
          secretName: ["API-owned encrypted secret containing the value."],
        },
        variants: {
          "api-key": ["Chat Completions API-key binding."],
          "access-token": ["ChatGPT access-token binding."],
          "account-id": ["ChatGPT account-ID binding."],
        },
      },
    ],
  },
  {
    schema: runnerNextSteerableInputResponseSchema,
    rustModulePath: ["runners", "runs", "steerable_inputs", "next"],
    rustTypeName: "Response",
    direction: "response",
    declarations: [
      {
        rustTypeName: "Response",
        rustDoc: [
          "Next prompt or run-targeted budget a running run may steer.",
        ],
        fields: {
          input: ["Steerable input, or absent when nothing can be steered."],
        },
      },
      {
        rustTypeName: "ResponseInput",
        rustDoc: ["Prompt or run-targeted budget the run may steer."],
        fields: {
          eventId: ["Source chat-event identity to declare steered."],
          prompt: ["Materialized prompt sent to the active Guest."],
        },
      },
    ],
  },
  {
    schema: runnerSteeredInputResponseSchema,
    rustModulePath: ["runners", "runs", "steerable_inputs", "steered"],
    rustTypeName: "Response",
    direction: "response",
    declarations: [
      {
        rustTypeName: "Response",
        rustDoc: [
          "API outcome after declaring a prompt or run-targeted budget steered.",
        ],
        fields: {
          outcome: ["The input is consumed by this run, idempotently."],
        },
      },
    ],
  },
  {
    schema: artifactMissingRootPolicySchema,
    rustModulePath: ["runners", "storage"],
    rustTypeName: "ArtifactEntryMissingRootPolicy",
    direction: "response",
    declarations: [
      {
        rustTypeName: "ArtifactEntryMissingRootPolicy",
        rustDoc: [
          "Policy used when an artifact mount root is missing from the uploaded manifest.",
        ],
        variants: {
          fail: ["Treat a missing artifact root as an error."],
          preserveParentVersion: [
            "Preserve the parent artifact version when the root path is missing.",
          ],
        },
      },
    ],
  },
  {
    schema: knownRunFailureReasonSchema,
    rustModulePath: ["webhooks", "agent", "complete"],
    rustTypeName: "RequestFailureReason",
    direction: "request",
    declarations: [
      {
        rustTypeName: "RequestFailureReason",
        rustDoc: ["Known failure reason emitted by current Rust producers."],
        variants: {
          unknown: ["The run failed without a classified cause."],
          finalization_failed: ["Required run output failed to persist."],
          session_history_limit: ["Session history exceeded its size limit."],
          guest_root_filesystem_full: [
            "The sandbox root filesystem ran out of free blocks or inodes.",
          ],
          guest_home_filesystem_full: [
            "The sandbox home filesystem ran out of free blocks or inodes.",
          ],
          guest_memory_oom_killed: [
            "The sandbox OOM killer terminated the agent runtime.",
          ],
          execution_timeout: ["The run reached its execution time limit."],
          insufficient_credits: ["The vm0 workspace lacks credits."],
          provider_insufficient_credits: [
            "The upstream provider account lacks credits.",
          ],
          invalid_api_key: ["The configured API key is invalid."],
          invalid_credentials: ["The configured credentials are invalid."],
          terms_acceptance_required: [
            "The provider requires acceptance of updated terms.",
          ],
          account_verification_required: [
            "The provider requires account verification before replying.",
          ],
          context_window_exceeded: ["The model context window was exceeded."],
          input_too_large: ["The Codex app-server input limit was exceeded."],
          provider_image_too_large: [
            "The provider rejected image input exceeding its size limit.",
          ],
          output_token_limit: ["The provider output-token limit was reached."],
          provider_rate_limited: ["The provider rate limited the request."],
          provider_overloaded: ["The provider reported overload."],
          provider_stream_timeout: ["The provider stream timed out."],
          provider_request_timeout: ["The model request transport timed out."],
          provider_queue_timeout: [
            "The provider expired the request before processing started.",
          ],
          provider_server_error: ["The provider returned a server error."],
          firewall_auth_failed: [
            "Local firewall authentication resolution failed.",
          ],
          provider_bad_request: [
            "Codex reported a bad request without a more specific cause.",
          ],
          response_connection_lost: ["The response connection was lost."],
          safety_policy_refusal: ["The provider refused for safety policy."],
          reconnect_required: ["The CLI requires reconnecting."],
          codex_access_program_unavailable: [
            "Codex sent an access-program selector unavailable to the account.",
          ],
          unsupported_model: ["The selected model is unsupported."],
          provider_model_restricted: [
            "The provider's model policy excluded every candidate endpoint.",
          ],
          usage_limit: ["The provider reported a usage limit."],
        },
      },
    ],
  },
  {
    schema: webhookMemoryArchiveContract.read.responses[200],
    rustModulePath: ["webhooks", "run", "storages", "memory_archive"],
    rustTypeName: "Response",
    direction: "response",
    sensitive: true,
    fieldTypeOverrides: { archiveSize: "u64" },
    declarations: [
      {
        rustTypeName: "Response",
        rustDoc: ["Optional archive eligible for post-Run cache warming."],
        fields: {
          archive: [
            "Authorized source, when the Run published the current head.",
          ],
        },
      },
      {
        rustTypeName: "ResponseArchive",
        rustDoc: ["The authorized, immutable member Memory archive."],
        fields: {
          versionId: ["Content-addressed version used as the cache key."],
          archiveSize: ["Committed compressed byte count."],
          archiveUrl: ["Scoped, presigned GET URL for the committed archive."],
        },
      },
    ],
  },
  {
    schema: webhookCompleteContract.complete.body,
    rustModulePath: ["webhooks", "agent", "complete"],
    rustTypeName: "Request",
    direction: "request",
    fieldTypeOverrides: {
      exitCode: "i32",
      failureReason: "String",
      lastEventSequence: "u32",
    },
    declarations: [
      {
        rustTypeName: "RequestCompletion",
        rustDoc: ["Final Run output metadata included with completion."],
        fields: {
          cliAgentType: ["CLI agent implementation that produced the session."],
          cliAgentSessionId: [
            "Native CLI session identifier retained for continuation.",
          ],
          cliAgentSessionHistoryDisposition: [
            "Native history is retained only in the disposable sandbox/home.",
          ],
          storageOutputs: ["Writeback Storage versions published by this Run."],
          volumeVersionsSnapshot: [
            "Optional volume versions captured by the Run output.",
          ],
        },
      },
      {
        rustTypeName: "RequestCompletionStorageOutput",
        rustDoc: ["Storage version captured by a final Run output."],
        fields: {
          name: ["Storage name referenced by the Run."],
          version: ["Storage version selected for the Run output."],
          mountPath: ["Guest filesystem path where the Storage is mounted."],
          missingRootPolicy: [
            "Optional policy retained when the Storage mount root is missing.",
          ],
        },
      },
      {
        rustTypeName: "RequestCompletionStorageOutputMissingRootPolicy",
        rustDoc: [
          "Policy used when a final Run output Storage root is missing.",
        ],
        variants: {
          fail: ["Treat a missing Storage root as an error."],
          preserveParentVersion: [
            "Preserve the parent Storage version when the root is missing.",
          ],
        },
      },
      {
        rustTypeName: "RequestCompletionCliAgentSessionHistoryDisposition",
        rustDoc: [
          "Reason a final Run output intentionally omits resumable CLI agent session history.",
        ],
        variants: {
          native_only: [
            "Native history is retained only in the disposable sandbox/home.",
          ],
        },
      },
      {
        rustTypeName: "RequestCompletionVolumeVersionsSnapshot",
        rustDoc: ["Volume versions captured by a final Run output."],
        fields: {
          versions: ["Volume names mapped to their captured versions."],
        },
      },
      {
        rustTypeName: "Request",
        rustDoc: ["Request body for completing an agent run."],
        fields: {
          runId: ["Agent run identifier bound to the sandbox token."],
          exitCode: ["Process exit code reported by the caller."],
          error: ["Optional process failure description."],
          failureReason: [
            "Optional detailed failure reason reported by the caller.",
          ],
          lastEventSequence: [
            "Highest contiguous agent event sequence delivered before completion.",
          ],
          sandboxId: ["Optional sandbox identifier used by the run."],
          completion: [
            "Native history and published file outputs saved with completion.",
          ],
        },
      },
    ],
  },
  {
    schema: fileEntryWithHashSchema,
    rustModulePath: ["webhooks", "agent", "storages"],
    rustTypeName: "FileEntryWithHash",
    direction: "request",
    declarations: [
      {
        rustTypeName: "FileEntryWithHash",
        rustDoc: [
          "File metadata entry used to compute and commit content-addressed storage uploads.",
        ],
        fields: {
          path: ["Path of the file inside the uploaded storage archive."],
          hash: ["SHA-256 hash of the file contents encoded as hex."],
          size: ["File size in bytes."],
        },
      },
    ],
  },
  {
    schema: webhookStoragesPrepareContract.prepare.body,
    rustModulePath: ["webhooks", "agent", "storages", "prepare"],
    rustTypeName: "Request",
    direction: "request",
    fieldTypeOverrides: {
      files: "Vec<super::FileEntryWithHash>",
    },
    declarations: [
      {
        rustTypeName: "RequestChanges",
        rustDoc: [
          "Incremental file change set sent while preparing a partial storage upload.",
        ],
        fields: {
          added: ["Paths added since the base storage version."],
          modified: ["Paths modified since the base storage version."],
          deleted: ["Paths deleted since the base storage version."],
        },
      },
      {
        rustTypeName: "Request",
        rustDoc: [
          "Request body for preparing a direct sandbox storage upload.",
        ],
        fields: {
          runId: ["Agent run identifier bound to the sandbox token."],
          storageId: [
            "Canonical Storage identifier authorized by the agent run.",
          ],
          files: ["Content-addressed file list included in the upload."],
          parentVersionId: [
            "Optional parent version used when preparing an incremental upload.",
          ],
          includeMemoryMerge: [
            "Request immutable inputs for recovering a Memory publication conflict.",
          ],
          force: ["Whether to bypass deduplication checks for this upload."],
          baseVersion: [
            "Optional base version identifier for an incremental upload.",
          ],
          changes: ["Optional incremental file changes from the base version."],
        },
      },
    ],
  },
  {
    schema: webhookStoragesPrepareContract.prepare.responses[200],
    rustModulePath: ["webhooks", "agent", "storages", "prepare"],
    rustTypeName: "Response",
    direction: "response",
    declarations: [
      ...["ResponseMemoryMergeBase", "ResponseMemoryMergeHead"].map(
        (rustTypeName) => {
          return {
            rustTypeName,
            rustDoc: [
              "An authorized immutable Memory snapshot used for file merging.",
            ],
            fields: {
              versionId: ["Content-addressed snapshot version identifier."],
              empty: [
                "Whether this snapshot has no files and needs no downloads.",
              ],
              manifestUrl: [
                "Presigned manifest download URL for a nonempty snapshot.",
              ],
              archiveUrl: [
                "Presigned archive download URL for a nonempty snapshot.",
              ],
            },
          };
        },
      ),
      {
        rustTypeName: "ResponseMemoryMerge",
        rustDoc: [
          "Immutable inputs for replaying a Run's Memory file changes.",
        ],
        fields: {
          base: ["The Run's originally captured Memory snapshot."],
          head: ["The current published Memory snapshot."],
        },
      },
      {
        rustTypeName: "ResponseUploadsArchive",
        rustDoc: ["Presigned upload target for the storage archive object."],
        fields: {
          key: ["Object key for the archive upload."],
          presignedUrl: ["Presigned URL used to upload the archive object."],
        },
      },
      {
        rustTypeName: "ResponseUploadsManifest",
        rustDoc: ["Presigned upload target for the storage manifest object."],
        fields: {
          key: ["Object key for the manifest upload."],
          presignedUrl: ["Presigned URL used to upload the manifest object."],
        },
      },
      {
        rustTypeName: "ResponseUploads",
        rustDoc: [
          "Upload targets returned when the storage version does not already exist.",
        ],
        fields: {
          archive: ["Archive upload target."],
          manifest: ["Manifest upload target."],
        },
      },
      {
        rustTypeName: "Response",
        rustDoc: [
          "Response body for preparing a direct sandbox storage upload.",
        ],
        fields: {
          versionId: ["Storage version identifier prepared for the upload."],
          existing: [
            "Whether the requested storage version already exists and can be reused.",
          ],
          uploads: [
            "Presigned upload targets when archive and manifest uploads are required.",
          ],
          memoryMerge: ["Optional negotiated Memory conflict recovery inputs."],
        },
      },
    ],
  },
  {
    schema: webhookStoragesCommitContract.commit.body,
    rustModulePath: ["webhooks", "agent", "storages", "commit"],
    rustTypeName: "Request",
    direction: "request",
    fieldTypeOverrides: {
      files: "Vec<super::FileEntryWithHash>",
    },
    declarations: [
      {
        rustTypeName: "Request",
        rustDoc: [
          "Request body for committing a direct sandbox storage upload.",
        ],
        fields: {
          runId: ["Agent run identifier bound to the sandbox token."],
          storageId: [
            "Canonical Storage identifier authorized by the agent run.",
          ],
          versionId: ["Storage version identifier being committed."],
          parentVersionId: [
            "Optional parent version used when committing an incremental upload.",
          ],
          files: [
            "Content-addressed file list included in the committed upload.",
          ],
          message: [
            "Optional commit message associated with the storage version.",
          ],
        },
      },
    ],
  },
  {
    schema: webhookStoragesCommitContract.commit.responses[200],
    rustModulePath: ["webhooks", "agent", "storages", "commit"],
    rustTypeName: "Response",
    direction: "response",
    declarations: [
      {
        rustTypeName: "Response",
        rustDoc: [
          "Response body returned after committing a direct sandbox storage upload.",
        ],
        fields: {
          success: ["Whether the storage commit succeeded."],
          versionId: ["Committed storage version identifier."],
          storageName: ["Storage name that was committed."],
          size: ["Total committed storage size in bytes."],
          fileCount: [
            "Number of files recorded in the committed storage version.",
          ],
          deduplicated: [
            "Whether the committed version reused existing storage content.",
          ],
        },
      },
    ],
  },
  {
    schema: integrationHeartbeatConfigSchema,
    rustModulePath: ["runners", "runs"],
    rustTypeName: "IntegrationHeartbeatConfig",
    direction: "response",
    fieldTypeOverrides: {
      intervalSeconds: "u64",
    },
    declarations: [
      {
        rustTypeName: "IntegrationHeartbeatConfig",
        rustDoc: [
          "Static external-channel typing heartbeat schedule for an active run.",
        ],
        fields: {
          type: ["External integration channel type."],
          intervalSeconds: ["Typing refresh cadence in seconds."],
        },
      },
      {
        rustTypeName: "IntegrationHeartbeatConfigType",
        rustDoc: ["External integration channels supporting typing refresh."],
        variants: {
          telegram: ["Official Telegram bot channel."],
          agentphone: ["AgentPhone iMessage or WhatsApp channel."],
          wechat: ["WeChat channel."],
          discord: ["Discord channel."],
        },
      },
    ],
  },
  {
    schema: integrationHeartbeatBodySchema,
    rustModulePath: ["integrations", "heartbeat"],
    rustTypeName: "Request",
    direction: "request",
    declarations: [
      {
        rustTypeName: "Request",
        rustDoc: [
          "Request body for refreshing an external-channel typing indicator.",
        ],
        fields: {
          runId: ["Agent run identifier bound to the sandbox token."],
        },
      },
    ],
  },
  {
    schema: integrationHeartbeatResponseSchema,
    rustModulePath: ["integrations", "heartbeat"],
    rustTypeName: "Response",
    direction: "response",
    declarations: [
      {
        rustTypeName: "Response",
        rustDoc: [
          "Response body returned after refreshing an external-channel typing indicator.",
        ],
        fields: {
          ok: ["Whether the heartbeat request was accepted."],
          active: [
            "Whether the run still has active typing targets and should keep refreshing.",
          ],
        },
      },
    ],
  },
] as const satisfies readonly RustTypeBinding[];
