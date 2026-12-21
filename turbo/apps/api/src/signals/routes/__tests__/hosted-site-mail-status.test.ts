import { createHash, randomBytes, randomUUID } from "node:crypto";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { cronCheckMailBouncesContract } from "@okouai/api-contracts/contracts/cron";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { artifactAccessRoutes } from "../artifact-access";
import { cronCheckMailBouncesRoutes } from "../cron-check-mail-bounces";
import { hostRoutes } from "../host";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createHostBddApi } from "./helpers/api-bdd-host";
import { uploadHostedTextFiles } from "./helpers/api-bdd-host-files";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createGmailDraftFixture } from "./helpers/gmail-draft-fixture";
import {
  CRON_HEADERS,
  REPORT_TYPE,
  bounceCheck,
  deliveryStatus,
  gmailBounceThread,
} from "./helpers/mail-bounce";
import { createRouteMocks } from "./helpers/route-test";

describe("hosted site mail status", () => {
  const context = testContext();
  const host = createHostBddApi(context);
  const {
    bdd,
    chats,
    mail,
    GMAIL,
    as,
    base64Url,
    mockGmail,
    gmailJson,
    connectGmail,
    linked,
    send,
  } = createGmailDraftFixture(context);

  const cron = setupApp({ context, routes: cronCheckMailBouncesRoutes })(
    cronCheckMailBouncesContract,
  );

  function hostApi() {
    return setupApp({ context, routes: hostRoutes })(hostContract);
  }

  function accessApi() {
    return setupApp({ context, routes: artifactAccessRoutes })(
      artifactAccessContract,
    );
  }

  function signIn(actor: ApiTestUser) {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    return { authorization: "Bearer clerk-session" };
  }

  function signInWithAppSession(actor: ApiTestUser) {
    const sessionId = `sess_${actor.userId}`;
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: true,
      toAuth: () => {
        return {
          userId: actor.userId,
          orgId: actor.orgId,
          orgRole: actor.orgRole,
          sessionId,
        };
      },
    });
    context.mocks.clerk.sessions.getSession.mockImplementation((id) => {
      return Promise.resolve({
        id,
        userId: String(id).slice("sess_".length),
        status: "active",
        expireAt: Date.parse("2100-01-01T00:00:00Z"),
        lastActiveOrganizationId: actor.orgId,
      });
    });
    return { authorization: "Bearer clerk-session" };
  }

  function anonymous() {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    return {};
  }

  function clerkWorkspaces(userId: string, orgIds: readonly string[]) {
    context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
      data: orgIds.map((orgId) => {
        return {
          role: "org:member",
          organization: { id: orgId },
          publicUserData: { userId },
        };
      }),
      totalCount: orgIds.length,
    });
  }

  function clerkMembers(orgId: string, members: readonly string[]) {
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      {
        data: members.map((userId) => {
          return {
            role: "org:member",
            organization: { id: orgId },
            publicUserData: { userId },
          };
        }),
        totalCount: members.length,
      },
    );
  }

  function htmlFile(content: string) {
    return {
      path: "/index.html",
      size: Buffer.byteLength(content),
      sha256: createHash("sha256").update(content).digest("hex"),
      contentType: "text/html; charset=utf-8",
    };
  }

  async function publishSite(owner: ApiTestUser) {
    const site = `site-${randomUUID().slice(0, 8)}`;
    const prepared = await host.prepareHostedSite(owner, {
      site,
      title: "People board",
      artifactKind: "hosted-site",
      spaFallback: false,
      files: [htmlFile("<h1>People</h1>")],
    });
    await uploadHostedTextFiles(prepared, {
      "/index.html": "<h1>People</h1>",
    });
    await host.completeHostedSite(owner, prepared.deploymentId);
    return {
      siteId: prepared.siteId,
      publicSlug: prepared.publicSlug,
      origin: `https://${prepared.publicSlug}.okou.app`,
    };
  }

  async function siteSession(
    viewer: ApiTestUser,
    site: { readonly siteId: string; readonly origin: string },
  ) {
    const verifier = randomBytes(32).toString("base64url");
    const challenge = createHash("sha256").update(verifier).digest("base64url");
    const state = randomBytes(32).toString("base64url");
    const authorized = await accept(
      hostApi().authorizeSiteSession({
        headers: signInWithAppSession(viewer),
        params: { siteId: site.siteId },
        body: { origin: site.origin, codeChallenge: challenge, state },
      }),
      [200],
    );
    const code = new URL(authorized.body.callbackUrl).searchParams.get("code");
    const exchanged = await accept(
      hostApi().exchangeSiteSession({
        headers: anonymous(),
        params: { siteId: site.siteId },
        body: {
          origin: site.origin,
          code: code ?? "",
          codeVerifier: verifier,
        },
      }),
      [200],
    );
    return exchanged.body.sessionToken;
  }

  function readMailStatus(
    origin: string,
    token: string,
    mailDraftIds: readonly string[],
  ) {
    anonymous();
    return hostApi().siteMailStatus({
      headers: { authorization: `Bearer ${token}` },
      query: { origin },
      body: { mailDraftIds: [...mailDraftIds] },
    });
  }

  it("gates hosted-site mail status behind the feature switch and returns only sanitized owner statuses", async () => {
    installArtifactStorageHttp(context);
    const owner = bdd.user();
    const otherUser = bdd.user({ orgId: owner.orgId });
    const otherOrgUser = bdd.user({ userId: owner.userId });
    const ownerOrgId = owner.orgId ?? "";
    const otherOrgId = otherOrgUser.orgId ?? "";

    const site = await publishSite(owner);
    clerkWorkspaces(owner.userId, [ownerOrgId, otherOrgId]);
    clerkMembers(ownerOrgId, [owner.userId, otherUser.userId]);
    const token = await siteSession(owner, site);

    // Connect Gmail and create drafts in draft, queued, sent, and bounced states.
    const ownerGmail = await connectGmail(owner, {
      grantedScope: "https://www.googleapis.com/auth/gmail.modify",
    });
    const ownerThread = await chats.createThread(owner, { model: null });
    const draftId = `draft-${randomUUID()}`;
    const queuedDraftId = `draft-${randomUUID()}`;
    const sentDraftId = `draft-${randomUUID()}`;
    const sentMsgId = `sent-${randomUUID()}`;
    const sentThreadId = `thread-${randomUUID()}`;
    const bouncedDraftId = `draft-${randomUUID()}`;
    const bouncedMsgId = `bounced-${randomUUID()}`;
    const bouncedThreadId = `bounced-thread-${randomUUID()}`;
    const bouncedRfcId = `<${bouncedMsgId}@mail.gmail.com>`;
    const bounceDsnId = `dsn-${randomUUID()}`;

    let sendCalls = 0;
    const draftsById = {
      [draftId]: gmailJson(draftId),
      [queuedDraftId]: gmailJson(queuedDraftId),
      [sentDraftId]: gmailJson(sentDraftId),
      [bouncedDraftId]: gmailJson(bouncedDraftId),
    };
    mockGmail(ownerGmail.token, draftsById, () => {
      sendCalls += 1;
      if (sendCalls === 1) {
        return HttpResponse.json({ id: sentMsgId, threadId: sentThreadId });
      }
      return HttpResponse.json({
        id: bouncedMsgId,
        threadId: bouncedThreadId,
      });
    });

    const draftRow = await linked(owner, ownerThread.id, draftId);
    const queuedRow = await linked(owner, ownerThread.id, queuedDraftId);
    const sentRow = await linked(owner, ownerThread.id, sentDraftId);
    const bouncedRow = await linked(owner, ownerThread.id, bouncedDraftId);

    // Batch send sends the first Gmail draft immediately and queues the second.
    const sentAt = new Date("2026-12-21T04:06:00.000Z");
    mockNow(sentAt);
    await accept(
      mail.sendDrafts({
        headers: as(owner),
        body: { mailDraftIds: [sentRow.mailDraftId, queuedRow.mailDraftId] },
      }),
      [200],
    );

    const bouncedAt = new Date("2026-12-21T04:07:00.000Z");
    mockNow(bouncedAt);
    expect((await send(owner, bouncedRow.mailDraftId)).status).toBe(200);

    // Trigger a real bounce check via cron so bounces are recorded through production logic.
    const { threadMessage: cleanThreadMessage } =
      gmailBounceThread(sentThreadId);
    const cleanSentMsg = cleanThreadMessage(
      sentMsgId,
      ["SENT"],
      sentAt.getTime(),
      {
        "Content-Type": "text/plain",
        To: "clean@example.org",
        "Message-ID": `<${sentMsgId}@mail.gmail.com>`,
      },
    );
    const { threadMessage, bounceReport } = gmailBounceThread(bouncedThreadId);
    const sentBounceMsg = threadMessage(
      bouncedMsgId,
      ["SENT"],
      bouncedAt.getTime(),
      {
        "Content-Type": "text/plain",
        To: "recipient@example.org",
        "Message-ID": bouncedRfcId,
      },
    );
    const dsnSummaryMsg = threadMessage(
      bounceDsnId,
      ["INBOX"],
      bouncedAt.getTime() + 60_000,
      {
        "Content-Type": REPORT_TYPE,
        "In-Reply-To": bouncedRfcId,
        References: bouncedRfcId,
      },
    );
    const dsnStatus = deliveryStatus([
      "Final-Recipient: rfc822; recipient@example.org",
      "Action: failed",
      "Status: 5.1.1",
      "Diagnostic-Code: smtp; The email account that you tried to reach does not exist.",
    ]);
    server.use(
      http.get(`${GMAIL}/threads/${sentThreadId}`, ({ request }) => {
        if (
          request.headers.get("authorization") !== `Bearer ${ownerGmail.token}`
        ) {
          return undefined;
        }
        return HttpResponse.json({
          id: sentThreadId,
          messages: [cleanSentMsg],
        });
      }),
      http.get(`${GMAIL}/threads/${bouncedThreadId}`, ({ request }) => {
        if (
          request.headers.get("authorization") !== `Bearer ${ownerGmail.token}`
        ) {
          return undefined;
        }
        return HttpResponse.json({
          id: bouncedThreadId,
          messages: [sentBounceMsg, dsnSummaryMsg],
        });
      }),
      http.get(`${GMAIL}/messages/${bounceDsnId}`, ({ request }) => {
        if (
          request.headers.get("authorization") !== `Bearer ${ownerGmail.token}`
        ) {
          return undefined;
        }
        return HttpResponse.json(
          bounceReport(bounceDsnId, { data: base64Url(dsnStatus) }, "flat"),
        );
      }),
    );
    mockNow(new Date("2026-12-21T04:12:00.000Z"));
    await bounceCheck(cron.check({ headers: CRON_HEADERS }));

    // Create drafts owned by another user in the same org and same user in another org.
    const otherUserGmail = await connectGmail(otherUser);
    const otherUserThread = await chats.createThread(otherUser, {
      model: null,
    });
    const otherUserDraftId = `draft-${randomUUID()}`;
    mockGmail(otherUserGmail.token, {
      [otherUserDraftId]: gmailJson(otherUserDraftId),
    });
    const otherUserRow = await linked(
      otherUser,
      otherUserThread.id,
      otherUserDraftId,
    );

    const otherOrgGmail = await connectGmail(otherOrgUser);
    const otherOrgThread = await chats.createThread(otherOrgUser, {
      model: null,
    });
    const otherOrgDraftId = `draft-${randomUUID()}`;
    mockGmail(otherOrgGmail.token, {
      [otherOrgDraftId]: gmailJson(otherOrgDraftId),
    });
    const otherOrgRow = await linked(
      otherOrgUser,
      otherOrgThread.id,
      otherOrgDraftId,
    );

    const missingId = randomUUID();
    const requestedIds = [
      draftRow.mailDraftId,
      queuedRow.mailDraftId,
      sentRow.mailDraftId,
      bouncedRow.mailDraftId,
      otherUserRow.mailDraftId,
      otherOrgRow.mailDraftId,
      missingId,
    ];

    // Disabled by default behind the feature switch.
    await accept(readMailStatus(site.origin, token, requestedIds), [403]);

    // Enable the switch for this owner and re-read through the real endpoint.
    await updateFeatureSwitchesForUser(
      context,
      { userId: owner.userId, orgId: ownerOrgId },
      { [FeatureSwitchKey.HostedSiteMailStatus]: true },
    );

    const result = await accept(
      readMailStatus(site.origin, token, requestedIds),
      [200],
    );
    expect(result.headers.get("cache-control")).toBe("private, no-store");
    expect(result.body).toStrictEqual({
      statuses: {
        [draftRow.mailDraftId]: {
          status: "draft",
          sentAt: null,
          bounced: false,
          bounceReasons: [],
        },
        [queuedRow.mailDraftId]: {
          status: "queued",
          sentAt: null,
          bounced: false,
          bounceReasons: [],
        },
        [sentRow.mailDraftId]: {
          status: "sent",
          sentAt: sentAt.toISOString(),
          bounced: false,
          bounceReasons: [],
        },
        [bouncedRow.mailDraftId]: {
          status: "sent",
          sentAt: bouncedAt.toISOString(),
          bounced: true,
          bounceReasons: ["address_not_found"],
        },
      },
    });
    expect(JSON.stringify(result.body)).not.toContain("example.com");
    expect(JSON.stringify(result.body)).not.toContain("example.org");
  });

  it("refuses non-owner viewers, invalid tokens, and mismatched origins", async () => {
    installArtifactStorageHttp(context);
    const owner = bdd.user();
    const colleague = bdd.user({ orgId: owner.orgId });
    const orgId = owner.orgId ?? "";

    const site = await publishSite(owner);
    clerkMembers(orgId, [owner.userId, colleague.userId]);
    clerkWorkspaces(owner.userId, [orgId]);
    clerkWorkspaces(colleague.userId, [orgId]);

    await accept(
      accessApi().updateVisibility({
        headers: signIn(owner),
        params: { artifactId: site.siteId },
        body: { visibility: "organization" },
      }),
      [200],
    );

    await updateFeatureSwitchesForUser(
      context,
      { userId: owner.userId, orgId },
      { [FeatureSwitchKey.HostedSiteMailStatus]: true },
    );
    await updateFeatureSwitchesForUser(
      context,
      { userId: colleague.userId, orgId },
      { [FeatureSwitchKey.HostedSiteMailStatus]: true },
    );

    const ownerToken = await siteSession(owner, site);
    const colleagueToken = await siteSession(colleague, site);
    const sampleId = randomUUID();

    // Non-owner colleague with a valid site session is refused.
    const refusedColleague = await accept(
      readMailStatus(site.origin, colleagueToken, [sampleId]),
      [403],
    );
    expect(refusedColleague.headers.get("cache-control")).toBe(
      "private, no-store",
    );
    // Forged token is unauthorized.
    const forged = await accept(
      readMailStatus(site.origin, `okou_site_${"0".repeat(64)}`, [sampleId]),
      [401],
    );
    expect(forged.headers.get("cache-control")).toBe("private, no-store");
    // Valid owner token presented for a different origin is unauthorized.
    const wrongOrigin = await accept(
      readMailStatus("https://other-site.okou.app", ownerToken, [sampleId]),
      [401],
    );
    expect(wrongOrigin.headers.get("cache-control")).toBe("private, no-store");
  });
});
