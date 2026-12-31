import { command } from "ccstate";
import { array, object, string } from "zod";
import { gcpAccessToken$, gcpFcmConfiguration } from "./gcp-fcm-auth";
import { deliveryToken, type DeliveryTokens } from "./provider-response-cache";
import {
  readBoundedResponseText,
  safeJsonParse,
  startUntrackedBestEffortCleanup,
} from "../utils";

const FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
const FCM_TIMEOUT_MS = 5000;
const MAX_ERROR_RESPONSE_BYTES = 16 * 1024;

const fcmErrorDetailSchema = object({
  errorCode: string().optional(),
  fieldViolations: array(
    object({
      field: string().optional(),
      description: string().optional(),
    }),
  ).optional(),
});

const fcmErrorResponseSchema = object({
  error: object({
    status: string().optional(),
    message: string().optional(),
    details: array(fcmErrorDetailSchema).optional(),
  }).optional(),
});

export type FcmSendResult =
  | { readonly kind: "accepted" }
  | {
      readonly kind: "invalid_token";
      readonly status: number;
      readonly errorCode?: string;
    }
  | {
      readonly kind: "rejected";
      readonly status: number;
      readonly errorCode?: string;
    };

export function hasFcmConfiguration(): boolean {
  return gcpFcmConfiguration() !== undefined;
}

function classifyFcmError(status: number, bodyText: string): FcmSendResult {
  const parsed = fcmErrorResponseSchema.safeParse(safeJsonParse(bodyText));
  const error = parsed.success ? parsed.data.error : undefined;
  const details = error?.details ?? [];
  const fcmErrorCode = details.find((detail) => {
    return detail.errorCode !== undefined;
  })?.errorCode;
  const apiStatus = error?.status;
  const errorCode = fcmErrorCode ?? apiStatus;

  if (status === 404 && fcmErrorCode === "UNREGISTERED") {
    return { kind: "invalid_token", status, errorCode };
  }

  if (status === 400 && apiStatus === "INVALID_ARGUMENT") {
    const violations = details.flatMap((detail) => {
      return detail.fieldViolations ?? [];
    });
    // Firebase also documents an invalid token response without field violations.
    // https://firebase.google.com/docs/cloud-messaging/error-codes
    const invalidToken =
      violations.length > 0
        ? violations.every((violation) => {
            return violation.field === "message.token";
          })
        : fcmErrorCode === "INVALID_ARGUMENT" &&
          error?.message ===
            "The registration token is not a valid FCM registration token";
    if (invalidToken) {
      return { kind: "invalid_token", status, errorCode };
    }
  }

  return {
    kind: "rejected",
    status,
    ...(errorCode === undefined ? {} : { errorCode }),
  };
}

export const authorizeFcm$ = command(
  async ({ set }, tokens: DeliveryTokens, signal: AbortSignal) => {
    const configuration = gcpFcmConfiguration();
    if (!configuration) {
      throw new Error("Missing FCM configuration");
    }
    const accessToken = await deliveryToken(tokens, "fcm", () => {
      return set(gcpAccessToken$, configuration, FCM_SCOPE, signal);
    });
    signal.throwIfAborted();
    return { project: configuration.project, accessToken };
  },
);

export interface FcmNotification {
  readonly project: string;
  readonly accessToken: string;
  readonly fcmToken: string;
  readonly payload: string;
}

/** Send one high-priority data-only FCM HTTP v1 message. */
export const sendFcmNotification$ = command(
  async (
    _,
    args: FcmNotification,
    signal: AbortSignal,
  ): Promise<FcmSendResult> => {
    const deadline = AbortSignal.any([
      signal,
      AbortSignal.timeout(FCM_TIMEOUT_MS),
    ]);
    const response = await fetch(
      `https://fcm.googleapis.com/v1/projects/${args.project}/messages:send`,
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${args.accessToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          message: {
            token: args.fcmToken,
            data: { okou: args.payload },
            android: {
              priority: "HIGH",
              ttl: "3600s",
            },
          },
        }),
        signal: deadline,
      },
    );
    signal.throwIfAborted();

    if (response.status === 200) {
      if (response.body) {
        startUntrackedBestEffortCleanup(response.body.cancel());
      }
      return { kind: "accepted" };
    }

    const body = await readBoundedResponseText(
      response,
      MAX_ERROR_RESPONSE_BYTES,
      deadline,
    );
    signal.throwIfAborted();
    return classifyFcmError(
      response.status,
      body.kind === "text" ? body.text : "",
    );
  },
);
