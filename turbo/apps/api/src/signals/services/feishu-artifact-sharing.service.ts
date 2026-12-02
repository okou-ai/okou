import { command } from "ccstate";
import { createHash } from "node:crypto";
import { and, eq, inArray } from "drizzle-orm";
import { literal, object, string, url, enum as zEnum } from "zod";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { feishuOrgEvents } from "@okouai/db/schema/feishu-org-event";
import {
  channelSharingRevision,
  refreshedSharingNotice,
} from "./artifact-channel-policy";
import { mapConcurrent } from "../../lib/map-concurrent";
import { db$, writeDb$ } from "../external/db";
import { clerk$ } from "../external/clerk";
import { findClerkUser } from "../external/clerk-users";
import {
  resolveFeishuRequestCredentials$,
  feishuTokenUpdateValues,
} from "../external/feishu-client";
import {
  fetchFeishuArtifactMembers,
  sendFeishuArtifactPrompt,
  uploadFeishuArtifactPreviewImage,
  type FeishuArtifactCredentials,
} from "../external/feishu-artifact-client";
import { readArtifactPreviewBytes$ } from "../external/s3";
import {
  feishuArtifactCard,
  signFeishuArtifactShare,
  verifyFeishuArtifactShare,
  FEISHU_ARTIFACT_SHARE_ACTION,
  type FeishuArtifactShareState,
} from "../../lib/feishu-artifact-sharing";
import {
  artifactChannelMemberAccess$,
  type ArtifactChannelRecipient,
} from "./artifact-channel-access.service";
import { artifactChannelPreview$ } from "./artifact-channel-preview.service";
import {
  channelSharingResource$,
  channelSharingUrl$,
  resolveChannelSharingResource$,
  type ChannelSharingResource,
} from "./artifact-channel-resource.service";
import { grantArtifactChannelMembers$ } from "./artifact-channel-grants.service";
import { consumeHostedSiteSharingQuota$ } from "./hosted-site-sharing-quota.service";
import { updateArtifactVisibility$ } from "./artifact-access.service";
import type { FeishuInstallationConfig } from "./feishu-config";
import { settle } from "../utils";
import { readFeishuArtifactMessageSender } from "./feishu-conversation-access.service";

const previewEventSchema = object({
  operator: object({ open_id: string().min(1), tenant_key: string().min(1) }),
  host: literal("im_message"),
  context: object({
    url: url(),
    preview_token: string().min(1),
    open_message_id: string().min(1),
    open_chat_id: string().min(1),
  }),
});

const actor$ = command(
  async (
    { get },
    args: { readonly installationId: string; readonly openId: string },
    signal: AbortSignal,
  ) => {
    const [connection] = await get(db$)
      .select({ userId: feishuOrgConnections.userId })
      .from(feishuOrgConnections)
      .where(
        and(
          eq(feishuOrgConnections.installationId, args.installationId),
          eq(feishuOrgConnections.feishuOpenId, args.openId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!connection) {
      return null;
    }
    const user = await findClerkUser(get(clerk$), connection.userId, signal);
    return user && !user.banned ? connection : null;
  },
);

const authorizedFeishuReader$ = command(
  async (
    { set },
    resource: ChannelSharingResource,
    installationId: string,
    openId: string,
    signal: AbortSignal,
  ) => {
    const actor = await set(actor$, { installationId, openId }, signal);
    if (!actor) {
      return null;
    }
    const access = await set(
      artifactChannelMemberAccess$,
      { resource, memberId: openId, userId: actor.userId, email: undefined },
      signal,
    );
    return access.kind === "covered" ? actor : null;
  },
);

export const feishuArtifactSharingCredentials$ = command(
  async ({ get, set }, installationId: string, signal: AbortSignal) => {
    const [installation] = await get(db$)
      .select()
      .from(feishuOrgInstallations)
      .where(eq(feishuOrgInstallations.id, installationId))
      .limit(1);
    signal.throwIfAborted();
    if (!installation) {
      return null;
    }
    const credentials = await set(
      resolveFeishuRequestCredentials$,
      installation,
      signal,
    );
    if (credentials.refreshedToken) {
      await set(writeDb$)
        .update(feishuOrgInstallations)
        .set(feishuTokenUpdateValues(credentials.refreshedToken))
        .where(eq(feishuOrgInstallations.id, installation.id));
      signal.throwIfAborted();
    }
    return credentials.context;
  },
);

interface FeishuCoverage {
  readonly recipients: readonly ArtifactChannelRecipient[];
  readonly unresolved: readonly string[];
  readonly complete: boolean;
  readonly canPrompt: boolean;
}

const coverage$ = command(
  async (
    { get, set },
    args: {
      readonly credentials: FeishuArtifactCredentials;
      readonly resource: ChannelSharingResource;
      readonly installationId: string;
      readonly openId: string;
      readonly chatId: string;
    },
    signal: AbortSignal,
  ): Promise<FeishuCoverage> => {
    const listed = await settle(
      fetchFeishuArtifactMembers(args.credentials, args.chatId, signal),
      signal,
    );
    if (!listed.ok || !listed.value?.includes(args.openId)) {
      return {
        complete: false,
        canPrompt: !listed.ok,
        recipients: [],
        unresolved: [],
      };
    }
    const connections = await get(db$)
      .select({
        openId: feishuOrgConnections.feishuOpenId,
        userId: feishuOrgConnections.userId,
      })
      .from(feishuOrgConnections)
      .where(
        and(
          eq(feishuOrgConnections.installationId, args.installationId),
          inArray(feishuOrgConnections.feishuOpenId, [...listed.value]),
        ),
      );
    signal.throwIfAborted();
    const members = new Map(
      connections.map((connection) => {
        return [connection.openId, connection.userId];
      }),
    );
    const recipients: ArtifactChannelRecipient[] = [];
    const unresolved: string[] = [];
    const emails = new Set<string>();
    const otherMembers = listed.value.filter((openId) => {
      return openId !== args.openId;
    });
    const checked = await mapConcurrent(otherMembers, 10, async (openId) => {
      const result = await settle(
        set(
          artifactChannelMemberAccess$,
          {
            resource: args.resource,
            memberId: openId,
            userId: members.get(openId),
            email: undefined,
          },
          signal,
        ),
        signal,
      );
      return { openId, result };
    });
    signal.throwIfAborted();
    for (const { openId, result } of checked) {
      if (
        !result.ok ||
        result.value.kind === "unknown" ||
        result.value.kind === "invited"
      ) {
        unresolved.push(openId);
        continue;
      }
      if (
        result.value.kind === "recipient" &&
        !emails.has(result.value.value.email)
      ) {
        emails.add(result.value.value.email);
        recipients.push(result.value.value);
      }
    }
    return { complete: true, canPrompt: true, recipients, unresolved };
  },
);

function feishuSharingCard(
  state: FeishuArtifactShareState,
  resource: ChannelSharingResource,
  coverage: FeishuCoverage,
  notice?: string,
) {
  const complete =
    coverage.complete &&
    !coverage.recipients.length &&
    !coverage.unresolved.length;
  const missing = coverage.recipients.length;
  const unknown = coverage.unresolved.length;
  const text = complete
    ? "All current chat members already have access."
    : coverage.complete
      ? [
          missing &&
            `${missing} chat ${missing === 1 ? "member needs" : "members need"} access.`,
          unknown &&
            `Access could not be confirmed for ${unknown} ${unknown === 1 ? "member" : "members"}.`,
          "Later joins and departures do not change grants.",
        ]
          .filter(Boolean)
          .join(" ")
      : "Current chat members could not be verified.";
  return feishuArtifactCard({
    title: resource.title,
    text: [notice, text].filter(Boolean).join(" "),
    share:
      coverage.canPrompt && !complete && resource.audience !== "public"
        ? {
            token: signFeishuArtifactShare(
              state,
              channelSharingRevision(resource),
            ),
            audience: resource.audience,
          }
        : undefined,
  });
}

export const promptFeishuArtifactSharing$ = command(
  async (
    { get, set },
    state: FeishuArtifactShareState,
    signal: AbortSignal,
  ) => {
    const actor = await set(
      actor$,
      { installationId: state.installationId, openId: state.openId },
      signal,
    );
    const resource =
      actor?.userId === state.userId
        ? await set(channelSharingResource$, state, signal)
        : null;
    if (
      !resource ||
      resource.orgId !== state.orgId ||
      resource.audience === "public"
    ) {
      return;
    }
    // A reader may pull the same preview repeatedly. Send one owner prompt per message and artifact.
    const receiptId = `artifact-sharing:${createHash("sha256")
      .update(
        JSON.stringify([state.chatId, state.messageId, state.kind, state.id]),
      )
      .digest("hex")}`;
    const [existing] = await get(db$)
      .select({ eventId: feishuOrgEvents.eventId })
      .from(feishuOrgEvents)
      .where(
        and(
          eq(feishuOrgEvents.installationId, state.installationId),
          eq(feishuOrgEvents.eventId, receiptId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (existing) {
      return;
    }
    const limited = await set(
      consumeHostedSiteSharingQuota$,
      { userId: resource.userId, orgId: resource.orgId, kind: "search" },
      signal,
    );
    if (limited !== null) {
      return;
    }
    const credentials = await set(
      feishuArtifactSharingCredentials$,
      state.installationId,
      signal,
    );
    if (!credentials) {
      return;
    }
    const coverage = await set(
      coverage$,
      { ...state, resource, credentials },
      signal,
    );
    if (!coverage.canPrompt) {
      return;
    }
    if (
      coverage.complete &&
      coverage.recipients.length === 0 &&
      coverage.unresolved.length === 0
    ) {
      return;
    }
    const [receipt] = await set(writeDb$)
      .insert(feishuOrgEvents)
      .values({ installationId: state.installationId, eventId: receiptId })
      .onConflictDoNothing()
      .returning({ eventId: feishuOrgEvents.eventId });
    signal.throwIfAborted();
    if (!receipt) {
      return;
    }
    await sendFeishuArtifactPrompt(
      credentials,
      {
        chatId: state.chatId,
        openId: state.openId,
        card: feishuSharingCard(state, resource, coverage),
      },
      signal,
    );
  },
);

/** Feishu/Lark request previews independently for each viewer; never reuse an owner's result for other viewers. */
export const prepareFeishuArtifactPreview$ = command(
  async (
    { set },
    args: {
      readonly event: unknown;
      readonly tenantKey: string;
      readonly config: FeishuInstallationConfig;
    },
    signal: AbortSignal,
  ) => {
    const parsed = previewEventSchema.safeParse(args.event);
    if (
      !parsed.success ||
      parsed.data.operator.tenant_key !== args.tenantKey ||
      (args.config.tenantKey !== null &&
        args.config.tenantKey !== args.tenantKey)
    ) {
      return null;
    }
    const event = parsed.data;
    const resource = await set(
      resolveChannelSharingResource$,
      { url: event.context.url },
      signal,
    );
    if (!resource) {
      return null;
    }
    const installationId = args.config.id;
    const readerId = event.operator.open_id;
    const reader =
      resource.audience === "public"
        ? null
        : await set(
            authorizedFeishuReader$,
            resource,
            installationId,
            readerId,
            signal,
          );
    if (resource.audience !== "public" && !reader) {
      return null;
    }
    const credentials = await set(
      feishuArtifactSharingCredentials$,
      installationId,
      signal,
    );
    if (!credentials) {
      return null;
    }
    if (resource.audience === "public") {
      return { resource, credentials, prompt: null };
    }
    const senderId = await readFeishuArtifactMessageSender(
      credentials,
      {
        messageId: event.context.open_message_id,
        chatId: event.context.open_chat_id,
        tenantKey: args.tenantKey,
      },
      signal,
    );
    if (
      !senderId ||
      (senderId !== readerId &&
        !(await set(
          authorizedFeishuReader$,
          resource,
          installationId,
          senderId,
          signal,
        )))
    ) {
      return null;
    }
    const prompt: FeishuArtifactShareState | null =
      senderId === readerId && reader?.userId === resource.userId
        ? {
            installationId,
            tenantKey: args.tenantKey,
            openId: readerId,
            chatId: event.context.open_chat_id,
            messageId: event.context.open_message_id,
            previewToken: event.context.preview_token,
            url: event.context.url,
            kind: resource.kind,
            id: resource.id,
            userId: resource.userId,
            orgId: resource.orgId,
          }
        : null;
    return { resource, credentials, prompt };
  },
);

/** Render only after the callback has authorized the resource for its current reader. */
export const renderFeishuArtifactPreview$ = command(
  async (
    { set },
    args: {
      readonly resource: ChannelSharingResource;
      readonly credentials: FeishuArtifactCredentials;
    },
    signal: AbortSignal,
  ) => {
    const resource = args.resource;
    const preview = await set(artifactChannelPreview$, resource, signal);
    if (!preview) {
      return {};
    }
    let imageKey: string | undefined;
    if (preview.image) {
      const bytes = await set(
        readArtifactPreviewBytes$,
        "read_preview_image",
        preview.image,
        signal,
      );
      imageKey = await uploadFeishuArtifactPreviewImage(
        args.credentials,
        bytes,
        preview.image.contentType,
        signal,
      );
    }
    return {
      inline: { title: preview.title },
      card: {
        type: "raw",
        data: feishuArtifactCard({
          title: preview.title,
          text: preview.description,
          url: await set(channelSharingUrl$, resource, signal),
          imageKey,
        }),
      },
    };
  },
);

const actionSchema = object({
  operator: object({ open_id: string().min(1) }),
  context: object({ open_chat_id: string().min(1) }),
  token: string().min(1),
  action: object({
    value: object({
      action: literal(FEISHU_ARTIFACT_SHARE_ACTION),
      token: string(),
      audience: zEnum(["channel", "organization", "public"]),
    }),
  }),
});

export function feishuArtifactSharingAction(
  event: unknown,
  config: FeishuInstallationConfig,
  tenantKey: string,
) {
  const parsed = actionSchema.safeParse(event);
  if (!parsed.success) {
    return null;
  }
  const state = verifyFeishuArtifactShare(parsed.data.action.value.token);
  if (
    !state ||
    state.installationId !== config.id ||
    state.tenantKey !== tenantKey ||
    state.chatId !== parsed.data.context.open_chat_id
  ) {
    return { kind: "invalid" as const };
  }
  if (state.openId !== parsed.data.operator.open_id) {
    return { kind: "denied" as const };
  }
  return {
    kind: "action" as const,
    state,
    audience: parsed.data.action.value.audience,
    updateToken: parsed.data.token,
  };
}
export type FeishuArtifactSharingAction = Extract<
  NonNullable<ReturnType<typeof feishuArtifactSharingAction>>,
  { kind: "action" }
>;

interface FeishuSharingResult {
  readonly text: string;
  readonly card?: Readonly<Record<string, unknown>>;
  readonly outboxIds: readonly string[];
  readonly refresh: boolean;
}

type FeishuSharingInput = FeishuArtifactSharingAction & {
  readonly credentials: FeishuArtifactCredentials;
};

const feishuSharingResource$ = command(
  async ({ set }, input: FeishuSharingInput, signal: AbortSignal) => {
    const state = input.state;
    const actor = await set(
      actor$,
      { installationId: state.installationId, openId: state.openId },
      signal,
    );
    const resource =
      actor?.userId === state.userId
        ? await set(channelSharingResource$, state, signal)
        : null;

    if (
      !resource ||
      resource.orgId !== state.orgId ||
      (await readFeishuArtifactMessageSender(
        input.credentials,
        state,
        signal,
      )) !== state.openId
    ) {
      return null;
    }
    return resource;
  },
);

const applyCurrentFeishuSharing$ = command(
  async (
    { set },
    input: FeishuSharingInput,
    resource: ChannelSharingResource,
    signal: AbortSignal,
  ): Promise<FeishuSharingResult | "conflict"> => {
    if (input.audience !== "channel") {
      const audience = input.audience;
      const changed = await set(
        updateArtifactVisibility$,
        {
          artifactId: resource.artifactId,
          userId: resource.userId,
          orgId: resource.orgId,
          visibility: audience,
          expectedPolicy: resource,
        },
        signal,
      );
      if (changed.status === "conflict") {
        return "conflict";
      }
      const success = changed.status === "ok";
      return {
        text: success
          ? `Artifact visibility is now ${audience}.`
          : "Visibility could not be changed. Check the current settings and share the link again.",
        outboxIds: [],
        refresh: success,
      };
    }
    const coverage = await set(
      coverage$,
      { ...input.state, resource, credentials: input.credentials },
      signal,
    );
    if (!coverage.complete) {
      return {
        text: "Current chat members could not be verified. No access changes were made.",
        outboxIds: [],
        refresh: false,
      };
    }
    if (!coverage.recipients.length && !coverage.unresolved.length) {
      return {
        text: "All current chat members already have access.",
        outboxIds: [],
        refresh: false,
      };
    }
    const shared = await set(
      grantArtifactChannelMembers$,
      { resource, ...coverage },
      signal,
    );
    if (shared.status === "conflict") {
      return "conflict";
    }
    return {
      text: `Access granted or invitations created for ${shared.processed} current chat members. ${shared.unresolved.length} could not be verified. ${shared.remaining} remain due to sharing limits. Later joins and departures do not change access.`,
      outboxIds: shared.outboxIds,
      refresh: shared.processed > 0,
    };
  },
);

export const applyFeishuArtifactSharing$ = command(
  async (
    { set },
    input: FeishuSharingInput,
    signal: AbortSignal,
  ): Promise<FeishuSharingResult> => {
    const state = input.state;
    let resource = await set(feishuSharingResource$, input, signal);
    if (
      resource &&
      resource.audience !== "public" &&
      state.accessRevision === channelSharingRevision(resource)
    ) {
      const result = await set(
        applyCurrentFeishuSharing$,
        input,
        resource,
        signal,
      );
      if (result !== "conflict") {
        return result;
      }
      resource = await set(feishuSharingResource$, input, signal);
    }
    if (!resource) {
      return {
        text: "You cannot change access to this link. This sharing action is no longer available.",
        outboxIds: [],
        refresh: false,
      };
    }
    const notice = refreshedSharingNotice(resource, state.accessRevision);
    if (resource.audience === "public") {
      return { text: notice, outboxIds: [], refresh: false };
    }
    const coverage = await set(
      coverage$,
      { ...state, resource, credentials: input.credentials },
      signal,
    );
    if (!coverage.canPrompt) {
      return {
        text: "The original chat is no longer available for sharing.",
        outboxIds: [],
        refresh: false,
      };
    }
    return {
      text: notice,
      card: feishuSharingCard(state, resource, coverage, notice),
      outboxIds: [],
      refresh: false,
    };
  },
);
