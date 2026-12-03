import {
  CLIENT_TYPE_CLI,
  CLIENT_TYPE_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { request$ } from "../context/hono";
import { agentPhoneRateLimitResponse$ } from "./agentphone-send-rate-limit";
import { resolveAudioUploadContentType } from "@okouai/core/upload-content-type";
import { appendIntegrationMessageFooter } from "../../lib/integration-message-footer";
import { integrationMessageSendFooterText$ } from "../services/integration-message-context.service";
import { agentphoneMessages } from "@okouai/db/schema/agentphone-message";
import { agentPhoneMessageVisibleTo } from "../services/agentphone-message-access";
import { agentphoneUserLinks } from "@okouai/db/schema/agentphone-user-link";
import { and, desc, eq, isNotNull } from "drizzle-orm";
import { command } from "ccstate";
import { optionalEnv } from "../../lib/env";
import {
  integrationsPhoneUploadCompleteContract,
  PHONE_UPLOAD_RATE_LIMIT_STATUS_HEADER,
  type PhoneUploadCompleteBody,
  type PhoneUploadCompleteResponse,
} from "@okouai/api-contracts/contracts/integrations";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { db$ } from "../external/db";
import {
  getAgentPhoneConversationParticipants,
  isAgentPhoneApiError,
  isAgentPhoneVoiceMemoConflict,
  captureAgentPhoneSend$,
} from "../external/agentphone-client";
import {
  materializeUploadedArtifact$,
  uploadedArtifactFetchUrl$,
} from "../services/uploaded-artifact.service";
import {
  agentPhoneChannelForLinkedHandle,
  normalizeAgentPhoneHandle,
  storeOutboundAgentPhoneMessage$,
} from "../services/agentphone.service";
import {
  resolveAgentPhoneParticipantVisibilityRecipients$,
  type AgentPhoneMessageVisibilityRecipient,
} from "../services/agentphone-shared.service";
import type { RouteEntry } from "../route-entry";
import { settle, settleIncludingAbort } from "../utils";

function routeError<Status extends 400 | 401 | 403 | 404 | 502>(
  status: Status,
  message: string,
  code: string,
) {
  return { status, body: { error: { message, code } } };
}

function uploadedFileNotFound() {
  return routeError(404, "Uploaded file not found", "NOT_FOUND");
}

function phoneUploadMimetype(
  filename: string,
  storedType: string,
  suppliedType?: string,
) {
  const resolvedType = resolveAudioUploadContentType(filename, storedType);
  return resolvedType.toLowerCase().startsWith("audio/")
    ? resolvedType
    : (suppliedType ?? resolvedType);
}

interface PhoneFileDestination {
  readonly userLinkId: string;
  readonly phoneHandle: string;
  readonly userChannel: ReturnType<typeof agentPhoneChannelForLinkedHandle>;
  readonly agentphoneAgentId: string;
  readonly group?: PhoneFileGroup;
  readonly toNumber: string;
}

interface PhoneFileGroup {
  readonly groupId: string;
  readonly conversationId: string;
  readonly agentphoneAgentId: string;
  readonly visibilityRecipients: readonly AgentPhoneMessageVisibilityRecipient[];
}

const resolvePhoneFileGroup$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly groupId: string;
      readonly agentphoneAgentId?: string;
    },
    signal: AbortSignal,
  ) => {
    const [group] = await get(db$)
      .select({
        conversationId: agentphoneMessages.conversationId,
        agentphoneAgentId: agentphoneMessages.agentphoneAgentId,
      })
      .from(agentphoneMessages)
      .where(
        and(
          eq(agentphoneMessages.groupId, args.groupId),
          eq(agentphoneMessages.channel, "imessage"),
          isNotNull(agentphoneMessages.conversationId),
          agentPhoneMessageVisibleTo(args),
          args.agentphoneAgentId
            ? eq(agentphoneMessages.agentphoneAgentId, args.agentphoneAgentId)
            : undefined,
        ),
      )
      .orderBy(
        desc(agentphoneMessages.receivedAt),
        desc(agentphoneMessages.createdAt),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!group?.conversationId) {
      return {
        ok: false as const,
        response: routeError(404, "iMessage group not found", "NOT_FOUND"),
      };
    }

    const roster = await settle(
      getAgentPhoneConversationParticipants(
        { conversationId: group.conversationId },
        signal,
      ),
      signal,
    );
    if (!roster.ok) {
      if (isAgentPhoneApiError(roster.error) && roster.error.status === 404) {
        return {
          ok: false as const,
          response: routeError(404, "iMessage group not found", "NOT_FOUND"),
        };
      }
      if (
        isAgentPhoneApiError(roster.error) ||
        roster.error instanceof TypeError ||
        roster.error instanceof SyntaxError
      ) {
        return {
          ok: false as const,
          response: routeError(
            502,
            "Unable to verify current iMessage group membership",
            "BAD_GATEWAY",
          ),
        };
      }
      throw roster.error;
    }
    const visibilityRecipients = await set(
      resolveAgentPhoneParticipantVisibilityRecipients$,
      roster.value,
      signal,
    );
    if (
      !visibilityRecipients.some((recipient) => {
        return (
          recipient.orgId === args.orgId && recipient.userId === args.userId
        );
      })
    ) {
      return {
        ok: false as const,
        response: routeError(
          403,
          "Your connected phone must be a current member of this iMessage group",
          "FORBIDDEN",
        ),
      };
    }
    return {
      ok: true as const,
      group: {
        groupId: args.groupId,
        conversationId: group.conversationId,
        agentphoneAgentId: group.agentphoneAgentId,
        visibilityRecipients,
      } satisfies PhoneFileGroup,
    };
  },
);

const deliverUploadPart$ = command(
  async (
    { set },
    destination: PhoneFileDestination,
    body: string,
    media: { fetchUrl: string; archiveUrl: string } | undefined,
    signal: AbortSignal,
  ) => {
    const sent = await set(
      captureAgentPhoneSend$,
      {
        agentphoneAgentId: destination.agentphoneAgentId,
        toNumber: destination.toNumber,
        body,
        mediaUrl: media?.fetchUrl,
      },
      signal,
    );
    if (!sent.ok) {
      return sent;
    }
    const message = sent.value;
    // The provider has accepted the effect. Finish recording its receipt even
    // if the request was cancelled before the next part could start.
    const archive = set(storeOutboundAgentPhoneMessage$, {
      agentphoneMessageId: message.id,
      conversationId: destination.group?.conversationId ?? null,
      groupId: destination.group?.groupId,
      agentphoneAgentId: destination.agentphoneAgentId,
      userLinkId: destination.userLinkId,
      phoneHandle: destination.phoneHandle,
      fromNumber: message.fromNumber ?? "",
      toNumber: destination.group?.groupId ?? message.toNumber,
      body,
      channel: message.channel,
      userChannel: destination.userChannel,
      mediaUrl: media?.archiveUrl,
      visibilityRecipients: destination.group?.visibilityRecipients ?? [],
    });
    return {
      ok: true as const,
      message,
      archived: (await settleIncludingAbort(archive)).ok,
    };
  },
);

const uploadSendFailure$ = command(
  ({ get, set }, error: unknown, audioId?: string) => {
    const acceptedMessages = audioId ? [{ id: audioId }] : [];
    const limited = set(agentPhoneRateLimitResponse$, error, acceptedMessages);
    if (limited) {
      const request = get(request$);
      // Older Phone upload CLIs only render receipts for 400/502. Remove after
      // their sessions finish and old rollback/explicit CLI builds retire (#53087).
      if (
        request.header(CLIENT_TYPE_HEADER) === CLIENT_TYPE_CLI &&
        request.header(PHONE_UPLOAD_RATE_LIMIT_STATUS_HEADER) !== "429"
      ) {
        return {
          status: 400 as const,
          body: {
            ...limited.body,
            error: {
              ...limited.body.error,
              message: `AgentPhone returned HTTP 429. ${limited.body.error.message}`,
            },
          },
        };
      }
      return limited;
    }
    const rejected =
      isAgentPhoneApiError(error) &&
      error.status >= 400 &&
      error.status < 500 &&
      error.status !== 408 &&
      error.code !== "DELIVERY_UNCONFIRMED";
    const part = audioId ? "caption" : "file";
    const reason = rejected
      ? `AgentPhone rejected the ${part} (HTTP ${error.status}).`
      : `The ${part} send has an unknown outcome. Do not retry it automatically.`;
    return {
      status: rejected ? (400 as const) : (502 as const),
      body: {
        error: {
          code: "AGENTPHONE_ERROR",
          message: audioId
            ? `Audio accepted (id: ${audioId}). ${reason} Do not resend the audio.`
            : reason,
        },
        acceptedMessages,
        delivery: rejected ? ("failed" as const) : ("unknown" as const),
      },
    };
  },
);

function uploadPartNotSent(reason: string, audioId?: string) {
  return {
    status: 502 as const,
    body: {
      error: {
        code: audioId ? "PHONE_CAPTION_NOT_SENT" : "PHONE_UPLOAD_NOT_SENT",
        message: audioId
          ? `Audio accepted (id: ${audioId}). ${reason} The caption was not sent. Do not resend the audio.`
          : `${reason} Neither the audio nor the caption was sent.`,
      },
      acceptedMessages: audioId ? [{ id: audioId }] : [],
      delivery: "not_sent" as const,
    },
  };
}

/** Keep provider receipts visible even when recording an accepted effect fails. */
function uploadArchiveFailure(acceptedIds: string[], captionPending: boolean) {
  return {
    status: 502 as const,
    body: {
      error: {
        code: "PHONE_UPLOAD_ARCHIVE_FAILED",
        message: `AgentPhone accepted ${acceptedIds.join(", ")} but recording the receipt failed. ${captionPending ? "The caption was not sent. " : ""}Do not resend accepted messages.`,
      },
      acceptedMessages: acceptedIds.map((id) => {
        return { id };
      }),
      delivery: captionPending ? ("not_sent" as const) : ("accepted" as const),
    },
  };
}

const phoneNotConnected = routeError(
  404,
  "No phone is connected to this Okou account",
  "NOT_FOUND",
);

const resolvePhoneFileDestination$ = command(
  async (
    { get, set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly groupId?: string;
      readonly agentphoneAgentId?: string;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const db = get(db$);
    const [userLink] = await db
      .select()
      .from(agentphoneUserLinks)
      .where(
        and(
          eq(agentphoneUserLinks.userId, args.userId),
          eq(agentphoneUserLinks.orgId, args.orgId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!userLink) {
      return { ok: false as const, response: phoneNotConnected };
    }
    const phoneHandle = userLink.phoneHandle;
    const groupId = args.groupId;
    let group: PhoneFileGroup | undefined;
    if (groupId) {
      const resolved = await set(
        resolvePhoneFileGroup$,
        {
          orgId: args.orgId,
          userId: args.userId,
          groupId,
          agentphoneAgentId: args.agentphoneAgentId,
        },
        signal,
      );
      if (!resolved.ok) {
        return resolved;
      }
      group = resolved.group;
    }
    const userChannel = group
      ? "imessage"
      : agentPhoneChannelForLinkedHandle(phoneHandle);

    let agentphoneAgentId = group?.agentphoneAgentId;
    if (!group) {
      const [message] = await db
        .select({ agentphoneAgentId: agentphoneMessages.agentphoneAgentId })
        .from(agentphoneMessages)
        .where(
          and(
            eq(agentphoneMessages.agentphoneUserLinkId, userLink.id),
            args.agentphoneAgentId
              ? eq(agentphoneMessages.agentphoneAgentId, args.agentphoneAgentId)
              : undefined,
            eq(
              agentphoneMessages.phoneHandle,
              normalizeAgentPhoneHandle(phoneHandle, userChannel),
            ),
          ),
        )
        .orderBy(desc(agentphoneMessages.createdAt))
        .limit(1);
      signal.throwIfAborted();
      agentphoneAgentId =
        args.agentphoneAgentId &&
        args.agentphoneAgentId === optionalEnv("AGENTPHONE_AGENT_ID")
          ? args.agentphoneAgentId
          : message?.agentphoneAgentId;
    }
    if (!agentphoneAgentId) {
      return {
        ok: false as const,
        response: routeError(404, "Phone agent not found", "NOT_FOUND"),
      };
    }

    return {
      ok: true as const,
      destination: {
        userLinkId: userLink.id,
        phoneHandle,
        userChannel,
        agentphoneAgentId,
        group,
        toNumber: group?.groupId ?? phoneHandle,
      },
    };
  },
);

const recheckPhoneFileDestination$ = command(
  async (
    { get, set },
    destination: PhoneFileDestination,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    // Each follow-up send needs the original binding and its current grants.
    const current = await settleIncludingAbort(
      set(
        resolvePhoneFileDestination$,
        {
          userId: auth.userId,
          orgId: auth.orgId,
          groupId: destination.group?.groupId,
          agentphoneAgentId: destination.agentphoneAgentId,
        },
        signal,
      ),
    );
    if (signal.aborted) {
      return { ok: false as const, reason: "The request ended." };
    }
    if (!current.ok || !current.value.ok) {
      return {
        ok: false as const,
        reason: "The original destination could not be verified.",
      };
    }
    const target = current.value.destination;
    if (
      target.userLinkId !== destination.userLinkId ||
      target.toNumber !== destination.toNumber ||
      target.agentphoneAgentId !== destination.agentphoneAgentId ||
      target.group?.conversationId !== destination.group?.conversationId
    ) {
      return {
        ok: false as const,
        reason: "The original destination changed.",
      };
    }
    return { ok: true as const, destination: target };
  },
);

const deliverCaption$ = command(
  async (
    { set },
    destination: PhoneFileDestination,
    receipt: PhoneUploadCompleteResponse,
    caption: string,
    signal: AbortSignal,
  ) => {
    const current = await set(
      recheckPhoneFileDestination$,
      destination,
      signal,
    );
    if (!current.ok) {
      return uploadPartNotSent(current.reason, receipt.messageId);
    }
    const text = await set(
      deliverUploadPart$,
      current.destination,
      caption,
      undefined,
      signal,
    );
    if (!text.ok) {
      return set(uploadSendFailure$, text.error, receipt.messageId);
    }
    if (!text.archived) {
      return uploadArchiveFailure([receipt.messageId, text.message.id], false);
    }
    return {
      status: 200 as const,
      body: { ...receipt, captionMessageId: text.message.id },
    };
  },
);

const complete$ = command(
  async (
    { get, set },
    body: PhoneUploadCompleteBody & { readonly groupId?: string },
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const runId = "runId" in auth ? auth.runId : undefined;

    const object = await set(
      materializeUploadedArtifact$,
      { userId: auth.userId, orgId: auth.orgId, id: body.uploadId, runId },
      signal,
    );
    if (!object) {
      return uploadedFileNotFound();
    }

    const resolved = await set(
      resolvePhoneFileDestination$,
      {
        userId: auth.userId,
        orgId: auth.orgId,
        groupId: body.groupId,
        agentphoneAgentId: body.agentphoneAgentId,
      },
      signal,
    );
    if (!resolved.ok) {
      return resolved.response;
    }
    const destination = resolved.destination;

    const mimetype = phoneUploadMimetype(
      object.filename,
      object.contentType,
      body.contentType,
    );
    const audio = mimetype.toLowerCase().startsWith("audio/");
    const caption = body.caption?.trim() ? body.caption : "";
    let separateCaption =
      audio && destination.userChannel === "imessage" && caption !== "";
    let fileBody = separateCaption ? "" : caption;
    if (!audio) {
      fileBody = appendIntegrationMessageFooter(
        body.caption,
        await get(integrationMessageSendFooterText$),
      );
      signal.throwIfAborted();
    }

    const fetchUrl = await set(uploadedArtifactFetchUrl$, object, signal);
    signal.throwIfAborted();
    const media = { fetchUrl, archiveUrl: object.url };
    let file = await set(
      deliverUploadPart$,
      destination,
      fileBody,
      media,
      signal,
    );
    if (
      !file.ok &&
      audio &&
      fileBody &&
      isAgentPhoneVoiceMemoConflict(file.error)
    ) {
      // A phone number alone does not identify the transport. This exact 400
      // rejected the combined message before accepting either part.
      const current = await set(
        recheckPhoneFileDestination$,
        destination,
        signal,
      );
      if (!current.ok) {
        return uploadPartNotSent(current.reason);
      }
      separateCaption = true;
      file = await set(
        deliverUploadPart$,
        current.destination,
        "",
        media,
        signal,
      );
    }
    if (!file.ok) {
      return set(uploadSendFailure$, file.error);
    }
    const sent = file.message;
    if (!file.archived) {
      return uploadArchiveFailure([sent.id], separateCaption);
    }
    const receipt = {
      messageId: sent.id,
      channel: sent.channel,
      toNumber: destination.group?.groupId ?? sent.toNumber,
      filename: object.filename,
      mimetype,
      size: object.size,
      url: object.url,
    };
    if (!separateCaption) {
      return { status: 200 as const, body: receipt };
    }

    return await set(deliverCaption$, destination, receipt, caption, signal);
  },
);

function createCompleteHandler(
  route:
    | typeof integrationsPhoneUploadCompleteContract.complete
    | typeof integrationsPhoneUploadCompleteContract.completeGroup,
) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const bodyResult = await get(bodyResultOf(route));
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    return await set(complete$, bodyResult.data, signal);
  });
}

const phoneWriteAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "phone:write",
} as const;

export const integrationsPhoneUploadCompleteRoutes: readonly RouteEntry[] = [
  {
    route: integrationsPhoneUploadCompleteContract.complete,
    handler: authRoute(
      phoneWriteAuth,
      createCompleteHandler(integrationsPhoneUploadCompleteContract.complete),
    ),
  },
  {
    route: integrationsPhoneUploadCompleteContract.completeGroup,
    handler: authRoute(
      phoneWriteAuth,
      createCompleteHandler(
        integrationsPhoneUploadCompleteContract.completeGroup,
      ),
    ),
  },
];
