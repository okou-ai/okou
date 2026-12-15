import { agentPhoneRateLimitResponse$ } from "./agentphone-send-rate-limit";
import { appendIntegrationMessageFooter } from "../../lib/integration-message-footer";
import { integrationMessageSendFooterText$ } from "../services/integration-message-context.service";
import {
  integrationsWhatsappContract as contract,
  type WhatsappFile,
} from "@okouai/api-contracts/contracts/integrations-whatsapp";
import {
  whatsappConnectionCodes,
  whatsappUserLinks,
} from "@okouai/db/schema/whatsapp";
import { and, eq } from "drizzle-orm";
import { command } from "ccstate";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, queryOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import {
  isAgentPhoneApiError,
  sendAgentPhoneMessage$,
} from "../external/agentphone-client";
import {
  materializeUploadedArtifact$,
  uploadedArtifactFetchUrl$,
} from "../services/uploaded-artifact.service";
import { createAgentPhoneConnectionCode$ } from "../services/agentphone-connection-code.service";
import {
  agentPhoneReplyChunks,
  isAgentPhoneDefinitiveRejection,
  isAgentPhoneProviderNetworkError,
  normalizeAgentPhoneHandle,
  storeOutboundAgentPhoneMessage$,
} from "../services/agentphone-shared.service";
import {
  publishAgentPhoneUserChanged,
  publishAgentPhoneUserLinked,
  verifyAgentPhoneConnectSignature,
} from "../services/agentphone.service";
import { sendAgentPhoneConnectedMessages$ } from "../services/agentphone-connected-messages.service";
import { switchAgentPhoneIdentity$ } from "../services/agentphone-link.service";
import { connectWhatsappIdentity$ } from "../services/whatsapp-link.service";
import {
  loadWhatsappCompletedTask$,
  sendWhatsappTextWithTaskFallback$,
  type WhatsappCompletedTask,
} from "../services/whatsapp-task-notification.service";
import type {
  AgentPhoneConnectRequest,
  AgentPhoneConnectStatus,
} from "@okouai/api-contracts/contracts/integrations-agentphone";
import {
  isWhatsappSupportedHandle,
  whatsappConfigured,
  whatsappEnabled$,
  whatsappPhoneNumber,
} from "../services/whatsapp-config";
import { logger } from "../../lib/log";
import { env, optionalEnv } from "../../lib/env";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { settle, tapError } from "../utils";
import type { RouteEntry } from "../route-entry";

const log = logger("api:whatsapp:link");

const authOptions = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;
function notConfigured() {
  return {
    status: 503 as const,
    body: {
      error: {
        code: "NOT_CONFIGURED",
        message: "WhatsApp messaging is not configured",
      },
    },
  };
}
const isWhatsappRouteEnabled$ = command(({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  return set(whatsappEnabled$, auth.orgId, auth.userId, signal);
});

const loadLink$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (!(await set(isWhatsappRouteEnabled$, signal))) {
    return { enabled: false as const, link: null };
  }
  const [link] = await set(writeDb$)
    .select()
    .from(whatsappUserLinks)
    .where(
      and(
        eq(whatsappUserLinks.userId, auth.userId),
        eq(whatsappUserLinks.orgId, auth.orgId),
      ),
    )
    .limit(1);
  signal.throwIfAborted();
  return { enabled: true as const, link: link ?? null };
});

const requireConfiguredWhatsappSender$ = command(
  async ({ set }, signal: AbortSignal) => {
    const { enabled, link } = await set(loadLink$, signal);
    if (!enabled || !link || !isWhatsappSupportedHandle(link.phoneHandle)) {
      return {
        ok: false as const,
        response: notFound("No supported WhatsApp account is connected"),
      };
    }
    const agentphoneAgentId = optionalEnv("AGENTPHONE_AGENT_ID");
    const fromNumber = whatsappPhoneNumber();
    if (
      !agentphoneAgentId ||
      !fromNumber ||
      !(await whatsappConfigured(signal))
    ) {
      return { ok: false as const, response: notConfigured() };
    }
    return { ok: true as const, link, agentphoneAgentId, fromNumber };
  },
);

function verifiedWhatsappHandle(
  proof: AgentPhoneConnectRequest,
): string | null {
  const phoneHandle = normalizeAgentPhoneHandle(proof.phoneHandle, "whatsapp");
  return proof.channel === "whatsapp" &&
    isWhatsappSupportedHandle(phoneHandle) &&
    verifyAgentPhoneConnectSignature({
      phoneHandle,
      agentphoneAgentId: proof.agentphoneAgentId,
      timestamp: proof.timestamp,
      channel: "whatsapp",
      signature: proof.signature,
      secret: env("SECRETS_ENCRYPTION_KEY"),
    })
    ? phoneHandle
    : null;
}

const getConnectStatus$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const { enabled, link: current } = await set(loadLink$, signal);
  if (!enabled) {
    return notFound("WhatsApp integration is not enabled");
  }
  const phoneHandle = verifiedWhatsappHandle(
    get(queryOf(contract.getConnectStatus)),
  );
  if (!phoneHandle) {
    return badRequestMessage(
      "Invalid or expired WhatsApp connection link. Send /connect again.",
    );
  }
  const [requested] = await get(db$)
    .select()
    .from(whatsappUserLinks)
    .where(eq(whatsappUserLinks.phoneHandle, phoneHandle))
    .limit(1);
  signal.throwIfAborted();
  const body: AgentPhoneConnectStatus = requested
    ? requested.userId === auth.userId && requested.orgId === auth.orgId
      ? { kind: "connected", phoneHandle }
      : { kind: "phone_in_use" }
    : current
      ? { kind: "phone_mismatch", currentPhoneHandle: current.phoneHandle }
      : { kind: "connect" };
  return { status: 200 as const, body };
});

const connectWhatsapp$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (!(await set(isWhatsappRouteEnabled$, signal))) {
    return notFound("WhatsApp integration is not enabled");
  }
  const result = await get(bodyResultOf(contract.connectWhatsapp));
  signal.throwIfAborted();
  if (!result.ok) {
    return result.response;
  }
  const proof = result.data;
  const phoneHandle = verifiedWhatsappHandle(proof);
  if (!phoneHandle) {
    return badRequestMessage(
      "Invalid or expired WhatsApp connection link. Send /connect again.",
    );
  }
  if (!(await whatsappConfigured(signal))) {
    return notConfigured();
  }
  const linked = proof.replacePhoneHandle
    ? await set(
        switchAgentPhoneIdentity$,
        {
          userId: auth.userId,
          orgId: auth.orgId,
          phoneHandle,
          replacePhoneHandle: proof.replacePhoneHandle,
          channel: "whatsapp",
        },
        signal,
      )
    : await set(
        connectWhatsappIdentity$,
        { userId: auth.userId, orgId: auth.orgId, phoneHandle },
        signal,
      );
  signal.throwIfAborted();
  if (linked.kind !== "linked") {
    return conflict(
      linked.kind === "stale"
        ? "Your WhatsApp connection changed. Reload this page and try again."
        : "This WhatsApp account or workspace is already connected. Disconnect it first, or confirm the number you want to replace.",
    );
  }
  await publishAgentPhoneUserLinked(auth.userId);
  signal.throwIfAborted();
  await tapError(
    set(
      sendAgentPhoneConnectedMessages$,
      {
        userLinkId: linked.userLink.id,
        agentphoneAgentId: proof.agentphoneAgentId,
        toNumber: phoneHandle,
        channel: "whatsapp",
      },
      signal,
    ),
    (error) => {
      // Binding is already committed; a failed welcome must not undo ownership.
      log.warn("Connected WhatsApp user but confirmation failed", { error });
    },
  );
  signal.throwIfAborted();
  return { status: 200 as const, body: { phoneHandle } };
});

const getLinkStatus$ = command(async ({ set }, signal: AbortSignal) => {
  const { enabled, link } = await set(loadLink$, signal);
  if (!enabled) {
    return notFound("WhatsApp integration is not enabled");
  }
  const config = {
    agentPhoneNumber: whatsappPhoneNumber(),
    configured: await whatsappConfigured(signal),
  };
  return {
    status: 200 as const,
    body: link
      ? { ...config, linked: true as const, phoneHandle: link.phoneHandle }
      : { ...config, linked: false as const },
  };
});

const createLinkCode$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const { enabled, link } = await set(loadLink$, signal);
  if (!enabled) {
    return notFound("WhatsApp integration is not enabled");
  }
  if (!(await whatsappConfigured(signal))) {
    return notConfigured();
  }
  if (link) {
    return conflict("Your WhatsApp account is already connected");
  }
  const code = await set(
    createAgentPhoneConnectionCode$,
    {
      userId: auth.userId,
      orgId: auth.orgId,
      secret: env("SECRETS_ENCRYPTION_KEY"),
      channel: "whatsapp",
    },
    signal,
  );
  return {
    status: 200 as const,
    body: { code: code.code, expiresAt: code.expiresAt.toISOString() },
  };
});

const unlink$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (!(await set(isWhatsappRouteEnabled$, signal))) {
    return notFound("WhatsApp integration is not enabled");
  }
  const db = set(writeDb$);
  await db
    .delete(whatsappConnectionCodes)
    .where(
      and(
        eq(whatsappConnectionCodes.userId, auth.userId),
        eq(whatsappConnectionCodes.orgId, auth.orgId),
      ),
    );
  signal.throwIfAborted();
  await db
    .delete(whatsappUserLinks)
    .where(
      and(
        eq(whatsappUserLinks.userId, auth.userId),
        eq(whatsappUserLinks.orgId, auth.orgId),
      ),
    );
  signal.throwIfAborted();
  await publishAgentPhoneUserChanged(auth.userId);
  signal.throwIfAborted();
  return { status: 204 as const, body: undefined };
});

const sendMessageParts$ = command(
  async (
    { set },
    args: {
      readonly text: string;
      readonly agentphoneAgentId: string;
      readonly fromNumber: string;
      readonly link: { readonly id: string; readonly phoneHandle: string };
      readonly completedTask?: WhatsappCompletedTask;
    },
    signal: AbortSignal,
  ) => {
    const messages: { id: string }[] = [];
    let template: "okou_task_completed" | undefined;
    for (const body of agentPhoneReplyChunks(args.text, "whatsapp")) {
      const sent = await settle(
        set(
          sendWhatsappTextWithTaskFallback$,
          {
            agentphoneAgentId: args.agentphoneAgentId,
            toNumber: args.link.phoneHandle,
            body,
            completedTask:
              messages.length === 0 ? args.completedTask : undefined,
          },
          signal,
        ),
        signal,
      );
      if (!sent.ok) {
        const limited = set(agentPhoneRateLimitResponse$, sent.error, messages);
        if (limited) {
          return limited;
        }
        if (!isAgentPhoneProviderNetworkError(sent.error)) {
          throw sent.error;
        }
        const rejected = isAgentPhoneDefinitiveRejection(sent.error);
        const rejectedStatus =
          rejected && isAgentPhoneApiError(sent.error) ? sent.error.status : 0;
        return {
          status: rejected ? (400 as const) : (502 as const),
          body: {
            acceptedMessages: messages,
            delivery: rejected ? ("failed" as const) : ("unknown" as const),
            error: {
              code: "WHATSAPP_SEND_FAILED",
              message: `${rejected ? `WhatsApp rejected the message (HTTP ${rejectedStatus}).` : "The latest WhatsApp send has an unknown delivery outcome. Do not retry it automatically."} ${messages.length} part(s) accepted${
                messages.length
                  ? ` (${messages
                      .map((message) => {
                        return message.id;
                      })
                      .join(", ")})`
                  : ""
              }. Outside the 24-hour service window, an approved template is required.`,
            },
          },
        };
      }
      await set(storeOutboundAgentPhoneMessage$, {
        agentphoneMessageId: sent.value.message.id,
        conversationId: null,
        agentphoneAgentId: args.agentphoneAgentId,
        userLinkId: args.link.id,
        phoneHandle: args.link.phoneHandle,
        fromNumber: sent.value.message.fromNumber ?? args.fromNumber,
        toNumber: sent.value.message.toNumber,
        body: sent.value.body,
        channel: "whatsapp",
        userChannel: "whatsapp",
        visibilityRecipients: [],
      });
      signal.throwIfAborted();
      messages.push({ id: sent.value.message.id });
      if (sent.value.template) {
        template = sent.value.template;
        break;
      }
    }
    return {
      status: 200 as const,
      body: {
        channel: "whatsapp" as const,
        toNumber: args.link.phoneHandle,
        messages,
        ...(template ? { template } : {}),
      },
    };
  },
);

const sendMessage$ = command(async ({ get, set }, signal: AbortSignal) => {
  const result = await get(bodyResultOf(contract.sendMessage));
  signal.throwIfAborted();
  if (!result.ok) {
    return result.response;
  }
  const sender = await set(requireConfiguredWhatsappSender$, signal);
  if (!sender.ok) {
    return sender.response;
  }
  const { link, agentphoneAgentId, fromNumber } = sender;
  const auth = get(organizationAuthContext$);
  const completedTask =
    result.data.taskCompleted && "runId" in auth
      ? await set(
          loadWhatsappCompletedTask$,
          {
            runId: auth.runId,
            userId: auth.userId,
            orgId: auth.orgId,
          },
          signal,
        )
      : undefined;
  if (result.data.taskCompleted && !completedTask) {
    return badRequestMessage(
      "Task-completion notifications require a current run with an owned chat thread",
    );
  }
  const footerText = await get(integrationMessageSendFooterText$);
  signal.throwIfAborted();
  return await set(
    sendMessageParts$,
    {
      text: appendIntegrationMessageFooter(result.data.text, footerText),
      agentphoneAgentId,
      fromNumber,
      link,
      completedTask,
    },
    signal,
  );
});

function whatsappFileSendFailure(error: unknown, file: WhatsappFile) {
  if (!isAgentPhoneProviderNetworkError(error)) {
    throw error;
  }
  const rejected = isAgentPhoneApiError(error) && error.status < 500;
  return {
    status: rejected ? (400 as const) : (502 as const),
    body: {
      file,
      delivery: rejected ? ("failed" as const) : ("unknown" as const),
      error: {
        code: "WHATSAPP_SEND_FAILED",
        message: rejected
          ? `WhatsApp rejected the file (HTTP ${error.status}). Check the file type and the 24-hour service window before another send. The uploaded artifact remains available.`
          : "The WhatsApp file send has an unknown delivery outcome. Do not retry it automatically. The uploaded artifact remains available.",
      },
    },
  };
}

const sendUploadedFile$ = command(async ({ get, set }, signal: AbortSignal) => {
  const result = await get(bodyResultOf(contract.sendUploadedFile));
  signal.throwIfAborted();
  if (!result.ok) {
    return result.response;
  }
  const auth = get(organizationAuthContext$);
  const sender = await set(requireConfiguredWhatsappSender$, signal);
  if (!sender.ok) {
    return sender.response;
  }
  const { link, agentphoneAgentId, fromNumber } = sender;
  const object = await set(
    materializeUploadedArtifact$,
    {
      userId: auth.userId,
      orgId: auth.orgId,
      id: result.data.fileId,
    },
    signal,
  );
  signal.throwIfAborted();
  if (!object) {
    return notFound("Uploaded file not found");
  }
  const file = {
    id: result.data.fileId,
    filename: object.filename,
    contentType: object.contentType,
    size: object.size,
    url: object.url,
  };
  if (object.contentType.startsWith("audio/") && result.data.caption) {
    return {
      status: 400 as const,
      body: {
        file,
        delivery: "failed" as const,
        error: {
          code: "WHATSAPP_AUDIO_CAPTION_UNSUPPORTED",
          message:
            "WhatsApp audio cannot carry a caption. Send the audio without --text and send any text separately.",
        },
      },
    };
  }
  const fetchUrl = await set(uploadedArtifactFetchUrl$, object, signal);
  signal.throwIfAborted();
  const footerText = object.contentType.startsWith("audio/")
    ? undefined
    : await get(integrationMessageSendFooterText$);
  signal.throwIfAborted();
  const caption = appendIntegrationMessageFooter(
    result.data.caption,
    footerText,
    1024,
  );
  const sent = await settle(
    set(
      sendAgentPhoneMessage$,
      {
        agentphoneAgentId,
        toNumber: link.phoneHandle,
        channel: "whatsapp",
        body: caption,
        mediaUrls: [fetchUrl],
      },
      signal,
    ),
    signal,
  );
  if (!sent.ok) {
    const limited = set(agentPhoneRateLimitResponse$, sent.error);
    if (limited) {
      return { ...limited, body: { ...limited.body, file } };
    }
    return whatsappFileSendFailure(sent.error, file);
  }
  // Archive the accepted effect before cancellation can hide its receipt.
  await set(storeOutboundAgentPhoneMessage$, {
    agentphoneMessageId: sent.value.id,
    conversationId: null,
    agentphoneAgentId,
    userLinkId: link.id,
    phoneHandle: link.phoneHandle,
    fromNumber: sent.value.fromNumber ?? fromNumber,
    toNumber: sent.value.toNumber,
    body: caption,
    mediaUrl: object.url,
    channel: "whatsapp",
    userChannel: "whatsapp",
    visibilityRecipients: [],
  });
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      channel: "whatsapp" as const,
      toNumber: link.phoneHandle,
      messages: [{ id: sent.value.id }],
      file,
    },
  };
});

export const integrationsWhatsappRoutes: readonly RouteEntry[] = [
  {
    route: contract.getConnectStatus,
    handler: authRoute(authOptions, getConnectStatus$),
  },
  {
    route: contract.connectWhatsapp,
    handler: authRoute(authOptions, connectWhatsapp$),
  },
  {
    route: contract.sendUploadedFile,
    handler: authRoute(
      { ...authOptions, requiredCapability: "whatsapp:file:write" },
      sendUploadedFile$,
    ),
  },
  {
    route: contract.getLinkStatus,
    handler: authRoute(authOptions, getLinkStatus$),
  },
  {
    route: contract.createLinkCode,
    handler: authRoute(authOptions, createLinkCode$),
  },
  { route: contract.unlink, handler: authRoute(authOptions, unlink$) },
  {
    route: contract.sendMessage,
    handler: authRoute(
      { ...authOptions, requiredCapability: "whatsapp:write" },
      sendMessage$,
    ),
  },
];
