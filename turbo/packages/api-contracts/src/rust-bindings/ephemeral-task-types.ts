import {
  ephemeralTaskRequestSchema,
  ephemeralTaskResponseSchema,
} from "../contracts/runner-ephemeral-task";
import type { RustTypeBinding } from "./types";

export const ephemeralTaskTypeBindings = [
  {
    schema: ephemeralTaskRequestSchema,
    rustModulePath: ["runners", "ephemeral_tasks"],
    rustTypeName: "Request",
    direction: "request",
    sensitive: true,
    fieldTypeOverrides: {
      port: "u16",
      mode: "u32",
      stdoutMaxBytes: "u32",
      stderrMaxBytes: "u32",
      injectHeaders:
        "std::collections::BTreeMap<String, crate::SecretUtf8Text<8192>>",
    },
    declarations: [
      {
        rustTypeName: "Request",
        rustDoc: [
          "Official Runner request for one disposable, non-Run workload.",
        ],
        fields: {
          taskId: ["Canonical task UUID."],
          limits: ["Workload execution budget."],
          workload: [
            "Literal arguments, environment and task-relative inputs.",
          ],
          egress: [
            "Host-only TCP/HTTPS proxy policy and credential injection.",
          ],
          capture: ["Optional output limits and task-relative paths."],
        },
      },
      {
        rustTypeName: "RequestLimits",
        rustDoc: [
          "Workload execution limit independent of sandbox preparation.",
        ],
        fields: { timeoutMs: ["Maximum workload duration in milliseconds."] },
      },
      {
        rustTypeName: "RequestWorkload",
        rustDoc: ["Input delivered to the Guest after host admission."],
        fields: {
          argv: ["Absolute executable followed by literal arguments."],
          env: ["Additional workload environment entries."],
          files: ["Input files written under the task's working directory."],
        },
      },
      {
        rustTypeName: "RequestWorkloadFile",
        rustDoc: ["One bounded workload input."],
        fields: {
          path: ["Task-relative path with normal components."],
          contentBase64: ["Standard base64 bytes."],
          mode: ["Unix permission bits, 0600 or 0700."],
        },
      },
      {
        rustTypeName: "RequestEgress",
        rustDoc: ["Policy installed in the Runner's host proxy."],
        fields: { rules: ["Allowed HTTPS destinations, checked in order."] },
      },
      {
        rustTypeName: "RequestEgressRule",
        rustDoc: ["One rule with credentials that stay on the Runner host."],
        fields: {
          scheme: ["HTTPS only."],
          host: ["Canonical DNS hostname."],
          port: ["Exact destination port, defaulting to 443."],
          methods: ["Allowed uppercase HTTP methods."],
          pathPrefixes: ["Allowed paths with component boundary matching."],
          exactPaths: ["Allowed paths matched literally without descendants."],
          injectHeaders: ["Host-only headers injected into matched requests."],
          stripHeaders: ["Headers stripped from matched requests."],
        },
      },
      {
        rustTypeName: "RequestEgressRuleScheme",
        rustDoc: ["Upstream scheme supported by the host proxy."],
        variants: { https: ["TLS to the named upstream."] },
      },
      {
        rustTypeName: "RequestCapture",
        rustDoc: ["Workload outputs to retain in the control response."],
        fields: {
          stdoutMaxBytes: [
            "Raw stdout byte cap. Zero drains without retaining.",
          ],
          stderrMaxBytes: [
            "Raw stderr byte cap. Zero drains without retaining.",
          ],
          files: ["Task-relative capture paths in priority order."],
        },
      },
    ],
  },
  {
    schema: ephemeralTaskResponseSchema,
    rustModulePath: ["runners", "ephemeral_tasks"],
    rustTypeName: "Response",
    direction: "response",
    fieldTypeOverrides: {
      retryAfterSeconds: "u32",
      limitWindowSeconds: "u64",
    },
    declarations: [
      {
        rustTypeName: "Response",
        rustDoc: ["Bounded outcome after a disposable workload has stopped."],
        fields: {
          taskId: ["Canonical UUID of the request."],
          status: ["Whether the workload settled within its execution budget."],
          exitCode: ["Process exit code when available."],
          stdout: [
            "Retained standard output, decoded as UTF-8 with replacement.",
          ],
          stderr: [
            "Retained standard error, decoded as UTF-8 with replacement.",
          ],
          stdoutTruncated: ["Whether standard output capture was incomplete."],
          stderrTruncated: ["Whether standard error capture was incomplete."],
          files: ["File captures in request order."],
          egress: [
            "Observed proxy traffic, or null without a cleanup receipt.",
          ],
        },
      },
      {
        rustTypeName: "ResponseStatus",
        rustDoc: ["Workload outcome reported by the Guest helper."],
        variants: {
          completed: ["The workload exited within its budget."],
          timed_out: ["The helper terminated the workload at its deadline."],
        },
      },
      {
        rustTypeName: "ResponseFile",
        rustDoc: ["One retained file capture."],
        fields: {
          path: ["Task-relative capture path."],
          contentBase64: ["Standard base64 bytes, or null if missing."],
          truncated: ["Whether the retained bytes were clipped."],
        },
      },
      {
        rustTypeName: "ResponseEgress",
        rustDoc: ["Bounded host-side proxy observations."],
        fields: {
          requests: ["Admitted requests in observed order."],
          requestsTruncated: [
            "Whether admitted requests exceeded the observation cap.",
          ],
          deniedCount: [
            "Number of denied requests, saturating at the proxy limit.",
          ],
        },
      },
      {
        rustTypeName: "ResponseEgressRequest",
        rustDoc: ["One admitted proxy request, excluding headers and query."],
        fields: {
          host: ["Matched DNS hostname."],
          method: ["Matched HTTP method."],
          path: ["Request path, without query."],
          status: ["Observed HTTP status, or null without a response."],
          retryAfterSeconds: [
            "Optional bounded Retry-After delay in whole seconds observed on 429 or 503 responses.",
          ],
          subscriptionUsageBody: [
            "Optional host-observed allowlisted subscription-usage fields extracted from an HTTP 200 usage response.",
          ],
          resetCreditDetails: [
            "Optional host-observed allowlisted reset-credit expiry details extracted from an HTTP 200 details response.",
          ],
        },
      },
      {
        rustTypeName: "ResponseEgressRequestSubscriptionUsageBody",
        rustDoc: [
          "Allowlisted upstream body fields observed by the host proxy from a subscription-usage response.",
        ],
        fields: {
          planType: ["Observed upstream plan identifier."],
          primaryWindow: ["Observed primary quota window."],
          secondaryWindow: ["Observed secondary quota window."],
          credits: ["Observed credit balance summary."],
          resetCreditsAvailableCount: [
            "Observed count of available rate-limit reset credits.",
          ],
        },
      },
      {
        rustTypeName: "ResponseEgressRequestSubscriptionUsageBodyPrimaryWindow",
        rustDoc: [
          "Allowlisted quota window fields observed by the host proxy.",
        ],
        fields: {
          usedPercent: [
            "Percentage of the window consumed, clamped to 0..=100.",
          ],
          limitWindowSeconds: ["Duration of the quota window in seconds."],
          resetAtEpochSeconds: ["Unix epoch seconds when the window resets."],
          resetAfterSeconds: ["Seconds remaining until the window resets."],
        },
      },
      {
        rustTypeName:
          "ResponseEgressRequestSubscriptionUsageBodySecondaryWindow",
        rustDoc: [
          "Allowlisted quota window fields observed by the host proxy.",
        ],
        fields: {
          usedPercent: [
            "Percentage of the window consumed, clamped to 0..=100.",
          ],
          limitWindowSeconds: ["Duration of the quota window in seconds."],
          resetAtEpochSeconds: ["Unix epoch seconds when the window resets."],
          resetAfterSeconds: ["Seconds remaining until the window resets."],
        },
      },
      {
        rustTypeName: "ResponseEgressRequestSubscriptionUsageBodyCredits",
        rustDoc: [
          "Allowlisted credit balance fields observed by the host proxy.",
        ],
        fields: {
          unlimited: ["Whether the account has unlimited credits."],
          balance: ["Finite non-negative credit balance, or null if absent."],
        },
      },
      {
        rustTypeName: "ResponseEgressRequestResetCreditDetails",
        rustDoc: [
          "Allowlisted reset-credit expiry metadata observed by the host proxy.",
        ],
        fields: {
          nextExpiresAt: [
            "Earliest strictly-future RFC 3339 UTC expiry among available reset credits, or null.",
          ],
        },
      },
    ],
  },
] as const satisfies readonly RustTypeBinding[];
