import { randomBytes, randomUUID } from "node:crypto";

import {
  GetObjectCommand,
  HeadObjectCommand,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import {
  chatThreadEventsContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { runConnectorAccountsContract } from "@okouai/api-contracts/contracts/run-connector-accounts";
import { emailInboundContract } from "@okouai/api-contracts/contracts/email";
import {
  integrationsEmailContract,
  integrationsEmailUploadContract,
  MAX_EMAIL_ATTACHMENT_SIZE_BYTES,
} from "@okouai/api-contracts/contracts/integrations-email";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { HttpResponse, http } from "msw";
import { Webhook } from "svix";
import { describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now, nowDate } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { settleIncludingAbort } from "../../utils";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { chatThreadRoutes } from "../chat-threads";
import { connectorAccountRoutes } from "../connector-accounts";
import { connectorPermissionsRoutes } from "../connector-permissions";
import { runConnectorAccountRoutes } from "../run-connector-accounts";
import { emailInboundRoutes } from "../email-inbound";
import { integrationsEmailRoutes } from "../integrations-email";
import { integrationsEmailSessionRoutes } from "../integrations-email-session";
import { integrationsEmailUploadCompleteRoutes } from "../integrations-email-upload-complete";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { webFileUrlRoutes } from "../web-file-url";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  mockGmailConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createWebhookCallbackApi,
  deliverOrganizationCreated,
} from "./helpers/api-bdd-webhooks";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { ClerkUserNotFoundTestError } from "./helpers/clerk-users";
import { createRouteMocks } from "./helpers/route-test";
import {
  generatedStripeSubscriptionId,
  postSubscriptionInvoicePaid,
} from "./helpers/stripe-billing-webhook";
import { apiTestStripeCustomerId } from "../../../__tests__/mocks";

const context = testContext();

function createUniqueEmailSignupAddressFixture(): string {
  return `signup-${randomUUID()}@example.test`;
}

const AUTH_HEADERS = Object.freeze({ authorization: "Bearer clerk-session" });
const EMAIL_CHANNEL_ADDRESS = "okou@okou.io";
const S3_DOWNLOAD_ORIGIN = "https://resend-attachments.s3.amazonaws.com";

interface ClerkDirectoryUser {
  readonly id: string;
  readonly email: string;
  readonly verified?: boolean;
  readonly banned?: boolean;
  readonly orgIds: readonly string[];
}

interface SentEmail {
  readonly to: string;
  readonly subject: string;
  readonly text: string;
  readonly replyTo: string | undefined;
}

interface InboundEmailSpec {
  readonly emailId?: string;
  readonly from: string;
  readonly to?: readonly string[];
  readonly messageId?: string;
  readonly subject?: string;
  readonly text?: string | null;
  readonly html?: string | null;
  readonly headers?: Readonly<Record<string, string>>;
  readonly authentication?: {
    readonly spf: string;
    readonly dkim: string;
    readonly dmarc: string;
  } | null;
  readonly attachments?: readonly {
    readonly id: string;
    readonly filename: string | null;
  }[];
}

interface S3PutCapture {
  readonly bucket: string | undefined;
  readonly key: string | undefined;
  readonly contentType: string | undefined;
  readonly bodyText: string;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function readSentEmail(payload: unknown): SentEmail {
  if (!isRecord(payload)) {
    throw new Error("Expected Resend send payload object");
  }
  const toValue = payload.to;
  const to =
    typeof toValue === "string"
      ? toValue
      : Array.isArray(toValue) && typeof toValue[0] === "string"
        ? toValue[0]
        : "";
  return {
    to,
    subject: typeof payload.subject === "string" ? payload.subject : "",
    text: typeof payload.text === "string" ? payload.text : "",
    replyTo: typeof payload.replyTo === "string" ? payload.replyTo : undefined,
  };
}

function formatClerkUser(user: ClerkDirectoryUser) {
  const emailId = `idn_${user.id}`;
  return {
    id: user.id,
    banned: user.banned ?? false,
    firstName: "Test",
    lastName: "User",
    imageUrl: "",
    primaryEmailAddressId: emailId,
    emailAddresses: [
      {
        id: emailId,
        emailAddress: user.email,
        verification: {
          status: user.verified === false ? "unverified" : "verified",
        },
      },
    ],
  };
}

function createEmailHarness() {
  const realWallNow = now();
  onTestFinished(() => {
    clearMockNow();
  });

  mockEnv("RESEND_API_KEY", `re_test_${randomUUID()}`);
  mockEnv(
    "RESEND_WEBHOOK_SECRET",
    `whsec_${randomBytes(24).toString("base64")}`,
  );
  mockEnv("APP_URL", "https://app.okou.test");

  const sentEmails: SentEmail[] = [];
  const createdUsers: unknown[] = [];
  const createdOrgs: unknown[] = [];
  const directoryUsers: ClerkDirectoryUser[] = [];
  const receivedEmails = new Map<string, Record<string, unknown>>();
  const s3Puts: S3PutCapture[] = [];

  context.mocks.resend.send.mockImplementation((payload: unknown) => {
    sentEmails.push(readSentEmail(payload));
    return Promise.resolve({
      data: { id: `re_sent_${randomUUID()}` },
      error: null,
    });
  });

  context.mocks.clerk.users.createUser.mockImplementation((args: unknown) => {
    createdUsers.push(args);
    return Promise.reject(new Error("Unexpected Clerk user creation"));
  });
  context.mocks.clerk.organizations.createOrganization.mockImplementation(
    (args: unknown) => {
      createdOrgs.push(args);
      return Promise.reject(
        new Error("Unexpected Clerk organization creation"),
      );
    },
  );
  context.mocks.clerk.blocklistIdentifiers.getBlocklistIdentifierList.mockResolvedValue(
    { data: [], totalCount: 0 },
  );
  function installS3Mock(): void {
    context.mocks.s3.send.mockImplementation((cmd: unknown) => {
      if (cmd instanceof PutObjectCommand) {
        const body = cmd.input.Body;
        const bodyText =
          typeof body === "string"
            ? body
            : body instanceof Uint8Array
              ? new TextDecoder().decode(body)
              : "";
        s3Puts.push({
          bucket: cmd.input.Bucket,
          key: cmd.input.Key,
          contentType: cmd.input.ContentType,
          bodyText,
        });
        return Promise.resolve({ ETag: "etag-email" });
      }
      if (cmd instanceof HeadObjectCommand) {
        const found = s3Puts.find((put) => {
          return put.key === cmd.input.Key;
        });
        if (found) {
          return Promise.resolve({
            ContentLength: Buffer.byteLength(found.bodyText, "utf8"),
            ContentType: found.contentType,
          });
        }
        return Promise.resolve({ ContentLength: 0 });
      }
      return Promise.resolve({ Contents: [], IsTruncated: false });
    });
  }

  installS3Mock();

  function syncClerkDirectory(): void {
    const snapshot = [...directoryUsers];
    context.mocks.clerk.users.getUser.mockImplementation((userId: unknown) => {
      const found = snapshot.find((entry) => {
        return entry.id === userId;
      });
      return found
        ? Promise.resolve(formatClerkUser(found))
        : Promise.reject(new ClerkUserNotFoundTestError());
    });
    context.mocks.clerk.users.getUserList.mockImplementation(
      (query: unknown) => {
        const requestedEmails =
          isRecord(query) && Array.isArray(query.emailAddress)
            ? query.emailAddress
                .filter((value): value is string => {
                  return typeof value === "string";
                })
                .map((value) => {
                  return value.toLowerCase();
                })
            : null;
        const matched = snapshot.filter((entry) => {
          return (
            requestedEmails === null ||
            requestedEmails.includes(entry.email.toLowerCase())
          );
        });
        return Promise.resolve({
          data: matched.map(formatClerkUser),
          totalCount: matched.length,
        });
      },
    );
    context.mocks.clerk.users.getOrganizationMembershipList.mockImplementation(
      (query: unknown) => {
        const userId =
          isRecord(query) && typeof query.userId === "string"
            ? query.userId
            : "";
        const found = snapshot.find((entry) => {
          return entry.id === userId;
        });
        const items = (found?.orgIds ?? []).map((orgId) => {
          return {
            id: `orgmem_${orgId.slice(-8)}_${userId.slice(-8)}`,
            role: "org:admin",
            organization: {
              id: orgId,
              slug: `org-${orgId.slice(-8)}`,
              name: "Workspace",
            },
            publicUserData: { userId },
            createdAt: realWallNow,
          };
        });
        return Promise.resolve({ data: items, totalCount: items.length });
      },
    );
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockImplementation(
      (query: unknown) => {
        const orgId =
          isRecord(query) && typeof query.organizationId === "string"
            ? query.organizationId
            : "";
        const items = snapshot
          .filter((entry) => {
            return entry.orgIds.includes(orgId);
          })
          .map((entry) => {
            return {
              id: `orgmem_${orgId.slice(-8)}_${entry.id.slice(-8)}`,
              role: "org:admin",
              organization: {
                id: orgId,
                slug: `org-${orgId.slice(-8)}`,
                name: "Workspace",
              },
              publicUserData: { userId: entry.id },
              createdAt: realWallNow,
            };
          });
        return Promise.resolve({ data: items, totalCount: items.length });
      },
    );
    context.mocks.clerk.organizations.getOrganization.mockImplementation(
      (query: unknown) => {
        const orgId =
          isRecord(query) && typeof query.organizationId === "string"
            ? query.organizationId
            : "";
        const owner = snapshot.find((entry) => {
          return entry.orgIds.includes(orgId);
        });
        return Promise.resolve({
          id: orgId,
          slug: `org-${orgId.slice(-8)}`,
          name: "Workspace",
          createdBy: owner?.id ?? null,
          maxAllowedMemberships: 3,
        });
      },
    );
  }

  syncClerkDirectory();

  server.use(
    http.get(
      "https://api.resend.com/emails/receiving/:emailId",
      ({ params, request }) => {
        if (
          request.headers.get("authorization") !==
          `Bearer ${env("RESEND_API_KEY")}`
        ) {
          return HttpResponse.json({ error: "Unauthorized" }, { status: 401 });
        }
        const emailId = String(params.emailId);
        const found = receivedEmails.get(emailId);
        if (!found) {
          return HttpResponse.json({ error: "Not found" }, { status: 404 });
        }
        return HttpResponse.json(found);
      },
    ),
  );

  function addDirectoryUser(user: ClerkDirectoryUser): void {
    const existingIndex = directoryUsers.findIndex((entry) => {
      return entry.id === user.id;
    });
    if (existingIndex !== -1) {
      directoryUsers[existingIndex] = user;
    } else {
      directoryUsers.push(user);
    }
    syncClerkDirectory();
  }

  function signIn(userId: string, orgId: string): void {
    createRouteMocks(context).clerk.session(userId, orgId, "org:admin");
  }

  async function deliverInboundEmail(spec: InboundEmailSpec): Promise<{
    readonly emailId: string;
    readonly messageId: string;
  }> {
    const emailId = spec.emailId ?? randomUUID();
    const messageId = spec.messageId ?? `<msg-${randomUUID()}@sender.test>`;
    receivedEmails.set(emailId, {
      id: emailId,
      from: spec.from,
      to: spec.to ? [...spec.to] : [EMAIL_CHANNEL_ADDRESS],
      message_id: messageId,
      subject: spec.subject ?? "Hello Okou",
      text: spec.text === undefined ? "Please help me with this." : spec.text,
      html: spec.html ?? null,
      headers: spec.headers ?? {},
      authentication:
        spec.authentication === undefined
          ? { spf: "pass", dkim: "pass", dmarc: "pass" }
          : spec.authentication,
      attachments: spec.attachments ? [...spec.attachments] : [],
    });

    const body = {
      type: "email.received",
      created_at: new Date(realWallNow).toISOString(),
      data: {
        email_id: emailId,
        from: spec.from,
        to: spec.to ? [...spec.to] : [EMAIL_CHANNEL_ADDRESS],
        subject: spec.subject ?? "Hello Okou",
      },
    };
    const msgId = `msg_${randomUUID()}`;
    const timestamp = new Date(realWallNow);
    const webhookSecret = env("RESEND_WEBHOOK_SECRET");
    if (!webhookSecret) {
      throw new Error("Expected RESEND_WEBHOOK_SECRET");
    }
    const signature = new Webhook(webhookSecret).sign(
      msgId,
      timestamp,
      JSON.stringify(body),
    );
    await accept(
      setupApp({ context, routes: emailInboundRoutes })(
        emailInboundContract,
      ).post({
        headers: {
          "svix-id": msgId,
          "svix-timestamp": String(Math.floor(realWallNow / 1000)),
          "svix-signature": signature,
        },
        body,
      }),
      [200],
    );
    return { emailId, messageId };
  }

  function emailClient() {
    return setupApp({ context, routes: integrationsEmailRoutes })(
      integrationsEmailContract,
    );
  }

  async function getLinkStatus(userId: string, orgId: string) {
    signIn(userId, orgId);
    return (
      await accept(
        emailClient().getLinkStatus({ headers: AUTH_HEADERS }),
        [200],
      )
    ).body;
  }

  async function createLinkCode(userId: string, orgId: string) {
    signIn(userId, orgId);
    return (
      await accept(
        emailClient().createLinkCode({ headers: AUTH_HEADERS }),
        [200],
      )
    ).body;
  }

  async function unlinkEmail(
    userId: string,
    orgId: string,
    emailAddress: string,
  ) {
    signIn(userId, orgId);
    return await accept(
      emailClient().unlink({
        headers: AUTH_HEADERS,
        body: { emailAddress },
      }),
      [204],
    );
  }

  async function connectAddress(
    userId: string,
    orgId: string,
    emailAddress: string,
    statuses: readonly (200 | 403 | 409)[],
  ) {
    signIn(userId, orgId);
    return await accept(
      emailClient().connectAddress({
        headers: AUTH_HEADERS,
        body: { emailAddress },
      }),
      statuses,
    );
  }

  async function listThreadIds(
    userId: string,
    orgId: string,
  ): Promise<readonly string[]> {
    signIn(userId, orgId);
    const response = await accept(
      setupApp({ context, routes: chatThreadRoutes })(
        chatThreadsContract,
      ).events({
        headers: AUTH_HEADERS,
        query: {},
      }),
      [200],
    );
    return response.body.events.flatMap((event) => {
      return event.kind === "created" ? [event.chatThreadId] : [];
    });
  }

  async function configureRunner(): Promise<void> {
    const runs = createRunsApi(context);
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    await runs.configureRunnerGroup();
    installS3Mock();
    syncClerkDirectory();
  }

  async function provisionProAdmin(
    options: {
      readonly email?: string;
      readonly enableEmailSwitch?: boolean;
      readonly useRolloutAddress?: boolean;
    } = {},
  ) {
    const userId = `user_email_${randomUUID()}`;
    const orgId = `org_email_${randomUUID()}`;
    const email =
      options.email ??
      (options.useRolloutAddress
        ? createUniqueEmailSignupAddressFixture()
        : `admin-${randomUUID()}@workspace.test`);
    addDirectoryUser({ id: userId, email, orgIds: [orgId] });
    await postSubscriptionInvoicePaid(context.signal, {
      orgId,
      userId,
      tier: "pro",
      customerId: apiTestStripeCustomerId(orgId),
      subscriptionId: generatedStripeSubscriptionId(),
      currentPeriodEnd: new Date(realWallNow + 30 * 24 * 60 * 60 * 1000),
    });
    syncClerkDirectory();
    return { userId, orgId, email };
  }

  async function connectGmailMailbox(
    user: { readonly userId: string; readonly orgId: string },
    mailboxEmail: string,
    subject = `sub-${randomUUID()}`,
  ): Promise<string> {
    mockGmailConnectorOAuth({
      subject,
      email: mailboxEmail,
      accessToken: `gmail-access-${subject}`,
    });
    const connectorApi = createConnectorBddApi(context);
    const actor = createBddApi(context).user({
      userId: user.userId,
      orgId: user.orgId,
      orgRole: "org:admin",
      email: mailboxEmail,
    });
    const started = await connectorApi.startOauth(actor, "gmail", "oauth");
    const state = new URL(started.authorizationUrl).searchParams.get("state");
    if (!state) {
      throw new Error("Missing OAuth state in Gmail authorization URL");
    }
    const callback = await connectorApi.completeOauthCallbackResult("gmail", {
      code: "authorized",
      state,
    });
    expect(callback.body.status).toBe("success");
    signIn(user.userId, user.orgId);
    const accounts = setupApp({ context, routes: connectorAccountRoutes })(
      connectorAccountsContract,
    );
    const completed = await accept(
      accounts.oauthCompletion({
        headers: AUTH_HEADERS,
        params: { attemptId: started.oauthAttemptId },
        query: { kind: "builtin", connectorSlug: "gmail" },
      }),
      [200],
    );
    syncClerkDirectory();
    return completed.body.connectionId;
  }

  return {
    realWallNow,
    sentEmails,
    createdUsers,
    createdOrgs,
    s3Puts,
    addDirectoryUser,
    syncClerkDirectory,
    signIn,
    deliverInboundEmail,
    getLinkStatus,
    createLinkCode,
    unlinkEmail,
    connectAddress,
    listThreadIds,
    configureRunner,
    provisionProAdmin,
    connectGmailMailbox,
  };
}

describe("email-native signup", () => {
  it("integrations-email-003 refuses a Clerk-blocked sender matching domain before confirming or creating an account", async () => {
    const harness = createEmailHarness();
    const sender = createUniqueEmailSignupAddressFixture();
    const domain = sender.slice(sender.lastIndexOf("@") + 1);
    context.mocks.clerk.blocklistIdentifiers.getBlocklistIdentifierList.mockResolvedValue(
      {
        data: [{ id: "blid_domain", identifier: `*@${domain}` }],
        totalCount: 1,
      },
    );

    await harness.deliverInboundEmail({
      from: sender,
      subject: "Need help",
      text: "Summarize my notes",
    });

    expect(harness.sentEmails).toHaveLength(1);
    expect(harness.sentEmails[0]?.to).toBe(sender);
    expect(harness.sentEmails[0]?.text).toContain(
      "did not pass our security checks",
    );
    expect(harness.sentEmails[0]?.text).not.toContain("CONFIRM");
    expect(harness.createdUsers).toHaveLength(0);
    expect(harness.createdOrgs).toHaveLength(0);
  });

  it("integrations-email-005 refuses email-native signup for a disposable address", async () => {
    const harness = createEmailHarness();
    const userId = `user_disp_${randomUUID()}`;
    const orgOne = `org_disp_1_${randomUUID()}`;
    const orgTwo = `org_disp_2_${randomUUID()}`;
    const email = `disposable-${randomUUID()}@mailinator.com`;
    harness.addDirectoryUser({ id: userId, email, orgIds: [orgOne, orgTwo] });

    await harness.deliverInboundEmail({
      from: email,
      subject: "Hello from disposable",
      text: "Please draft a memo",
    });

    expect(harness.sentEmails).toHaveLength(1);
    expect(harness.sentEmails[0]?.to).toBe(email);
    expect(harness.sentEmails[0]?.text).toContain(
      "did not pass our security checks",
    );
    expect(harness.createdUsers).toHaveLength(0);
    await expect(harness.listThreadIds(userId, orgOne)).resolves.toHaveLength(
      0,
    );
    await expect(harness.listThreadIds(userId, orgTwo)).resolves.toHaveLength(
      0,
    );
    const linkStatus = await harness.getLinkStatus(userId, orgOne);
    expect(linkStatus.emails).toStrictEqual([email]);
  });

  it("integrations-email-006 does not register when the reply only contains or quotes CONFIRM: > CONFIRM", async () => {
    const harness = createEmailHarness();
    const sender = createUniqueEmailSignupAddressFixture();

    await harness.deliverInboundEmail({
      from: sender,
      subject: "Draft an agenda",
      text: "Write a meeting agenda",
    });
    const invitation = harness.sentEmails[0];
    expect(invitation?.replyTo).toBeTruthy();
    if (!invitation?.replyTo) {
      throw new Error("Expected signup confirmation reply-to address");
    }

    await harness.deliverInboundEmail({
      from: sender,
      to: [invitation.replyTo],
      subject: "Re: Draft an agenda",
      text: "> CONFIRM",
    });

    expect(harness.createdUsers).toHaveLength(0);
    const confirmInvitations = harness.sentEmails.filter((item) => {
      return item.text.includes("CONFIRM");
    });
    expect(confirmInvitations).toHaveLength(1);
  });

  it("integrations-email-008 rejects another mailbox's confirmation reply address without creating or running anything", async () => {
    const harness = createEmailHarness();
    const unknownSender = createUniqueEmailSignupAddressFixture();
    const otherUserId = `user_other_${randomUUID()}`;
    const otherOrgId = `org_other_${randomUUID()}`;
    const otherEmail = `other-${randomUUID()}@workspace.test`;
    harness.addDirectoryUser({
      id: otherUserId,
      email: otherEmail,
      orgIds: [otherOrgId],
    });

    await harness.deliverInboundEmail({
      from: unknownSender,
      subject: "Start signup",
      text: "Help me plan",
    });
    const invitation = harness.sentEmails[0];
    if (!invitation?.replyTo) {
      throw new Error("Expected signup confirmation reply-to address");
    }

    await harness.deliverInboundEmail({
      from: otherEmail,
      to: [invitation.replyTo],
      subject: "Re: Start signup",
      text: "CONFIRM",
    });

    const lastReply = harness.sentEmails.at(-1);
    expect(lastReply?.to).toBe(otherEmail);
    expect(lastReply?.text).toContain("invalid or expired");
    expect(harness.createdUsers).toHaveLength(0);
    await expect(
      harness.listThreadIds(otherUserId, otherOrgId),
    ).resolves.toHaveLength(0);
  });

  it("integrations-email-009 rejects expired consent and does not create an account", async () => {
    const harness = createEmailHarness();
    const sender = createUniqueEmailSignupAddressFixture();

    await harness.deliverInboundEmail({
      from: sender,
      subject: "Delayed signup",
      text: "Please summarize",
    });
    const invitation = harness.sentEmails[0];
    if (!invitation?.replyTo) {
      throw new Error("Expected signup confirmation reply-to address");
    }

    mockNow(harness.realWallNow + 25 * 60 * 60 * 1000);
    await harness.deliverInboundEmail({
      from: sender,
      to: [invitation.replyTo],
      subject: "Re: Delayed signup",
      text: "CONFIRM",
    });

    const lastReply = harness.sentEmails.at(-1);
    expect(lastReply?.to).toBe(sender);
    expect(lastReply?.text).toContain("invalid or expired");
    expect(harness.createdUsers).toHaveLength(0);
  });

  it("integrations-email-013 bounds unconfirmed signup messages from one sender", async () => {
    const harness = createEmailHarness();
    const sender = createUniqueEmailSignupAddressFixture();

    for (let index = 1; index <= 4; index += 1) {
      await harness.deliverInboundEmail({
        from: sender,
        subject: `Request ${index}`,
        text: `Different request body ${index}`,
      });
    }

    const confirmInvitations = harness.sentEmails.filter((item) => {
      return item.text.includes("CONFIRM");
    });
    expect(confirmInvitations).toHaveLength(3);
    expect(harness.createdUsers).toHaveLength(0);
  });
});

describe("Email integration", () => {
  it("integrations-email-048 rejects a forged login sender without starting a task or replying", async () => {
    const harness = createEmailHarness();
    const admin = await harness.provisionProAdmin();

    await harness.deliverInboundEmail({
      from: admin.email,
      subject: "Spoofed request",
      text: "Do something",
      authentication: { spf: "pass", dkim: "pass", dmarc: "fail" },
    });

    await expect(
      harness.listThreadIds(admin.userId, admin.orgId),
    ).resolves.toHaveLength(0);
    expect(harness.sentEmails).toHaveLength(0);
  });

  it("integrations-email-047 (1/2) automatically connects the login email and ignores emails after unlinking", async () => {
    const harness = createEmailHarness();
    const admin = await harness.provisionProAdmin();

    const initial = await harness.getLinkStatus(admin.userId, admin.orgId);
    expect(initial.emails).toStrictEqual([admin.email]);

    await harness.unlinkEmail(admin.userId, admin.orgId, admin.email);
    const afterUnlink = await harness.getLinkStatus(admin.userId, admin.orgId);
    expect(afterUnlink.emails).toStrictEqual([]);

    await harness.deliverInboundEmail({
      from: admin.email,
      subject: "While unlinked",
      text: "Should be ignored",
    });
    await expect(
      harness.listThreadIds(admin.userId, admin.orgId),
    ).resolves.toHaveLength(0);
    const stillUnlinked = await harness.getLinkStatus(
      admin.userId,
      admin.orgId,
    );
    expect(stillUnlinked.emails).toStrictEqual([]);
  });

  it("integrations-email-047 (2/2) allows explicit reconnection of the login email and rejects foreign addresses", async () => {
    const harness = createEmailHarness();
    await harness.configureRunner();
    const admin = await harness.provisionProAdmin({ useRolloutAddress: true });
    await harness.getLinkStatus(admin.userId, admin.orgId);
    await harness.unlinkEmail(admin.userId, admin.orgId, admin.email);

    await harness.connectAddress(admin.userId, admin.orgId, admin.email, [200]);
    const reconnected = await harness.getLinkStatus(admin.userId, admin.orgId);
    expect(reconnected.emails).toStrictEqual([admin.email]);

    await harness.deliverInboundEmail({
      from: admin.email,
      subject: "After reconnect",
      text: "Start a chat now",
    });
    await expect(
      harness.listThreadIds(admin.userId, admin.orgId),
    ).resolves.toHaveLength(1);

    await harness.connectAddress(
      admin.userId,
      admin.orgId,
      "someone-else@example.com",
      [403],
    );
  });

  async function deliverPrivateAttachmentEmail() {
    const harness = createEmailHarness();
    await harness.configureRunner();
    const admin = await harness.provisionProAdmin({ useRolloutAddress: true });
    const emailId = randomUUID();
    const attachmentId = randomUUID();
    const downloadUrl = `${S3_DOWNLOAD_ORIGIN}/attachments/${attachmentId}/comparison.txt`;
    let downloadAuthorizationHeader: string | null = "unseen";

    server.use(
      http.get(
        `https://api.resend.com/emails/receiving/${emailId}/attachments/${attachmentId}`,
        ({ request }) => {
          if (
            request.headers.get("authorization") !==
            `Bearer ${env("RESEND_API_KEY")}`
          ) {
            return HttpResponse.json(
              { error: "Unauthorized" },
              { status: 401 },
            );
          }
          return HttpResponse.json({
            id: attachmentId,
            download_url: downloadUrl,
          });
        },
      ),
      http.get(downloadUrl, ({ request }) => {
        downloadAuthorizationHeader = request.headers.get("authorization");
        return new HttpResponse("A private comparison", {
          status: 200,
          headers: { "content-type": "text/plain" },
        });
      }),
    );

    await harness.deliverInboundEmail({
      emailId,
      from: admin.email,
      subject: "Compare attachment",
      text: "Please inspect the attached file.",
      attachments: [{ id: attachmentId, filename: "comparison.txt" }],
    });

    const threads = await harness.listThreadIds(admin.userId, admin.orgId);
    expect(threads).toHaveLength(1);
    const threadId = threads[0];
    if (!threadId) {
      throw new Error("Expected one created email conversation");
    }
    harness.signIn(admin.userId, admin.orgId);
    const events = await readProjectedChatEvents(context, {
      threadId,
      headers: AUTH_HEADERS,
    });
    const promptEvent = events.find((event) => {
      return event.eventType === "input.prompt";
    });
    if (!promptEvent || promptEvent.eventType !== "input.prompt") {
      throw new Error("Expected input.prompt event");
    }
    const filePart = promptEvent.userMessage.parts.find((part) => {
      return part.type === "file";
    });
    if (!filePart || filePart.type !== "file" || !filePart.fileId) {
      throw new Error("Expected file part with fileId in input.prompt");
    }
    return {
      harness,
      admin,
      downloadUrl,
      downloadAuthorizationHeader,
      filePart,
      fileId: filePart.fileId,
    };
  }

  it("integrations-email-040 (1/2) downloads and stores the attachment without forwarding the Resend credential and records the prompt file part", async () => {
    const { harness, downloadAuthorizationHeader, filePart } =
      await deliverPrivateAttachmentEmail();

    expect(downloadAuthorizationHeader).toBeNull();
    const storedAttachment = harness.s3Puts.find((put) => {
      return put.bodyText === "A private comparison";
    });
    expect(storedAttachment).toBeDefined();
    expect(storedAttachment?.contentType).toBe("text/plain");
    expect(filePart.filenameSnapshot).toBe("comparison.txt");
    expect(filePart.contentType).toBe("text/plain");
  });

  it("integrations-email-040 (2/2) resolves the attachment privately for the owner and denies an outsider", async () => {
    const { harness, admin, downloadUrl, fileId } =
      await deliverPrivateAttachmentEmail();
    const outsiderUserId = `user_outsider_${randomUUID()}`;
    const outsiderOrgId = `org_outsider_${randomUUID()}`;
    harness.addDirectoryUser({
      id: outsiderUserId,
      email: `outsider-${randomUUID()}@workspace.test`,
      orgIds: [outsiderOrgId],
    });
    const fileUrlClient = setupApp({ context, routes: webFileUrlRoutes })(
      webFilesContract,
    );

    harness.signIn(admin.userId, admin.orgId);
    const resolved = await accept(
      fileUrlClient.fileUrl({
        headers: AUTH_HEADERS,
        query: { file_id: fileId },
      }),
      [200],
    );
    expect(resolved.body.publicUrl).toBeNull();
    expect(resolved.body.url).not.toBe(downloadUrl);

    harness.signIn(outsiderUserId, outsiderOrgId);
    await accept(
      fileUrlClient.fileUrl({
        headers: AUTH_HEADERS,
        query: { file_id: fileId },
      }),
      [404],
    );
  });
});

describe("Email multi-account connections", () => {
  it("integrations-email-060 allows reconnecting the login email to another workspace after unlinking", async () => {
    const harness = createEmailHarness();
    const userId = `user_multi_${randomUUID()}`;
    const orgOne = `org_one_${randomUUID()}`;
    const orgTwo = `org_two_${randomUUID()}`;
    const email = `member-${randomUUID()}@workspace.test`;
    harness.addDirectoryUser({ id: userId, email, orgIds: [orgOne, orgTwo] });

    const firstStatus = await harness.getLinkStatus(userId, orgOne);
    expect(firstStatus.emails).toStrictEqual([email]);

    const secondInitial = await harness.getLinkStatus(userId, orgTwo);
    expect(secondInitial.emails).toStrictEqual([]);
    await harness.connectAddress(userId, orgTwo, email, [409]);

    await harness.unlinkEmail(userId, orgOne, email);
    const secondAfterUnlink = await harness.getLinkStatus(userId, orgTwo);
    expect(secondAfterUnlink.emails).toStrictEqual([]);

    const { code } = await harness.createLinkCode(userId, orgTwo);
    await harness.deliverInboundEmail({
      from: email,
      subject: "Connect my login email",
      text: code,
    });

    const secondFinal = await harness.getLinkStatus(userId, orgTwo);
    expect(secondFinal.emails).toStrictEqual([email]);
    const firstFinal = await harness.getLinkStatus(userId, orgOne);
    expect(firstFinal.emails).toStrictEqual([]);
  });

  it("integrations-email-062 (1/4) ignores connection codes sent to okou+confirm addresses", async () => {
    const harness = createEmailHarness();
    const admin = await harness.provisionProAdmin();
    const firstExternal = `alt1-${randomUUID()}@external.test`;

    const initial = await harness.getLinkStatus(admin.userId, admin.orgId);
    expect(initial.emails).toStrictEqual([admin.email]);

    const firstCode = await harness.createLinkCode(admin.userId, admin.orgId);
    await harness.deliverInboundEmail({
      from: firstExternal,
      to: [`okou+confirm-${"a".repeat(32)}@okou.io`],
      subject: firstCode.code,
      text: "",
    });
    expect(
      (await harness.getLinkStatus(admin.userId, admin.orgId)).emails,
    ).toStrictEqual([admin.email]);
  });

  it("integrations-email-062 (2/4) binds multiple non-login email addresses via subject and body codes without starting tasks", async () => {
    const harness = createEmailHarness();
    const admin = await harness.provisionProAdmin();
    const firstExternal = `alt1-${randomUUID()}@external.test`;
    const secondExternal = `alt2-${randomUUID()}@external.test`;

    await harness.getLinkStatus(admin.userId, admin.orgId);
    const [firstCode, secondCode] = await Promise.all([
      harness.createLinkCode(admin.userId, admin.orgId),
      harness.createLinkCode(admin.userId, admin.orgId),
    ]);
    await harness.deliverInboundEmail({
      from: firstExternal,
      subject: firstCode.code,
      text: "",
    });
    await harness.deliverInboundEmail({
      from: secondExternal,
      subject: "Link second address",
      text: `${secondCode.code}\nSent from my phone`,
    });

    expect(
      (await harness.getLinkStatus(admin.userId, admin.orgId)).emails,
    ).toStrictEqual([admin.email, firstExternal, secondExternal]);
    await expect(
      harness.listThreadIds(admin.userId, admin.orgId),
    ).resolves.toHaveLength(0);
  });

  it("integrations-email-062 (3/4) creates a conversation for an ordinary request from the subject-linked non-login address", async () => {
    const harness = createEmailHarness();
    const [, admin] = await Promise.all([
      harness.configureRunner(),
      harness.provisionProAdmin(),
    ]);
    const firstExternal = `alt1-${randomUUID()}@external.test`;
    const secondExternal = `alt2-${randomUUID()}@external.test`;

    const [firstCode, secondCode] = await Promise.all([
      harness.createLinkCode(admin.userId, admin.orgId),
      harness.createLinkCode(admin.userId, admin.orgId),
    ]);
    await Promise.all([
      harness.deliverInboundEmail({
        from: firstExternal,
        subject: firstCode.code,
        text: "",
      }),
      harness.deliverInboundEmail({
        from: secondExternal,
        subject: "Link second address",
        text: `${secondCode.code}\nSent from my phone`,
      }),
    ]);

    await harness.deliverInboundEmail({
      from: firstExternal,
      subject: "First ordinary request",
      text: "Check my notes",
    });

    await expect(
      harness.listThreadIds(admin.userId, admin.orgId),
    ).resolves.toHaveLength(1);
  });

  it("integrations-email-062 (4/4) creates a conversation for an ordinary request from the body-linked non-login address", async () => {
    const harness = createEmailHarness();
    const [, admin] = await Promise.all([
      harness.configureRunner(),
      harness.provisionProAdmin(),
    ]);
    const firstExternal = `alt1-${randomUUID()}@external.test`;
    const secondExternal = `alt2-${randomUUID()}@external.test`;

    const [firstCode, secondCode] = await Promise.all([
      harness.createLinkCode(admin.userId, admin.orgId),
      harness.createLinkCode(admin.userId, admin.orgId),
    ]);
    await Promise.all([
      harness.deliverInboundEmail({
        from: firstExternal,
        subject: firstCode.code,
        text: "",
      }),
      harness.deliverInboundEmail({
        from: secondExternal,
        subject: "Link second address",
        text: `${secondCode.code}\nSent from my phone`,
      }),
    ]);

    await harness.deliverInboundEmail({
      from: secondExternal,
      subject: "Second ordinary request",
      text: "Draft an update",
    });

    await expect(
      harness.listThreadIds(admin.userId, admin.orgId),
    ).resolves.toHaveLength(1);
  });

  it("integrations-email-063 deduplicates verification webhook retries and cannot reuse a code for another sender", async () => {
    const harness = createEmailHarness();
    const userId = `user_dedup_${randomUUID()}`;
    const orgId = `org_dedup_${randomUUID()}`;
    const loginEmail = `login-${randomUUID()}@workspace.test`;
    const firstAddress = `new-${randomUUID()}@external.test`;
    const otherAddress = `other-${randomUUID()}@external.test`;
    harness.addDirectoryUser({
      id: userId,
      email: loginEmail,
      orgIds: [orgId],
    });
    await harness.getLinkStatus(userId, orgId);

    const { code } = await harness.createLinkCode(userId, orgId);
    const codeEmailId = randomUUID();
    const codeMessageId = `<code-${randomUUID()}@external.test>`;
    const codeSpec: InboundEmailSpec = {
      emailId: codeEmailId,
      messageId: codeMessageId,
      from: firstAddress,
      subject: "Verify email",
      text: code,
    };

    await harness.deliverInboundEmail(codeSpec);
    await harness.deliverInboundEmail(codeSpec);
    await harness.deliverInboundEmail({
      from: otherAddress,
      subject: "Steal code",
      text: code,
    });

    expect((await harness.getLinkStatus(userId, orgId)).emails).toStrictEqual([
      loginEmail,
      firstAddress,
    ]);
    const connectedConfirmations = harness.sentEmails.filter((item) => {
      return item.text.includes("Email connected.");
    });
    expect(connectedConfirmations).toHaveLength(1);

    await harness.unlinkEmail(userId, orgId, firstAddress);
    await harness.deliverInboundEmail(codeSpec);
    expect((await harness.getLinkStatus(userId, orgId)).emails).toStrictEqual([
      loginEmail,
    ]);
  });

  it("integrations-email-064 rejects another workspace with a reply and allows moving only after disconnect and a fresh proof", async () => {
    const harness = createEmailHarness();
    const firstUserId = `user_ws1_${randomUUID()}`;
    const firstOrgId = `org_ws1_${randomUUID()}`;
    const firstLogin = `owner1-${randomUUID()}@workspace.test`;
    const secondUserId = `user_ws2_${randomUUID()}`;
    const secondOrgId = `org_ws2_${randomUUID()}`;
    const secondLogin = `owner2-${randomUUID()}@workspace.test`;
    const sharedAddress = `shared-${randomUUID()}@external.test`;

    harness.addDirectoryUser({
      id: firstUserId,
      email: firstLogin,
      orgIds: [firstOrgId],
    });
    harness.addDirectoryUser({
      id: secondUserId,
      email: secondLogin,
      orgIds: [secondOrgId],
    });
    await harness.getLinkStatus(firstUserId, firstOrgId);
    await harness.getLinkStatus(secondUserId, secondOrgId);

    const firstCode = await harness.createLinkCode(firstUserId, firstOrgId);
    const firstCodeSpec: InboundEmailSpec = {
      emailId: randomUUID(),
      messageId: `<first-code-${randomUUID()}@external.test>`,
      from: sharedAddress,
      subject: "Link first workspace",
      text: firstCode.code,
    };
    await harness.deliverInboundEmail(firstCodeSpec);

    const secondCode = await harness.createLinkCode(secondUserId, secondOrgId);
    await harness.deliverInboundEmail({
      from: sharedAddress,
      subject: "Try second workspace",
      text: secondCode.code,
    });

    expect(
      (await harness.getLinkStatus(secondUserId, secondOrgId)).emails,
    ).toStrictEqual([secondLogin]);
    expect(harness.sentEmails.at(-1)?.to).toBe(sharedAddress);
    expect(harness.sentEmails.at(-1)?.text).toContain(
      "already connected to another account or workspace",
    );
    expect(
      (await harness.getLinkStatus(firstUserId, firstOrgId)).emails,
    ).toStrictEqual([firstLogin, sharedAddress]);

    await harness.unlinkEmail(firstUserId, firstOrgId, sharedAddress);
    await harness.deliverInboundEmail(firstCodeSpec);
    expect(
      (await harness.getLinkStatus(firstUserId, firstOrgId)).emails,
    ).toStrictEqual([firstLogin]);

    const freshCode = await harness.createLinkCode(secondUserId, secondOrgId);
    await harness.deliverInboundEmail({
      from: sharedAddress,
      subject: "Move to second workspace",
      text: freshCode.code,
    });
    expect(
      (await harness.getLinkStatus(secondUserId, secondOrgId)).emails,
    ).toStrictEqual([secondLogin, sharedAddress]);
    expect(
      (await harness.getLinkStatus(firstUserId, firstOrgId)).emails,
    ).toStrictEqual([firstLogin]);
  });

  it("integrations-email-065 rejects expired verification without creating a connection", async () => {
    const harness = createEmailHarness();
    const userId = `user_exp_${randomUUID()}`;
    const orgId = `org_exp_${randomUUID()}`;
    const loginEmail = `login-${randomUUID()}@workspace.test`;
    const newAddress = `expired-${randomUUID()}@external.test`;
    harness.addDirectoryUser({
      id: userId,
      email: loginEmail,
      orgIds: [orgId],
    });
    await harness.getLinkStatus(userId, orgId);

    mockNow(harness.realWallNow - 11 * 60 * 1000);
    const { code } = await harness.createLinkCode(userId, orgId);
    clearMockNow();

    await harness.deliverInboundEmail({
      from: newAddress,
      subject: "Expired code",
      text: code,
    });

    expect((await harness.getLinkStatus(userId, orgId)).emails).toStrictEqual([
      loginEmail,
    ]);
  });

  it("integrations-email-066 rejects forged verification without creating a connection", async () => {
    const harness = createEmailHarness();
    const userId = `user_forged_${randomUUID()}`;
    const orgId = `org_forged_${randomUUID()}`;
    const loginEmail = `login-${randomUUID()}@workspace.test`;
    const newAddress = `forged-${randomUUID()}@external.test`;
    harness.addDirectoryUser({
      id: userId,
      email: loginEmail,
      orgIds: [orgId],
    });
    await harness.getLinkStatus(userId, orgId);

    const { code } = await harness.createLinkCode(userId, orgId);
    await harness.deliverInboundEmail({
      from: newAddress,
      subject: "Forged code",
      text: code,
      authentication: { spf: "pass", dkim: "pass", dmarc: "fail" },
    });

    expect((await harness.getLinkStatus(userId, orgId)).emails).toStrictEqual([
      loginEmail,
    ]);
  });

  it("integrations-email-072 does not route an existing mailbox for a banned account", async () => {
    const harness = createEmailHarness();
    const admin = await harness.provisionProAdmin({ enableEmailSwitch: true });
    const gmailAddress = `gmail-banned-${randomUUID()}@external.test`;
    await harness.connectGmailMailbox(admin, gmailAddress);
    harness.addDirectoryUser({
      id: admin.userId,
      email: admin.email,
      banned: true,
      orgIds: [admin.orgId],
    });

    await harness.deliverInboundEmail({
      from: gmailAddress,
      subject: "Banned account",
      text: "Should not route",
    });

    await expect(
      harness.listThreadIds(admin.userId, admin.orgId),
    ).resolves.toHaveLength(0);
    expect(harness.sentEmails).toHaveLength(0);
  });

  it("integrations-email-074 (1/2) automatically adds gmail accounts and keeps both listed after deleting the login connector account", async () => {
    const harness = createEmailHarness();
    const userId = `user_gmail_${randomUUID()}`;
    const orgId = `org_gmail_${randomUUID()}`;
    const loginEmail = `login-gmail-${randomUUID()}@gmail.test`;
    const secondEmail = `second-gmail-${randomUUID()}@gmail.test`;
    harness.addDirectoryUser({
      id: userId,
      email: loginEmail,
      orgIds: [orgId],
    });

    const loginConnectionId = await harness.connectGmailMailbox(
      { userId, orgId },
      loginEmail,
      "sub-login-gmail",
    );
    await harness.connectGmailMailbox(
      { userId, orgId },
      secondEmail,
      "sub-second-gmail",
    );

    const initial = await harness.getLinkStatus(userId, orgId);
    expect(initial.emails).toStrictEqual([loginEmail, secondEmail]);
    expect(initial.emailSources).toStrictEqual({
      [loginEmail]: "gmail",
      [secondEmail]: "gmail",
    });

    harness.signIn(userId, orgId);
    await accept(
      setupApp({ context, routes: connectorAccountRoutes })(
        connectorAccountsContract,
      ).delete({
        headers: AUTH_HEADERS,
        params: { connectionId: loginConnectionId },
        body: { target: { kind: "builtin", connectorSlug: "gmail" } },
      }),
      [200],
    );
    const afterConnectorDelete = await harness.getLinkStatus(userId, orgId);
    expect(afterConnectorDelete.emails).toStrictEqual([
      loginEmail,
      secondEmail,
    ]);
  });

  it("integrations-email-074 (2/2) preserves individual deletion of a gmail-added email and does not relink it on inbound mail", async () => {
    const harness = createEmailHarness();
    const userId = `user_gmail_${randomUUID()}`;
    const orgId = `org_gmail_${randomUUID()}`;
    const loginEmail = `login-gmail-${randomUUID()}@gmail.test`;
    const secondEmail = `second-gmail-${randomUUID()}@gmail.test`;
    harness.addDirectoryUser({
      id: userId,
      email: loginEmail,
      orgIds: [orgId],
    });

    const loginConnectionId = await harness.connectGmailMailbox(
      { userId, orgId },
      loginEmail,
      "sub-login-gmail",
    );
    await harness.connectGmailMailbox(
      { userId, orgId },
      secondEmail,
      "sub-second-gmail",
    );

    harness.signIn(userId, orgId);
    await accept(
      setupApp({ context, routes: connectorAccountRoutes })(
        connectorAccountsContract,
      ).delete({
        headers: AUTH_HEADERS,
        params: { connectionId: loginConnectionId },
        body: { target: { kind: "builtin", connectorSlug: "gmail" } },
      }),
      [200],
    );
    await harness.unlinkEmail(userId, orgId, secondEmail);
    await harness.deliverInboundEmail({
      from: secondEmail,
      subject: "After individual deletion",
      text: "Do not relink",
    });

    const finalStatus = await harness.getLinkStatus(userId, orgId);
    expect(finalStatus.emails).toStrictEqual([loginEmail]);
    expect(finalStatus.emailSources).toStrictEqual({});
  });
});

interface RunOrgSpec {
  readonly id: string;
  readonly name: string;
  readonly slug?: string;
}

interface RunDirectoryUser {
  readonly id: string;
  readonly email: string;
  readonly externalId?: string;
  readonly verified?: boolean;
  readonly banned?: boolean;
  readonly orgs: readonly RunOrgSpec[];
}

interface DetailedSentEmail {
  readonly to: string;
  readonly subject: string;
  readonly text: string;
  readonly replyTo: string | undefined;
  readonly headers: Readonly<Record<string, string>>;
  readonly tags: readonly { readonly name: string; readonly value: string }[];
  readonly attachments: readonly {
    readonly filename: string;
    readonly contentType: string;
    readonly path: string;
  }[];
}

function readStringRecord(value: unknown): Record<string, string> {
  if (!isRecord(value)) {
    return {};
  }
  const out: Record<string, string> = {};
  for (const [key, entry] of Object.entries(value)) {
    if (typeof entry === "string") {
      out[key] = entry;
    }
  }
  return out;
}

function readEmailTags(
  value: unknown,
): readonly { readonly name: string; readonly value: string }[] {
  if (!Array.isArray(value)) {
    return [];
  }
  return value.flatMap((item) => {
    if (
      isRecord(item) &&
      typeof item.name === "string" &&
      typeof item.value === "string"
    ) {
      return [{ name: item.name, value: item.value }];
    }
    return [];
  });
}

function readEmailAttachments(value: unknown): readonly {
  readonly filename: string;
  readonly contentType: string;
  readonly path: string;
}[] {
  if (!Array.isArray(value)) {
    return [];
  }
  return value.flatMap((item) => {
    if (
      isRecord(item) &&
      typeof item.filename === "string" &&
      typeof item.contentType === "string" &&
      typeof item.path === "string"
    ) {
      return [
        {
          filename: item.filename,
          contentType: item.contentType,
          path: item.path,
        },
      ];
    }
    return [];
  });
}

function readDetailedSentEmail(payload: unknown): DetailedSentEmail {
  const base = readSentEmail(payload);
  if (!isRecord(payload)) {
    throw new Error("Expected Resend send payload object");
  }
  return {
    ...base,
    headers: readStringRecord(payload.headers),
    tags: readEmailTags(payload.tags),
    attachments: readEmailAttachments(payload.attachments),
  };
}

function threadIdFromExecution(execution: RunnerExecutionInput): string {
  const prefix = "thread:";
  if (!execution.reuseKey?.startsWith(prefix)) {
    throw new Error(
      `Expected thread reuseKey, got ${String(execution.reuseKey)}`,
    );
  }
  return execution.reuseKey.slice(prefix.length);
}

function encodeBase64Url(text: string): string {
  return Buffer.from(text, "utf8").toString("base64url");
}

function buildGmailMessageFixture(args: {
  readonly id: string;
  readonly threadId: string;
  readonly internalDate: string;
  readonly messageId: string;
  readonly subject: string;
  readonly from: string;
  readonly to?: string;
  readonly date?: string;
  readonly body: string;
  readonly labelIds?: readonly string[];
}) {
  return {
    id: args.id,
    threadId: args.threadId,
    internalDate: args.internalDate,
    labelIds: args.labelIds ? [...args.labelIds] : ["INBOX"],
    payload: {
      mimeType: "text/plain",
      filename: "",
      headers: [
        { name: "Message-ID", value: args.messageId },
        { name: "Subject", value: args.subject },
        { name: "From", value: args.from },
        { name: "To", value: args.to ?? EMAIL_CHANNEL_ADDRESS },
        { name: "Date", value: args.date ?? "Thu, 15 Oct 2026 12:00:00 +0000" },
      ],
      body: { data: encodeBase64Url(args.body) },
      parts: [],
    },
  };
}

function readStringArrayProp(
  query: unknown,
  key: string,
): readonly string[] | null {
  if (!isRecord(query)) {
    return null;
  }
  const value = query[key];
  if (!Array.isArray(value)) {
    return null;
  }
  return value.filter((entry): entry is string => {
    return typeof entry === "string";
  });
}

function matchesRunDirectoryQuery(
  entry: RunDirectoryUser,
  query: unknown,
): boolean {
  const requestedEmails = readStringArrayProp(query, "emailAddress");
  if (
    requestedEmails !== null &&
    !requestedEmails
      .map((item) => {
        return item.toLowerCase();
      })
      .includes(entry.email.toLowerCase())
  ) {
    return false;
  }
  const requestedUserIds = readStringArrayProp(query, "userId");
  if (requestedUserIds !== null && !requestedUserIds.includes(entry.id)) {
    return false;
  }
  const requestedExternalIds = readStringArrayProp(query, "externalId");
  if (
    requestedExternalIds !== null &&
    (!entry.externalId || !requestedExternalIds.includes(entry.externalId))
  ) {
    return false;
  }
  return true;
}

describe("Email integration runs", () => {
  const runsApi = createRunsApi(context);
  const webhooksApi = createWebhookCallbackApi(context);

  function createEmailRunHarness() {
    const realWallNow = now();
    onTestFinished(() => {
      clearMockNow();
    });

    mockEnv("RESEND_API_KEY", `re_test_${randomUUID()}`);
    mockEnv(
      "RESEND_WEBHOOK_SECRET",
      `whsec_${randomBytes(24).toString("base64")}`,
    );
    mockEnv("APP_URL", "https://app.okou.ai");

    const sentEmails: DetailedSentEmail[] = [];
    const createdUsers: Record<string, unknown>[] = [];
    const createdOrgs: Record<string, unknown>[] = [];
    const directoryUsers: RunDirectoryUser[] = [];
    const receivedEmails = new Map<string, Record<string, unknown>>();
    const s3Puts: S3PutCapture[] = [];
    const headSizeOverrides = new Map<string, number>();
    const activeRuns = new Map<
      string,
      {
        readonly actor: ApiTestUser;
        readonly execution: RunnerExecutionInput;
      }
    >();

    context.mocks.resend.send.mockImplementation((payload: unknown) => {
      sentEmails.push(readDetailedSentEmail(payload));
      return Promise.resolve({
        data: { id: `re_sent_${randomUUID()}` },
        error: null,
      });
    });

    context.mocks.clerk.blocklistIdentifiers.getBlocklistIdentifierList.mockResolvedValue(
      { data: [], totalCount: 0 },
    );

    function installS3Mock(): void {
      context.mocks.s3.send.mockImplementation((cmd: unknown) => {
        if (cmd instanceof PutObjectCommand) {
          const body = cmd.input.Body;
          const bodyText =
            typeof body === "string"
              ? body
              : body instanceof Uint8Array
                ? new TextDecoder().decode(body)
                : "";
          s3Puts.push({
            bucket: cmd.input.Bucket,
            key: cmd.input.Key,
            contentType: cmd.input.ContentType,
            bodyText,
          });
          return Promise.resolve({ ETag: "etag-email" });
        }
        if (cmd instanceof HeadObjectCommand) {
          const key = cmd.input.Key ?? "";
          for (const [
            idFragment,
            overrideSize,
          ] of headSizeOverrides.entries()) {
            if (key.includes(idFragment)) {
              return Promise.resolve({
                ContentLength: overrideSize,
                ContentType: "text/plain",
                ETag: '"etag-email"',
              });
            }
          }
          const found = s3Puts.find((put) => {
            return put.key === key;
          });
          if (found) {
            return Promise.resolve({
              ContentLength: Buffer.byteLength(found.bodyText, "utf8"),
              ContentType: found.contentType,
              ETag: '"etag-email"',
            });
          }
          return Promise.resolve({
            ContentLength: 1024,
            ContentType: "text/plain",
            ETag: '"etag-email"',
          });
        }
        if (cmd instanceof GetObjectCommand) {
          const key = cmd.input.Key ?? "";
          let overrideSize: number | undefined;
          for (const [idFragment, size] of headSizeOverrides.entries()) {
            if (key.includes(idFragment)) {
              overrideSize = size;
              break;
            }
          }
          const found = s3Puts.find((put) => {
            return put.key === key;
          });
          const payloadBytes =
            overrideSize !== undefined
              ? Buffer.alloc(overrideSize, 0x61)
              : Buffer.from(found?.bodyText ?? "attachment-body", "utf8");
          return Promise.resolve({
            ContentLength: payloadBytes.length,
            ContentType: found?.contentType ?? "text/plain",
            ETag: '"etag-email"',
            Body: {
              transformToByteArray: () => {
                return Promise.resolve(new Uint8Array(payloadBytes));
              },
              transformToString: () => {
                return Promise.resolve(payloadBytes.toString("utf8"));
              },
              async *[Symbol.asyncIterator]() {
                yield payloadBytes;
              },
            },
          });
        }
        return Promise.resolve({ Contents: [], IsTruncated: false });
      });
    }

    installS3Mock();

    function formatRunClerkUser(user: RunDirectoryUser) {
      return formatClerkUser({
        id: user.id,
        email: user.email,
        verified: user.verified,
        banned: user.banned,
        orgIds: user.orgs.map((org) => {
          return org.id;
        }),
      });
    }

    function syncClerkDirectory(): void {
      const snapshot = [...directoryUsers];
      context.mocks.clerk.users.getUser.mockImplementation(
        (userId: unknown) => {
          const found = snapshot.find((entry) => {
            return entry.id === userId;
          });
          return found
            ? Promise.resolve(formatRunClerkUser(found))
            : Promise.reject(new ClerkUserNotFoundTestError());
        },
      );
      context.mocks.clerk.users.getUserList.mockImplementation(
        (query: unknown) => {
          const matched = snapshot.filter((entry) => {
            return matchesRunDirectoryQuery(entry, query);
          });
          return Promise.resolve({
            data: matched.map(formatRunClerkUser),
            totalCount: matched.length,
          });
        },
      );
      context.mocks.clerk.users.getOrganizationMembershipList.mockImplementation(
        (query: unknown) => {
          const userId =
            isRecord(query) && typeof query.userId === "string"
              ? query.userId
              : "";
          const found = snapshot.find((entry) => {
            return entry.id === userId;
          });
          const items = (found?.orgs ?? []).map((org) => {
            return {
              id: `orgmem_${org.id.slice(-8)}_${userId.slice(-8)}`,
              role: "org:admin",
              organization: {
                id: org.id,
                slug: org.slug ?? `org-${org.id.slice(-8)}`,
                name: org.name,
              },
              publicUserData: { userId },
              createdAt: realWallNow,
            };
          });
          return Promise.resolve({ data: items, totalCount: items.length });
        },
      );
      context.mocks.clerk.organizations.getOrganizationMembershipList.mockImplementation(
        (query: unknown) => {
          const orgId =
            isRecord(query) && typeof query.organizationId === "string"
              ? query.organizationId
              : "";
          const items = snapshot
            .filter((entry) => {
              return entry.orgs.some((org) => {
                return org.id === orgId;
              });
            })
            .map((entry) => {
              const matchedOrg = entry.orgs.find((org) => {
                return org.id === orgId;
              });
              return {
                id: `orgmem_${orgId.slice(-8)}_${entry.id.slice(-8)}`,
                role: "org:admin",
                organization: {
                  id: orgId,
                  slug: matchedOrg?.slug ?? `org-${orgId.slice(-8)}`,
                  name: matchedOrg?.name ?? "Workspace",
                },
                publicUserData: { userId: entry.id },
                createdAt: realWallNow,
              };
            });
          return Promise.resolve({ data: items, totalCount: items.length });
        },
      );
      context.mocks.clerk.organizations.getOrganization.mockImplementation(
        (query: unknown) => {
          const orgId =
            isRecord(query) && typeof query.organizationId === "string"
              ? query.organizationId
              : null;
          const slug =
            isRecord(query) && typeof query.slug === "string"
              ? query.slug
              : null;
          for (const entry of snapshot) {
            const matchedOrg = entry.orgs.find((org) => {
              return (
                (orgId !== null && org.id === orgId) ||
                (slug !== null && org.slug === slug)
              );
            });
            if (matchedOrg) {
              return Promise.resolve({
                id: matchedOrg.id,
                slug: matchedOrg.slug ?? `org-${matchedOrg.id.slice(-8)}`,
                name: matchedOrg.name,
                createdBy: entry.id,
                maxAllowedMemberships: 3,
              });
            }
          }
          return Promise.reject(new ClerkUserNotFoundTestError());
        },
      );
    }

    function enableSignupProvisioning(): void {
      context.mocks.clerk.users.createUser.mockImplementation(
        (args: unknown) => {
          if (!isRecord(args)) {
            throw new Error("Expected Clerk createUser object");
          }
          createdUsers.push(args);
          const emails = readStringArrayProp(args, "emailAddress");
          const email = emails?.[0] ?? "";
          const userId = `user_signup_${randomUUID()}`;
          const createdUser: RunDirectoryUser = {
            id: userId,
            email,
            externalId:
              typeof args.externalId === "string" ? args.externalId : undefined,
            verified: true,
            orgs: [],
          };
          addDirectoryUser(createdUser);
          return Promise.resolve(formatRunClerkUser(createdUser));
        },
      );
      context.mocks.clerk.organizations.createOrganization.mockImplementation(
        (args: unknown) => {
          if (!isRecord(args)) {
            throw new Error("Expected Clerk createOrganization object");
          }
          createdOrgs.push(args);
          const orgId = `org_signup_${randomUUID()}`;
          const createdBy =
            typeof args.createdBy === "string" ? args.createdBy : "";
          const slug =
            typeof args.slug === "string"
              ? args.slug
              : `org-${orgId.slice(-8)}`;
          const name =
            typeof args.name === "string" ? args.name : "My workspace";
          const existingIndex = directoryUsers.findIndex((entry) => {
            return entry.id === createdBy;
          });
          if (existingIndex !== -1) {
            const existing = directoryUsers[existingIndex];
            if (existing) {
              directoryUsers[existingIndex] = {
                ...existing,
                orgs: [...existing.orgs, { id: orgId, name, slug }],
              };
            }
          }
          syncClerkDirectory();
          return Promise.resolve({
            id: orgId,
            slug,
            name,
            createdBy,
          });
        },
      );
    }

    syncClerkDirectory();

    server.use(
      http.get(
        "https://api.resend.com/emails/receiving/:emailId",
        ({ params, request }) => {
          if (
            request.headers.get("authorization") !==
            `Bearer ${env("RESEND_API_KEY")}`
          ) {
            return HttpResponse.json(
              { error: "Unauthorized" },
              { status: 401 },
            );
          }
          const emailId = String(params.emailId);
          const found = receivedEmails.get(emailId);
          if (!found) {
            return HttpResponse.json({ error: "Not found" }, { status: 404 });
          }
          return HttpResponse.json(found);
        },
      ),
    );

    function addDirectoryUser(user: RunDirectoryUser): void {
      const existingIndex = directoryUsers.findIndex((entry) => {
        return entry.id === user.id;
      });
      if (existingIndex !== -1) {
        directoryUsers[existingIndex] = user;
      } else {
        directoryUsers.push(user);
      }
      syncClerkDirectory();
    }

    function signIn(userId: string, orgId: string): void {
      createRouteMocks(context).clerk.session(userId, orgId, "org:admin");
    }

    function actorFor(
      userId: string,
      orgId: string,
      email: string,
    ): ApiTestUser {
      return createBddApi(context).user({
        userId,
        orgId,
        orgRole: "org:admin",
        email,
      });
    }

    function signWebhookPayload(body: Record<string, unknown>) {
      const msgId = `msg_${randomUUID()}`;
      const timestamp = nowDate();
      const webhookSecret = env("RESEND_WEBHOOK_SECRET");
      if (!webhookSecret) {
        throw new Error("Expected RESEND_WEBHOOK_SECRET");
      }
      const rawBody = JSON.stringify(body);
      const signature = new Webhook(webhookSecret).sign(
        msgId,
        timestamp,
        rawBody,
      );
      return {
        headers: {
          "svix-id": msgId,
          "svix-timestamp": String(Math.floor(timestamp.getTime() / 1000)),
          "svix-signature": signature,
        },
      };
    }

    async function deliverInboundWebhookEvent(
      body: Record<string, unknown>,
      options: {
        readonly pendingWorkspace?: boolean;
      } = {},
    ) {
      const signed = signWebhookPayload(body);
      const response = options.pendingWorkspace
        ? await setupRawAppRequest({ context, routes: emailInboundRoutes })(
            "/api/email/inbound",
            {
              method: "POST",
              headers: {
                "content-type": "application/json",
                ...signed.headers,
              },
              body: JSON.stringify(body),
            },
          )
        : await setupApp({ context, routes: emailInboundRoutes })(
            emailInboundContract,
          ).post({ headers: {}, extraHeaders: signed.headers, body });
      return response;
    }

    async function deliverInboundEmail(
      spec: InboundEmailSpec & { readonly allowErrorStatus?: boolean },
    ): Promise<{
      readonly emailId: string;
      readonly messageId: string;
      readonly status: number;
    }> {
      const emailId = spec.emailId ?? randomUUID();
      const messageId = spec.messageId ?? `<msg-${randomUUID()}@sender.test>`;
      receivedEmails.set(emailId, {
        id: emailId,
        from: spec.from,
        to: spec.to ? [...spec.to] : [EMAIL_CHANNEL_ADDRESS],
        message_id: messageId,
        subject: spec.subject ?? "Hello Okou",
        text: spec.text === undefined ? "Please help me with this." : spec.text,
        html: spec.html ?? null,
        headers: spec.headers ?? {},
        authentication:
          spec.authentication === undefined
            ? { spf: "pass", dkim: "pass", dmarc: "pass" }
            : spec.authentication,
        attachments: spec.attachments ? [...spec.attachments] : [],
      });
      const response = await deliverInboundWebhookEvent(
        {
          type: "email.received",
          created_at: nowDate().toISOString(),
          data: {
            email_id: emailId,
            from: spec.from,
            to: spec.to ? [...spec.to] : [EMAIL_CHANNEL_ADDRESS],
            subject: spec.subject ?? "Hello Okou",
          },
        },
        { pendingWorkspace: spec.allowErrorStatus },
      );
      if (!spec.allowErrorStatus && response.status !== 200) {
        throw new Error(
          `Expected 200 from email inbound, got ${response.status}`,
        );
      }
      return { emailId, messageId, status: response.status };
    }

    async function configureRunner(): Promise<string> {
      runsApi.acceptStorageDownloads();
      runsApi.acceptTelemetryIngest();
      const runnerGroup = await runsApi.configureRunnerGroup();
      onTestFinished(async () => {
        for (const entry of activeRuns.values()) {
          await settleIncludingAbort(async () => {
            await runsApi.requestCancelRun(
              entry.actor,
              entry.execution.runId,
              [200, 404],
            );
            await webhooksApi.requestAgentComplete(
              {
                runId: entry.execution.runId,
                exitCode: 1,
                error: "Run cancelled",
              },
              { authorization: `Bearer ${entry.execution.sandboxToken}` },
              [200],
            );
          });
        }
        activeRuns.clear();
      });
      installS3Mock();
      syncClerkDirectory();
      return runnerGroup;
    }

    async function provisionProAdmin(
      options: {
        readonly email?: string;
        readonly enableEmailSwitch?: boolean;
        readonly useRolloutAddress?: boolean;
        readonly orgName?: string;
        readonly extraOrgs?: readonly RunOrgSpec[];
        readonly withPersonalClaudeSubscription?: boolean;
      } = {},
    ) {
      const userId = `user_email_run_${randomUUID()}`;
      const orgId = `org_email_run_${randomUUID()}`;
      const email =
        options.email ??
        (options.useRolloutAddress
          ? createUniqueEmailSignupAddressFixture()
          : `admin-${randomUUID()}@workspace.test`);
      const orgs: RunOrgSpec[] = [
        { id: orgId, name: options.orgName ?? "Workspace" },
        ...(options.extraOrgs ?? []),
      ];
      addDirectoryUser({ id: userId, email, orgs });
      const actor = actorFor(userId, orgId, email);
      mockNow(realWallNow + 30 * 24 * 60 * 60 * 1000);
      const currentPeriodEnd = nowDate();
      clearMockNow();
      await postSubscriptionInvoicePaid(context.signal, {
        orgId,
        userId,
        tier: "pro",
        customerId: apiTestStripeCustomerId(orgId),
        subscriptionId: generatedStripeSubscriptionId(),
        currentPeriodEnd,
      });
      if (options.withPersonalClaudeSubscription) {
        await runsApi.ensurePersonalSubscriptionModel(actor);
      }
      syncClerkDirectory();
      return { userId, orgId, email, actor };
    }

    async function nextExecution(
      runnerGroup: string,
      actor: ApiTestUser,
    ): Promise<RunnerExecutionInput> {
      const execution = await runsApi.nextReceivedExecution(runnerGroup);
      activeRuns.set(execution.runId, { actor, execution });
      return execution;
    }

    async function completeRun(
      execution: RunnerExecutionInput,
      replyText: string,
    ): Promise<void> {
      const headers = { authorization: `Bearer ${execution.sandboxToken}` };
      await webhooksApi.requestAgentEvents(
        {
          runId: execution.runId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 1,
              message: { content: [{ type: "text", text: replyText }] },
            },
          ],
        },
        headers,
        [200],
      );
      await webhooksApi.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode: 0,
          completion: {},
          lastEventSequence: 1,
        },
        headers,
        [200],
      );
      activeRuns.delete(execution.runId);
    }

    function emailClient() {
      return setupApp({ context, routes: integrationsEmailRoutes })(
        integrationsEmailContract,
      );
    }

    function emailSessionClient() {
      return setupApp({ context, routes: integrationsEmailSessionRoutes })(
        integrationsEmailContract,
      );
    }

    function emailUploadClient() {
      return setupApp({
        context,
        routes: integrationsEmailUploadCompleteRoutes,
      })(integrationsEmailUploadContract);
    }

    async function getLinkStatus(userId: string, orgId: string) {
      signIn(userId, orgId);
      return (
        await accept(
          emailClient().getLinkStatus({ headers: AUTH_HEADERS }),
          [200],
        )
      ).body;
    }

    async function createLinkCode(userId: string, orgId: string) {
      signIn(userId, orgId);
      return (
        await accept(
          emailClient().createLinkCode({ headers: AUTH_HEADERS }),
          [200],
        )
      ).body;
    }

    async function unlinkEmail(
      userId: string,
      orgId: string,
      emailAddress: string,
    ) {
      signIn(userId, orgId);
      return await accept(
        emailClient().unlink({
          headers: AUTH_HEADERS,
          body: { emailAddress },
        }),
        [204],
      );
    }

    async function bindCodeAddress(
      admin: { readonly userId: string; readonly orgId: string },
      externalEmail: string,
    ): Promise<void> {
      const { code } = await createLinkCode(admin.userId, admin.orgId);
      await deliverInboundEmail({
        from: externalEmail,
        subject: "Connect external address",
        text: code,
      });
    }

    async function listThreadIds(
      userId: string,
      orgId: string,
    ): Promise<readonly string[]> {
      signIn(userId, orgId);
      const response = await accept(
        setupApp({ context, routes: chatThreadRoutes })(
          chatThreadsContract,
        ).events({
          headers: AUTH_HEADERS,
          query: {},
        }),
        [200],
      );
      return [
        ...new Set(
          response.body.events.flatMap((event) => {
            return event.kind === "created" ? [event.chatThreadId] : [];
          }),
        ),
      ];
    }

    async function preparePrivateUpload(
      okouToken: string,
      options: {
        readonly filename?: string;
        readonly contentType?: string;
        readonly declaredSize?: number;
        readonly actualSize?: number;
      } = {},
    ): Promise<string> {
      const headers = { authorization: `Bearer ${okouToken}` };
      const filename = options.filename ?? "report.txt";
      const contentType = options.contentType ?? "text/plain";
      const declaredSize = options.declaredSize ?? 1024;
      const prepared = await accept(
        setupApp({ context, routes: uploadsPrepareRoutes })(
          uploadsContract,
        ).prepare({
          headers,
          body: {
            filename,
            contentType,
            size: declaredSize,
            requirePrivateArtifact: true,
          },
        }),
        [200],
      );
      headSizeOverrides.set(
        prepared.body.id,
        options.actualSize ?? declaredSize,
      );
      await accept(
        setupApp({ context, routes: uploadsCompleteRoutes })(
          uploadsContract,
        ).complete({
          headers,
          body: { id: prepared.body.id, contentType },
        }),
        [200],
      );
      return prepared.body.id;
    }

    async function connectGmailMailbox(
      user: { readonly userId: string; readonly orgId: string },
      mailboxEmail: string,
      options: {
        readonly subject?: string;
        readonly accessToken?: string;
      } = {},
    ): Promise<{
      readonly connectionId: string;
      readonly accessToken: string;
    }> {
      const subject = options.subject ?? `sub-${randomUUID()}`;
      const accessToken = options.accessToken ?? `gmail-access-${subject}`;
      mockGmailConnectorOAuth({
        subject,
        email: mailboxEmail,
        accessToken,
      });
      const connectorApi = createConnectorBddApi(context);
      const actor = actorFor(user.userId, user.orgId, mailboxEmail);
      const started = await connectorApi.startOauth(actor, "gmail", "oauth");
      const state = new URL(started.authorizationUrl).searchParams.get("state");
      if (!state) {
        throw new Error("Missing OAuth state in Gmail authorization URL");
      }
      const callback = await connectorApi.completeOauthCallbackResult("gmail", {
        code: "authorized",
        state,
      });
      expect(callback.body.status).toBe("success");
      signIn(user.userId, user.orgId);
      const accounts = setupApp({ context, routes: connectorAccountRoutes })(
        connectorAccountsContract,
      );
      const completed = await accept(
        accounts.oauthCompletion({
          headers: AUTH_HEADERS,
          params: { attemptId: started.oauthAttemptId },
          query: { kind: "builtin", connectorSlug: "gmail" },
        }),
        [200],
      );
      syncClerkDirectory();
      return { connectionId: completed.body.connectionId, accessToken };
    }

    async function connectOutlookMailbox(
      user: {
        readonly userId: string;
        readonly orgId: string;
        readonly actor: ApiTestUser;
      },
      mailboxEmail: string | null,
      options: {
        readonly subject?: string;
        readonly accessToken?: string;
        readonly userPrincipalName?: string;
        readonly reconnectId?: string;
      } = {},
    ): Promise<{
      readonly connectionId: string;
      readonly accessToken: string;
    }> {
      mockEnv("MICROSOFT_OAUTH_CLIENT_ID", "outlook-test-client-id");
      mockEnv("MICROSOFT_OAUTH_CLIENT_SECRET", "outlook-test-client-secret");
      const subject = options.subject ?? `outlook-${randomUUID()}`;
      const accessToken = options.accessToken ?? `outlook-access-${subject}`;
      server.use(
        http.post(
          "https://login.microsoftonline.com/common/oauth2/v2.0/token",
          () => {
            return HttpResponse.json({
              access_token: accessToken,
              refresh_token: `outlook-refresh-${subject}`,
              expires_in: 3600,
              token_type: "Bearer",
              scope: "Mail.ReadWrite Mail.Send User.Read offline_access",
            });
          },
        ),
        http.get("https://graph.microsoft.com/v1.0/me", ({ request }) => {
          if (
            request.headers.get("authorization") !== `Bearer ${accessToken}`
          ) {
            return undefined;
          }
          return HttpResponse.json({
            id: subject,
            mail: mailboxEmail,
            userPrincipalName: options.userPrincipalName ?? mailboxEmail,
            displayName: "Outlook Sender",
          });
        }),
      );
      const connectorApi = createConnectorBddApi(context);
      const started = await connectorApi.startOauth(
        user.actor,
        "outlook-mail",
        "oauth",
        options.reconnectId
          ? { intent: "reconnect", connectionId: options.reconnectId }
          : undefined,
      );
      const state = new URL(started.authorizationUrl).searchParams.get("state");
      if (!state) {
        throw new Error("Missing OAuth state in Outlook authorization URL");
      }
      const callback = await connectorApi.completeOauthCallbackResult(
        "outlook-mail",
        {
          code: "authorized",
          state,
        },
      );
      expect(callback.body.status).toBe("success");
      signIn(user.userId, user.orgId);
      const accounts = setupApp({ context, routes: connectorAccountRoutes })(
        connectorAccountsContract,
      );
      const completed = await accept(
        accounts.oauthCompletion({
          headers: AUTH_HEADERS,
          params: { attemptId: started.oauthAttemptId },
          query: { kind: "builtin", connectorSlug: "outlook-mail" },
        }),
        [200],
      );
      syncClerkDirectory();
      return { connectionId: completed.body.connectionId, accessToken };
    }

    async function setAccountChatPolicy(
      user: { readonly userId: string; readonly orgId: string },
      connectionId: string,
      connectorSlug: "gmail" | "outlook-mail",
      policy: "allow-always" | "deny",
    ): Promise<void> {
      signIn(user.userId, user.orgId);
      await accept(
        setupApp({ context, routes: chatConnectorAccessRoutes })(
          chatConnectorAccessContract,
        ).updateAccountPolicy({
          headers: AUTH_HEADERS,
          params: { connectionId },
          body: {
            target: { kind: "builtin", connectorSlug },
            policy,
          },
        }),
        [200],
      );
    }

    async function applyMailboxPermissions(
      user: { readonly userId: string; readonly orgId: string },
      connectorSlug: "gmail" | "outlook-mail",
      grants: readonly {
        readonly permission: string;
        readonly action: "allow" | "deny";
      }[],
    ): Promise<void> {
      signIn(user.userId, user.orgId);
      await accept(
        setupApp({ context, routes: connectorPermissionsRoutes })(
          connectorPermissionsContract,
        ).apply({
          headers: AUTH_HEADERS,
          body: {
            target: { kind: "builtin", connectorSlug },
            mode: "replace",
            grants: grants.map((grant) => {
              return { ...grant };
            }),
          },
        }),
        [200],
      );
    }

    return {
      sentEmails,
      createdUsers,
      createdOrgs,
      directoryUsers,
      activeRuns,
      addDirectoryUser,
      syncClerkDirectory,
      enableSignupProvisioning,
      signIn,
      actorFor,
      deliverInboundWebhookEvent,
      deliverInboundEmail,
      configureRunner,
      provisionProAdmin,
      nextExecution,
      completeRun,
      emailClient,
      emailSessionClient,
      emailUploadClient,
      getLinkStatus,
      createLinkCode,
      unlinkEmail,
      bindCodeAddress,
      listThreadIds,
      preparePrivateUpload,
      connectGmailMailbox,
      connectOutlookMailbox,
      setAccountChatPolicy,
      applyMailboxPermissions,
    };
  }

  it.each([
    { mail: "mail@example.test", userPrincipalName: "mail@example.test" },
    { mail: "mail@example.test", userPrincipalName: "login@example.test" },
    { mail: null, userPrincipalName: "login@example.test" },
  ])(
    "keeps Outlook profile addresses out of sender choices for mail=$mail and UPN=$userPrincipalName",
    async ({ mail, userPrincipalName }) => {
      const harness = createEmailRunHarness();
      const admin = await harness.provisionProAdmin();
      await harness.connectOutlookMailbox(admin, mail, { userPrincipalName });

      const status = await harness.getLinkStatus(admin.userId, admin.orgId);
      expect(status.emails).toStrictEqual([admin.email]);
      expect(status.availableEmails).toStrictEqual([admin.email]);
      await accept(
        harness.emailClient().connectAddress({
          headers: AUTH_HEADERS,
          body: { emailAddress: mail ?? userPrincipalName },
        }),
        [403],
      );
      const refreshed = await harness.getLinkStatus(admin.userId, admin.orgId);
      expect(refreshed.emails).toStrictEqual([admin.email]);
    },
  );

  it("offers signup on first contact from an unlinked Outlook address", async () => {
    const harness = createEmailRunHarness();
    await harness.configureRunner();
    const admin = await harness.provisionProAdmin();
    const sender = createUniqueEmailSignupAddressFixture();
    await harness.connectOutlookMailbox(admin, sender);

    await harness.deliverInboundEmail({ from: sender });

    expect(harness.sentEmails.at(-1)?.to).toBe(sender);
    expect(harness.sentEmails.at(-1)?.text).toContain("CONFIRM");
    await expect(
      harness.listThreadIds(admin.userId, admin.orgId),
    ).resolves.toHaveLength(0);
    const status = await harness.getLinkStatus(admin.userId, admin.orgId);
    expect(status.emails).toStrictEqual([admin.email]);
  });

  it("keeps an existing sender active and respects unlink across Outlook reconnects", async () => {
    const harness = createEmailRunHarness();
    const runner = await harness.configureRunner();
    const admin = await harness.provisionProAdmin();
    const sender = `outlook-${randomUUID()}@external.test`;
    const subject = randomUUID();
    await harness.bindCodeAddress(admin, sender);
    const outlook = await harness.connectOutlookMailbox(admin, sender, {
      subject,
    });

    const active = await harness.getLinkStatus(admin.userId, admin.orgId);
    expect(active.emails).toContain(sender);
    expect(active.emailSources[sender]).toBe("outlook");
    await harness.deliverInboundEmail({ from: sender, text: "Find my notes" });
    const run = await harness.nextExecution(runner, admin.actor);
    expect(run.prompt).toContain("Find my notes");
    await harness.completeRun(run, "Found them");

    await harness.unlinkEmail(admin.userId, admin.orgId, sender);
    const reconnected = await harness.connectOutlookMailbox(admin, sender, {
      subject,
      reconnectId: outlook.connectionId,
    });
    expect(reconnected.connectionId).toBe(outlook.connectionId);
    await harness.deliverInboundEmail({
      from: sender,
      subject: "After unlink",
    });
    await expect(
      harness.listThreadIds(admin.userId, admin.orgId),
    ).resolves.toHaveLength(1);
    const status = await harness.getLinkStatus(admin.userId, admin.orgId);
    expect(status.emails).toStrictEqual([admin.email]);
    expect(status.emailSources).toStrictEqual({});
  });

  it("allows an Outlook address to be linked independently through Gmail", async () => {
    const harness = createEmailRunHarness();
    const admin = await harness.provisionProAdmin();
    const sender = `shared-${randomUUID()}@external.test`;
    await harness.connectOutlookMailbox(admin, sender);
    await harness.connectGmailMailbox(admin, sender);
    await harness.unlinkEmail(admin.userId, admin.orgId, sender);

    const status = await harness.getLinkStatus(admin.userId, admin.orgId);
    expect(status.availableEmails).toContain(sender);
    await accept(
      harness.emailClient().connectAddress({
        headers: AUTH_HEADERS,
        body: { emailAddress: sender },
      }),
      [200],
    );
    const linked = await harness.getLinkStatus(admin.userId, admin.orgId);
    expect(linked.emails).toContain(sender);
  });

  it("respects workspace ownership when Clerk verifies the Outlook address", async () => {
    const harness = createEmailRunHarness();
    const owner = await harness.provisionProAdmin();
    const other = await harness.provisionProAdmin();
    await harness.bindCodeAddress(owner, other.email);
    await harness.connectOutlookMailbox(other, other.email);

    const status = await harness.getLinkStatus(other.userId, other.orgId);
    expect(status.emails).toStrictEqual([]);
    expect(status.availableEmails).toStrictEqual([other.email]);
    const connect = () => {
      harness.signIn(other.userId, other.orgId);
      return harness.emailClient().connectAddress({
        headers: AUTH_HEADERS,
        body: { emailAddress: other.email },
      });
    };
    await accept(connect(), [409]);
    await harness.unlinkEmail(owner.userId, owner.orgId, other.email);
    await accept(connect(), [200]);
    const linked = await harness.getLinkStatus(other.userId, other.orgId);
    expect(linked.emails).toStrictEqual([other.email]);
  });

  it(
    "integrations-email-055 (1/2) logs out the sender and refuses replay and stale access after reconnection",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin(),
      ]);

      const originalEmailId = randomUUID();
      const originalMessageId = `<logout-orig-${randomUUID()}@sender.test>`;
      await harness.deliverInboundEmail({
        emailId: originalEmailId,
        messageId: originalMessageId,
        from: admin.email,
        subject: "Disconnect me",
        text: "Log out my email",
      });
      const firstRun = await harness.nextExecution(runnerGroup, admin.actor);
      const okouToken = okouTokenFromExecution(firstRun);

      const loggedOut = await accept(
        harness.emailSessionClient().logout({
          headers: { authorization: `Bearer ${okouToken}` },
        }),
        [200],
      );
      expect(loggedOut.body).toStrictEqual({ emailAddress: admin.email });
      expect(harness.sentEmails.at(-1)?.text).toContain(
        "disconnected from Okou Email",
      );
      expect(
        (await harness.getLinkStatus(admin.userId, admin.orgId)).emails,
      ).toStrictEqual([]);

      await harness.deliverInboundEmail({
        from: admin.email,
        subject: "While logged out",
        text: "Should be ignored",
      });
      await expect(
        harness.listThreadIds(admin.userId, admin.orgId),
      ).resolves.toHaveLength(1);
      expect(
        (await harness.getLinkStatus(admin.userId, admin.orgId)).emails,
      ).toStrictEqual([]);

      await accept(
        harness.emailSessionClient().getBinding({
          headers: { authorization: `Bearer ${okouToken}` },
        }),
        [403],
      );

      harness.signIn(admin.userId, admin.orgId);
      await accept(
        harness.emailClient().connectAddress({
          headers: AUTH_HEADERS,
          body: { emailAddress: admin.email },
        }),
        [200],
      );
      expect(
        (await harness.getLinkStatus(admin.userId, admin.orgId)).emails,
      ).toStrictEqual([admin.email]);

      await harness.deliverInboundEmail({
        emailId: originalEmailId,
        messageId: originalMessageId,
        from: admin.email,
        subject: "Disconnect me",
        text: "Log out my email",
      });
      await expect(
        harness.listThreadIds(admin.userId, admin.orgId),
      ).resolves.toHaveLength(1);

      await accept(
        harness.emailSessionClient().logout({
          headers: { authorization: `Bearer ${okouToken}` },
        }),
        [403],
      );
    },
  );

  it(
    "integrations-email-055 (2/2) starts a fresh chat after an explicitly reconnected login sender emails again",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [group, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin(),
      ]);
      harness.signIn(admin.userId, admin.orgId);
      const connect = () => {
        return accept(
          harness.emailClient().connectAddress({
            headers: AUTH_HEADERS,
            body: { emailAddress: admin.email },
          }),
          [200],
        );
      };
      await connect();
      await harness.unlinkEmail(admin.userId, admin.orgId, admin.email);
      await connect();
      const message = await harness.deliverInboundEmail({
        from: admin.email,
        subject: "Fresh after reconnect",
        text: "Start a new conversation",
      });
      const run = await harness.nextExecution(group, admin.actor);
      expect(run.prompt).toContain("Start a new conversation");
      expect(run.prompt).toContain(message.messageId);
      await expect(
        harness.listThreadIds(admin.userId, admin.orgId),
      ).resolves.toStrictEqual([threadIdFromExecution(run)]);
    },
  );

  it(
    "integrations-email-037 checks the stored object's actual size before attaching it",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin(),
      ]);

      await harness.deliverInboundEmail({
        from: admin.email,
        subject: "Oversized attachment",
        text: "Send oversized file",
      });
      const execution = await harness.nextExecution(runnerGroup, admin.actor);
      const okouToken = okouTokenFromExecution(execution);
      const uploadId = await harness.preparePrivateUpload(okouToken, {
        filename: "oversized.bin",
        contentType: "application/octet-stream",
        declaredSize: 1024,
        actualSize: MAX_EMAIL_ATTACHMENT_SIZE_BYTES + 1,
      });

      await accept(
        harness.emailUploadClient().complete({
          headers: { authorization: `Bearer ${okouToken}` },
          body: { uploadId, text: "Too large" },
        }),
        [400],
      );
      expect(harness.sentEmails).toHaveLength(0);
    },
  );

  it(
    "integrations-email-038 rejects Email attachment delivery after its mailbox disconnects",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin(),
      ]);
      const externalEmail = `code-attach-${randomUUID()}@external.test`;
      await harness.bindCodeAddress(admin, externalEmail);
      harness.sentEmails.length = 0;

      await harness.deliverInboundEmail({
        from: externalEmail,
        subject: "Attach before unlink",
        text: "Prepare my file",
      });
      const execution = await harness.nextExecution(runnerGroup, admin.actor);
      const okouToken = okouTokenFromExecution(execution);
      const uploadId = await harness.preparePrivateUpload(okouToken, {
        filename: "report.txt",
        contentType: "text/plain",
        declaredSize: 1024,
      });

      const unlinked = await harness.unlinkEmail(
        admin.userId,
        admin.orgId,
        externalEmail,
      );
      expect(unlinked.status).toBe(204);

      await accept(
        harness.emailUploadClient().complete({
          headers: { authorization: `Bearer ${okouToken}` },
          body: { uploadId, text: "After disconnect" },
        }),
        [403],
      );
      expect(harness.sentEmails).toHaveLength(0);
    },
  );

  it(
    "integrations-email-045 revokes pending reply delivery when its sender disconnects",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin(),
      ]);
      const externalEmail = `code-revoke-${randomUUID()}@external.test`;
      await harness.bindCodeAddress(admin, externalEmail);
      harness.sentEmails.length = 0;

      await harness.deliverInboundEmail({
        from: externalEmail,
        subject: "Long task",
        text: "Work on this request",
      });
      const execution = await harness.nextExecution(runnerGroup, admin.actor);

      const unlinked = await harness.unlinkEmail(
        admin.userId,
        admin.orgId,
        externalEmail,
      );
      expect(unlinked.status).toBe(204);

      await harness.completeRun(execution, "Reply after disconnect");
      expect(
        harness.sentEmails.some((item) => {
          return item.text.includes("Reply after disconnect");
        }),
      ).toBeFalsy();
    },
  );

  it(
    "integrations-email-052 reports the current run's code-verified sender, workspace and available workspaces",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const otherOrgId = `org_other_${randomUUID()}`;
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin({
          orgName: "Email workspace",
          extraOrgs: [{ id: otherOrgId, name: "Other workspace" }],
        }),
      ]);
      const codeAddress = `verified-${randomUUID()}@external.test`;
      await harness.bindCodeAddress(admin, codeAddress);

      await harness.deliverInboundEmail({
        from: codeAddress,
        subject: "Inspect session",
        text: "Check my workspace binding",
      });
      const execution = await harness.nextExecution(runnerGroup, admin.actor);
      const okouToken = okouTokenFromExecution(execution);
      const runContext = execution.platformEnvironment.OKOU_RUN_CONTEXT ?? "";

      const session = await accept(
        harness.emailSessionClient().getBinding({
          headers: { authorization: `Bearer ${okouToken}` },
        }),
        [200],
      );
      expect(session.body).toStrictEqual({
        emailAddress: codeAddress,
        workspace: { id: admin.orgId, name: "Email workspace" },
        workspaces: [
          { id: admin.orgId, name: "Email workspace" },
          { id: otherOrgId, name: "Other workspace" },
        ],
      });
      expect(runContext).toContain("okou email status --json");
      expect(runContext).toContain("okou email switch --workspace-id <id>");
      expect(runContext).toContain("okou email logout");
      expect(runContext).not.toContain("Connected mailbox for this Run");
      expect(runContext).not.toContain(
        "single exact match for the RFC Message-ID",
      );
    },
  );

  it(
    "integrations-email-054 preserves the binding when switching to a workspace outside the user's membership",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin({ orgName: "Current workspace" }),
      ]);

      await harness.deliverInboundEmail({
        from: admin.email,
        subject: "Unauthorized switch",
        text: "Try foreign workspace",
      });
      const execution = await harness.nextExecution(runnerGroup, admin.actor);
      const okouToken = okouTokenFromExecution(execution);

      await accept(
        harness.emailSessionClient().switchWorkspace({
          headers: { authorization: `Bearer ${okouToken}` },
          body: { workspaceId: `org_foreign_${randomUUID()}` },
        }),
        [403],
      );
      const session = await accept(
        harness.emailSessionClient().getBinding({
          headers: { authorization: `Bearer ${okouToken}` },
        }),
        [200],
      );
      expect(session.body.workspace).toStrictEqual({
        id: admin.orgId,
        name: "Current workspace",
      });
      expect(harness.sentEmails).toHaveLength(0);
    },
  );

  it(
    "integrations-email-057 keeps an OAuth mailbox logged out while its connector stays connected",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin(),
      ]);
      const oauthAddress = `oauth-logout-${randomUUID()}@external.test`;
      await harness.getLinkStatus(admin.userId, admin.orgId);
      await harness.bindCodeAddress(admin, oauthAddress);
      const gmail = await harness.connectGmailMailbox(admin, oauthAddress);

      await harness.deliverInboundEmail({
        from: oauthAddress,
        subject: "Logout OAuth sender",
        text: "Disconnect this mailbox from Okou Email",
      });
      const execution = await harness.nextExecution(runnerGroup, admin.actor);
      const okouToken = okouTokenFromExecution(execution);

      await accept(
        harness.emailSessionClient().logout({
          headers: { authorization: `Bearer ${okouToken}` },
        }),
        [200],
      );
      expect(
        (await harness.getLinkStatus(admin.userId, admin.orgId)).emails,
      ).toStrictEqual([admin.email]);

      await harness.deliverInboundEmail({
        from: oauthAddress,
        subject: "After OAuth logout",
        text: "Do not create another chat",
      });
      await expect(
        harness.listThreadIds(admin.userId, admin.orgId),
      ).resolves.toHaveLength(1);

      harness.signIn(admin.userId, admin.orgId);
      const connections = await accept(
        setupApp({ context, routes: connectorAccountRoutes })(
          connectorAccountsContract,
        ).connections({
          headers: AUTH_HEADERS,
          query: { kind: "builtin", connectorSlug: "gmail", limit: 50 },
        }),
        [200],
      );
      expect(
        connections.body.connections.some((connection) => {
          return (
            connection.id === gmail.connectionId &&
            connection.externalEmail === oauthAddress
          );
        }),
      ).toBeTruthy();
    },
  );

  it(
    "integrations-email-068 delivers private attachments to a code-verified address outside the login account",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin(),
      ]);
      const externalAddress = `code-deliver-${randomUUID()}@external.test`;
      await harness.bindCodeAddress(admin, externalAddress);
      harness.sentEmails.length = 0;

      await harness.deliverInboundEmail({
        from: externalAddress,
        subject: "Deliver external file",
        text: "Send my private file",
      });
      const execution = await harness.nextExecution(runnerGroup, admin.actor);
      const okouToken = okouTokenFromExecution(execution);
      expect(execution.platformEnvironment.OKOU_RUN_CONTEXT ?? "").toContain(
        `Verified sender: ${JSON.stringify(externalAddress)}`,
      );

      const uploadId = await harness.preparePrivateUpload(okouToken, {
        filename: "summary.txt",
        contentType: "text/plain",
        declaredSize: 1024,
      });
      const completed = await accept(
        harness.emailUploadClient().complete({
          headers: { authorization: `Bearer ${okouToken}` },
          body: { uploadId, text: "Your report" },
        }),
        [200],
      );

      expect(completed.body.emailAddress).toBe(externalAddress);
      const deliveredEmail = harness.sentEmails.find((item) => {
        return (
          item.to === externalAddress &&
          item.text.includes("Your report") &&
          item.attachments.length > 0
        );
      });
      expect(deliveredEmail).toBeTruthy();
    },
  );

  it(
    "integrations-email-069 routes first-contact email from an existing gmail account using its workspace switch",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin({ enableEmailSwitch: false }),
      ]);
      const externalGmail = `first-contact-${randomUUID()}@external.test`;
      await harness.connectGmailMailbox(admin, externalGmail);

      const emailId = randomUUID();
      const messageId = `<first-contact-${randomUUID()}@external.test>`;
      server.use(
        http.get(
          "https://gmail.googleapis.com/gmail/v1/users/me/messages",
          ({ request }) => {
            const query = new URL(request.url).searchParams.get("q") ?? "";
            return HttpResponse.json({
              messages: query.includes(messageId)
                ? [{ id: "gmail-first-contact" }]
                : [],
            });
          },
        ),
        http.get(
          "https://gmail.googleapis.com/gmail/v1/users/me/messages/gmail-first-contact",
          () => {
            return HttpResponse.json(
              buildGmailMessageFixture({
                id: "gmail-first-contact",
                threadId: "gmail-first-thread",
                internalDate: "1792065600000",
                messageId,
                subject: "First contact",
                from: externalGmail,
                body: "Use my connected workspace",
              }),
            );
          },
        ),
      );

      await harness.deliverInboundEmail({
        emailId,
        messageId,
        from: externalGmail,
        subject: "First contact",
        text: "Use my connected workspace",
      });
      await harness.deliverInboundEmail({
        emailId,
        messageId,
        from: externalGmail,
        subject: "First contact",
        text: "Use my connected workspace",
      });

      const execution = await harness.nextExecution(runnerGroup, admin.actor);
      const threadIds = await harness.listThreadIds(admin.userId, admin.orgId);
      expect(threadIds).toHaveLength(1);
      expect(execution.prompt).toContain("Use my connected workspace");
      expect(execution.platformEnvironment.OKOU_RUN_CONTEXT ?? "").toContain(
        `Verified sender: ${JSON.stringify(externalGmail)}`,
      );
      expect(threadIdFromExecution(execution)).toBe(threadIds[0]);
    },
  );

  async function startEmailRun(text: string) {
    const harness = createEmailRunHarness();
    const [runnerGroup, admin] = await Promise.all([
      harness.configureRunner(),
      harness.provisionProAdmin(),
    ]);
    const inbound = await harness.deliverInboundEmail({
      from: admin.email,
      text,
    });
    const execution = await harness.nextExecution(runnerGroup, admin.actor);
    return {
      harness,
      runnerGroup,
      admin,
      execution,
      inbound,
      threadId: threadIdFromExecution(execution),
      headers: { authorization: `Bearer ${okouTokenFromExecution(execution)}` },
    };
  }

  it(
    "integrations-email-033 delivers one private report for concurrent requests and checks sender and caption",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { harness, admin, inbound, execution, threadId, headers } =
        await startEmailRun("Please send the requested report");
      const uploadId = await harness.preparePrivateUpload(
        okouTokenFromExecution(execution),
        {
          filename: "report.txt",
          declaredSize: 2048,
        },
      );
      const client = harness.emailUploadClient();
      const body = { uploadId, text: "Your requested report" };
      harness.signIn(admin.userId, admin.orgId);
      await accept(client.complete({ headers: AUTH_HEADERS, body }), [403]);

      const complete = (text = body.text) => {
        return accept(
          client.complete({ headers, body: { uploadId, text } }),
          [200],
        );
      };
      const receipts = await Promise.all([complete(), complete()]);
      const delivered = await complete();
      expect(delivered.body).toMatchObject({
        uploadId,
        chatThreadId: threadId,
        emailAddress: admin.email,
        filename: "report.txt",
        size: 2048,
        delivery: { status: "accepted" },
      });
      expect(
        receipts.map(({ body: receipt }) => {
          return receipt.operationId;
        }),
      ).toStrictEqual([delivered.body.operationId, delivered.body.operationId]);
      await accept(
        client.complete({
          headers,
          body: { uploadId, text: "Different caption" },
        }),
        [409],
      );
      harness.signIn(admin.userId, admin.orgId);
      const resolved = await accept(
        setupApp({ context, routes: webFileUrlRoutes })(
          webFilesContract,
        ).fileUrl({
          headers: AUTH_HEADERS,
          query: { file_id: uploadId },
        }),
        [200],
      );
      expect(resolved.body.publicUrl).toBeNull();
      expect(execution.platformEnvironment.OKOU_CURRENT_INTEGRATION).toBe(
        "email",
      );
      expect(execution.prompt).toContain(inbound.messageId);
      const events = await readProjectedChatEvents(context, {
        threadId,
        headers,
      });
      expect(events).toContainEqual(
        expect.objectContaining({
          eventType: "input.prompt",
        }),
      );
      const files = harness.sentEmails.filter((email) => {
        return email.attachments.length > 0;
      });
      expect(files).toMatchObject([
        {
          to: admin.email,
          text: expect.stringContaining(body.text),
          headers: {
            "In-Reply-To": inbound.messageId,
            "Message-ID": `<${delivered.body.operationId}@okou.io>`,
          },
          attachments: [{ filename: "report.txt", contentType: "text/plain" }],
        },
      ]);
    },
  );

  it(
    "integrations-email-034 replays the same attachment receipt after a reply starts another Run",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { harness, runnerGroup, admin, execution, headers, threadId } =
        await startEmailRun("Please deliver this report");
      const uploadId = await harness.preparePrivateUpload(
        okouTokenFromExecution(execution),
      );
      const client = harness.emailUploadClient();
      const body = { uploadId, text: "File ready" };
      const first = await accept(client.complete({ headers, body }), [200]);
      await harness.completeRun(execution, "The report is ready.");
      const delivery = harness.sentEmails.find((email) => {
        return email.attachments.length > 0;
      });
      const reference = delivery?.headers["Message-ID"];
      if (!reference) {
        throw new Error("Expected a replyable file delivery");
      }

      const followup = await harness.deliverInboundEmail({
        from: admin.email,
        headers: { "In-Reply-To": reference },
        text: "Please review that report again",
      });
      const next = await harness.nextExecution(runnerGroup, admin.actor);
      const replay = await accept(
        client.complete({
          headers: { authorization: `Bearer ${okouTokenFromExecution(next)}` },
          body,
        }),
        [200],
      );
      expect(next.runId).not.toBe(execution.runId);
      expect(threadIdFromExecution(next)).toBe(threadId);
      expect(next.prompt).toContain(followup.messageId);
      expect(replay.body).toMatchObject({
        operationId: first.body.operationId,
        chatThreadId: threadId,
        delivery: { status: "accepted" },
      });
      expect(
        harness.sentEmails.filter((email) => {
          return email.attachments.length > 0;
        }),
      ).toHaveLength(1);
    },
  );

  it(
    "integrations-email-035 refuses an attachment that belongs to another workspace member",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { harness, headers } = await startEmailRun("Please send my report");
      const outsider = {
        userId: `user_${randomUUID()}`,
        orgId: `org_${randomUUID()}`,
      };
      harness.signIn(outsider.userId, outsider.orgId);
      const prepared = await accept(
        setupApp({ context, routes: uploadsPrepareRoutes })(
          uploadsContract,
        ).prepare({
          headers: AUTH_HEADERS,
          body: {
            filename: "other-report.txt",
            contentType: "text/plain",
            size: 1024,
            requirePrivateArtifact: true,
          },
        }),
        [200],
      );
      await accept(
        setupApp({ context, routes: uploadsCompleteRoutes })(
          uploadsContract,
        ).complete({
          headers: AUTH_HEADERS,
          body: { id: prepared.body.id, contentType: "text/plain" },
        }),
        [200],
      );

      await accept(
        harness.emailUploadClient().complete({
          headers,
          body: { uploadId: prepared.body.id, text: "Private report" },
        }),
        [404],
      );
      expect(harness.sentEmails).toHaveLength(0);
    },
  );

  it(
    "integrations-email-046 keeps copied reply references out of the original sender's chat",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { harness, admin, inbound, threadId, runnerGroup } =
        await startEmailRun("My private request");
      const peer = await harness.provisionProAdmin();
      await harness.deliverInboundEmail({
        from: peer.email,
        headers: { "In-Reply-To": inbound.messageId },
        text: "Separate request",
      });
      const peerRun = await harness.nextExecution(runnerGroup, peer.actor);
      expect(threadIdFromExecution(peerRun)).not.toBe(threadId);
      await expect(
        harness.listThreadIds(admin.userId, admin.orgId),
      ).resolves.toStrictEqual([threadId]);
      await expect(
        harness.listThreadIds(peer.userId, peer.orgId),
      ).resolves.toStrictEqual([threadIdFromExecution(peerRun)]);
      const response = await setupApp({ context, routes: chatThreadRoutes })(
        chatThreadEventsContract,
      ).rows({
        headers: AUTH_HEADERS,
        params: { threadId },
        query: { sinceSeqId: 0, limit: 20 },
      });
      expect(response.status).toBe(404);
    },
  );

  it(
    "integrations-email-050 maps provider-rewritten replies and deduplicates inbound retry independently of subject",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { harness, admin, inbound, execution, threadId, runnerGroup } =
        await startEmailRun("First independent request");
      await harness.deliverInboundEmail({
        ...inbound,
        from: admin.email,
        text: "First independent request",
      });
      await harness.deliverInboundEmail({
        messageId: inbound.messageId,
        from: admin.email,
        text: "First independent request",
      });
      await expect(
        harness.listThreadIds(admin.userId, admin.orgId),
      ).resolves.toStrictEqual([threadId]);
      expect(
        (await harness.getLinkStatus(admin.userId, admin.orgId)).emails,
      ).toStrictEqual([admin.email]);
      await harness.completeRun(execution, "Here is the comparison");
      const reply = harness.sentEmails.find((email) => {
        return email.text.includes("Here is the comparison");
      });
      const outbox = reply?.tags.find((tag) => {
        return tag.name === "okou_email_message";
      })?.value;
      if (!outbox) {
        throw new Error("Expected a tagged provider reply");
      }
      expect(reply).toMatchObject({
        to: admin.email,
        headers: { "In-Reply-To": inbound.messageId },
      });
      const rewritten = `<rewritten-${randomUUID()}@provider.test>`;
      const webhook = await harness.deliverInboundWebhookEvent({
        type: "email.sent",
        data: { message_id: rewritten, tags: { okou_email_message: outbox } },
      });
      expect(webhook.status).toBe(200);
      await harness.deliverInboundEmail({
        from: admin.email,
        subject: "Hello Okou",
        headers: { "In-Reply-To": rewritten },
        text: "A follow-up",
      });
      const resumed = await harness.nextExecution(runnerGroup, admin.actor);
      expect(threadIdFromExecution(resumed)).toBe(threadId);
      await harness.completeRun(resumed, "Follow-up complete");
      await harness.deliverInboundEmail({
        from: admin.email,
        subject: "Hello Okou",
        text: "Second independent request",
      });
      const next = await harness.nextExecution(runnerGroup, admin.actor);
      expect(threadIdFromExecution(next)).not.toBe(threadId);
      await expect(
        harness.listThreadIds(admin.userId, admin.orgId),
      ).resolves.toHaveLength(2);
    },
  );

  it(
    "integrations-email-053 switches the mailbox and routes replies to a fresh target-workspace chat",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const targetId = `org_email_switch_${randomUUID()}`;
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin({
          extraOrgs: [{ id: targetId, name: "Target workspace" }],
        }),
      ]);
      const target = harness.actorFor(admin.userId, targetId, admin.email);
      await runsApi.grantProEntitlement(target);
      harness.syncClerkDirectory();
      harness.signIn(admin.userId, admin.orgId);
      await accept(
        harness.emailClient().connectAddress({
          headers: AUTH_HEADERS,
          body: { emailAddress: admin.email },
        }),
        [200],
      );
      const inbound = await harness.deliverInboundEmail({
        from: admin.email,
        text: "First workspace request",
      });
      const initial = await harness.nextExecution(runnerGroup, admin.actor);
      const headers = {
        authorization: `Bearer ${okouTokenFromExecution(initial)}`,
      };
      const switched = await accept(
        harness.emailSessionClient().switchWorkspace({
          headers,
          body: { workspaceId: targetId },
        }),
        [200],
      );
      expect(switched.body).toStrictEqual({
        emailAddress: admin.email,
        workspace: { id: targetId, name: "Target workspace" },
      });
      expect(harness.sentEmails.at(-1)?.text).toContain(
        'connected to workspace "Target workspace"',
      );
      await accept(harness.emailSessionClient().logout({ headers }), [403]);
      expect(
        (await harness.getLinkStatus(admin.userId, admin.orgId)).emails,
      ).toStrictEqual([]);
      expect(
        (await harness.getLinkStatus(admin.userId, targetId)).emails,
      ).toStrictEqual([admin.email]);
      const targetThreads = await harness.listThreadIds(admin.userId, targetId);
      await harness.deliverInboundEmail({
        ...inbound,
        from: admin.email,
        text: "First workspace request",
      });
      await expect(
        harness.listThreadIds(admin.userId, targetId),
      ).resolves.toStrictEqual(targetThreads);
      await harness.deliverInboundEmail({
        from: admin.email,
        headers: { "In-Reply-To": inbound.messageId },
        text: "Continue in the new workspace",
      });
      const next = await harness.nextExecution(runnerGroup, target);
      expect(next.prompt).toContain("Continue in the new workspace");
      expect(threadIdFromExecution(next)).not.toBe(
        threadIdFromExecution(initial),
      );
      await expect(
        harness.listThreadIds(admin.userId, targetId),
      ).resolves.toStrictEqual(
        expect.arrayContaining([...targetThreads, threadIdFromExecution(next)]),
      );
      await expect(
        harness.listThreadIds(admin.userId, admin.orgId),
      ).resolves.toStrictEqual([threadIdFromExecution(initial)]);
    },
  );

  async function startGmailConversation(allowHistory: boolean) {
    const harness = createEmailRunHarness();
    const [runnerGroup, admin] = await Promise.all([
      harness.configureRunner(),
      harness.provisionProAdmin(),
    ]);
    await harness.connectGmailMailbox(admin, admin.email);
    await harness.applyMailboxPermissions(admin, "gmail", [
      { permission: "messages.read", action: "allow" },
      { permission: "messages.detail", action: "allow" },
      { permission: "threads.read", action: allowHistory ? "allow" : "deny" },
    ]);
    server.use(
      http.get(
        "https://gmail.googleapis.com/gmail/v1/users/me/messages",
        () => {
          return HttpResponse.json({ messages: [] });
        },
      ),
    );
    const inbound = await harness.deliverInboundEmail({
      from: admin.email,
      text: "Please review the application",
    });
    const execution = await harness.nextExecution(runnerGroup, admin.actor);
    return { harness, admin, execution, inbound };
  }

  it(
    "integrations-email-021 retains the current Gmail message when history permission is denied",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { harness, admin, execution, inbound } =
        await startGmailConversation(false);
      const messageId = `<followup-${randomUUID()}@example.test>`;
      const historyReads: string[] = [];
      server.use(
        http.get(
          "https://gmail.googleapis.com/gmail/v1/users/me/messages",
          ({ request }) => {
            const query = new URL(request.url).searchParams.get("q");
            return HttpResponse.json({
              messages: query?.includes(messageId) ? [{ id: "reply" }] : [],
            });
          },
        ),
        http.get(
          "https://gmail.googleapis.com/gmail/v1/users/me/messages/reply",
          () => {
            return HttpResponse.json(
              buildGmailMessageFixture({
                id: "reply",
                threadId: "conversation",
                messageId,
                internalDate: "1792065600000",
                subject: "Follow-up",
                from: admin.email,
                body: "Exact message retained",
              }),
            );
          },
        ),
        http.get(
          "https://gmail.googleapis.com/gmail/v1/users/me/threads/conversation",
          ({ request }) => {
            historyReads.push(request.url);
            return HttpResponse.json({ id: "conversation", messages: [] });
          },
        ),
      );
      await harness.deliverInboundEmail({
        from: admin.email,
        messageId,
        headers: { "In-Reply-To": inbound.messageId },
        text: "Please follow up",
      });
      const { input } = await runsApi.nextSteerableInput(
        execution.sandboxToken,
        execution.runId,
      );
      if (!input) {
        throw new Error(
          "Expected the original Email Run to receive this reply",
        );
      }
      await runsApi.declareSteeredInput(
        execution.sandboxToken,
        execution.runId,
        input.eventId,
      );
      expect(input?.prompt).toContain("Exact message retained");
      expect(input?.prompt).toContain("Connected mailbox for this Run");
      expect(input?.prompt).toContain("HISTORY_STATUS: permission-required");
      expect(historyReads).toStrictEqual([]);
    },
  );

  it(
    "integrations-email-017 presents chronological Gmail history with quoted and duplicate content removed",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { harness, admin, execution, inbound } =
        await startGmailConversation(true);
      const messageId = `<history-${randomUUID()}@example.test>`;
      const makeMessage = (
        id: string,
        timestamp: number,
        body: string,
        labelIds: string[] = ["INBOX"],
        threadId = "history",
      ) => {
        return buildGmailMessageFixture({
          id,
          threadId,
          internalDate: String(1_792_065_600_000 + timestamp),
          body,
          messageId: id === "current" ? messageId : `<${id}@example.test>`,
          subject: "Application review",
          from:
            id === "older"
              ? "Application team <applications@example.com>"
              : "Marketplace reviewer <reviewer@example.com>",
          labelIds,
        });
      };
      const current = makeMessage(
        "current",
        30,
        "I can confirm the review.\n\n> Previously quoted contribution",
      );
      const newer = makeMessage("newer", 20, "Reviewer provided a decision");
      const messages = [
        newer,
        current,
        makeMessage("older", 0, "The application is complete"),
        makeMessage("quoted", 10, "Previously quoted contribution"),
        newer,
        current,
        makeMessage("draft", 27, "Unsent draft", ["DRAFT"]),
        makeMessage("later", 40, "Later reply"),
        makeMessage("other", 15, "Other conversation", ["INBOX"], "different"),
      ];
      server.use(
        http.get(
          "https://gmail.googleapis.com/gmail/v1/users/me/messages",
          () => {
            return HttpResponse.json({ messages: [{ id: "current" }] });
          },
        ),
        http.get(
          "https://gmail.googleapis.com/gmail/v1/users/me/messages/current",
          () => {
            return HttpResponse.json(current);
          },
        ),
        http.get(
          "https://gmail.googleapis.com/gmail/v1/users/me/threads/history",
          () => {
            return HttpResponse.json({ id: "history", messages });
          },
        ),
      );
      await harness.deliverInboundEmail({
        from: admin.email,
        messageId,
        headers: { "In-Reply-To": inbound.messageId },
        text: "I can confirm the review.\n\n> Previously quoted contribution",
      });
      const { input } = await runsApi.nextSteerableInput(
        execution.sandboxToken,
        execution.runId,
      );
      if (!input) {
        throw new Error(
          "Expected the original Email Run to receive this reply",
        );
      }
      await runsApi.declareSteeredInput(
        execution.sandboxToken,
        execution.runId,
        input.eventId,
      );
      const prompt = input?.prompt ?? "";
      expect(prompt).toContain("HISTORY_MESSAGE_COUNT: 3");
      expect(prompt).toContain("HISTORY_TRUNCATED: false");
      expect(prompt).toContain("BODY_ALREADY_INCLUDED: true");
      expect(prompt.indexOf("The application is complete")).toBeGreaterThan(-1);
      expect(prompt.indexOf("Reviewer provided a decision")).toBeGreaterThan(
        prompt.indexOf("The application is complete"),
      );
      expect(prompt.split("Previously quoted contribution")).toHaveLength(2);
      expect(prompt).not.toContain("Unsent draft");
      expect(prompt).not.toContain("Later reply");
      expect(prompt).not.toContain("Other conversation");
    },
  );

  it(
    "integrations-email-001 links the model failure to the original Email chat in the Web app",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { harness, admin, execution, threadId } =
        await startEmailRun("Requested report");
      const result = await webhooksApi.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode: 1,
          error: "Claude verification required",
          failureReason: "account_verification_required",
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      harness.activeRuns.delete(execution.runId);
      expect(result.body).toMatchObject({ success: true, status: "failed" });
      harness.signIn(admin.userId, admin.orgId);
      await expect(
        readProjectedChatEvents(context, {
          threadId,
          headers: AUTH_HEADERS,
        }),
      ).resolves.toContainEqual(
        expect.objectContaining({
          eventType: "run.failed",
          runId: execution.runId,
        }),
      );
      expect(harness.sentEmails.at(-1)).toMatchObject({
        to: admin.email,
        text: expect.stringContaining(
          `Switch this conversation's model in Okou: https://app.okou.ai/chats/${threadId}`,
        ),
      });
    },
  );

  it(
    "integrations-email-002 turns a signed signup confirmation into one account and one delivered reply",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      harness.enableSignupProvisioning();
      const runnerGroup = await harness.configureRunner();
      const sender = createUniqueEmailSignupAddressFixture();
      await harness.deliverInboundEmail({
        from: sender,
        text: "Please compare these options after signup",
      });
      const invitation = harness.sentEmails.at(-1);
      const replyTo = invitation?.replyTo;
      if (!replyTo) {
        throw new Error("Expected a signup consent reply address");
      }
      expect(invitation.text.split("\n")).toContain("CONFIRM");
      expect(invitation.text).toContain("terms");
      expect(harness.createdUsers).toHaveLength(0);

      const confirmation = {
        from: sender,
        to: [replyTo],
        subject: "Re: Signup",
        emailId: randomUUID(),
        messageId: `<confirm-${randomUUID()}@example.test>`,
        text: "cOnFiRm\n\n> CONFIRM",
        allowErrorStatus: true,
      };
      const pending = await harness.deliverInboundEmail(confirmation);
      expect(pending.status).toBe(500);
      const created = harness.directoryUsers.find((user) => {
        return user.email === sender;
      });
      const orgId = created?.orgs[0]?.id;
      if (!created || !orgId) {
        throw new Error("Expected consent to create a user and workspace");
      }
      const actor = harness.actorFor(created.id, orgId, sender);
      await deliverOrganizationCreated(context, actor);
      harness.syncClerkDirectory();
      const resumed = await harness.deliverInboundEmail(confirmation);
      expect(resumed.status).toBe(200);
      await harness.deliverInboundEmail(confirmation);
      await harness.deliverInboundEmail({
        from: sender,
        to: [replyTo],
        text: "CONFIRM",
      });
      const execution = await harness.nextExecution(runnerGroup, actor);
      expect(execution.prompt).toContain(
        "Please compare these options after signup",
      );
      expect(execution.prompt).not.toContain("CONFIRM");
      expect(harness.createdUsers).toHaveLength(1);
      expect(harness.createdOrgs).toHaveLength(1);
      const threadIds = await harness.listThreadIds(created.id, orgId);
      const matchingPrompts = (
        await Promise.all(
          threadIds.map((threadId) => {
            return readProjectedChatEvents(context, {
              threadId,
              headers: AUTH_HEADERS,
            });
          }),
        )
      )
        .flat()
        .filter((event) => {
          return (
            event.eventType === "input.prompt" &&
            event.userMessage.parts.some((part) => {
              return (
                part.type === "text" &&
                part.text.includes("Please compare these options after signup")
              );
            })
          );
        });
      const replacedIds = new Set(
        matchingPrompts.map((event) => {
          return event.revokesEventId;
        }),
      );
      expect(
        matchingPrompts.filter((event) => {
          return !replacedIds.has(event.id);
        }),
      ).toMatchObject([{ runId: execution.runId }]);
      expect(
        (await harness.getLinkStatus(created.id, orgId)).emails,
      ).toStrictEqual([sender]);
      await harness.completeRun(
        execution,
        "Your first email request is complete",
      );
      expect(harness.sentEmails.at(-1)).toMatchObject({
        to: sender,
        replyTo: EMAIL_CHANNEL_ADDRESS,
        text: expect.stringContaining("Your first email request is complete"),
      });
    },
  );

  it(
    "integrations-email-051 binds the verified workspace and resumes the original email once",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin({
          useRolloutAddress: true,
          extraOrgs: [
            { id: `org_other_${randomUUID()}`, name: "Other workspace" },
          ],
        }),
      ]);
      const outsider = {
        userId: `user_${randomUUID()}`,
        orgId: `org_${randomUUID()}`,
      };
      await harness.deliverInboundEmail({
        from: admin.email,
        text: "Please handle this after signup",
      });
      const invitation = harness.sentEmails.at(-1);
      expect(invitation?.to).toBe(admin.email);
      const marker = "[Connect email](";
      const linkText = invitation?.text.split(marker)[1]?.split(")")[0];
      if (!linkText) {
        throw new Error("Expected a workspace-selection link");
      }
      const url = new URL(linkText);
      expect(url.origin).toBe("https://app.okou.ai");
      expect(url.pathname).toBe("/settings/email");
      const body = {
        messageId: url.searchParams.get("message") ?? "",
        expires: Number(url.searchParams.get("expires")),
        signature: url.searchParams.get("signature") ?? "",
      };
      const client = harness.emailClient();
      harness.syncClerkDirectory();
      harness.addDirectoryUser({
        id: outsider.userId,
        email: `unrelated-${randomUUID()}@example.test`,
        orgs: [{ id: outsider.orgId, name: "Unrelated workspace" }],
      });
      harness.signIn(outsider.userId, outsider.orgId);
      await accept(client.connect({ headers: AUTH_HEADERS, body }), [403]);
      harness.signIn(admin.userId, admin.orgId);
      await accept(
        client.connect({
          headers: AUTH_HEADERS,
          body: { ...body, signature: "0".repeat(64) },
        }),
        [400],
      );
      for (const _attempt of [1, 2]) {
        await accept(client.connect({ headers: AUTH_HEADERS, body }), [200]);
      }
      const execution = await harness.nextExecution(runnerGroup, admin.actor);
      expect(execution.prompt).toContain("Please handle this after signup");
      await expect(
        harness.listThreadIds(admin.userId, admin.orgId),
      ).resolves.toStrictEqual([threadIdFromExecution(execution)]);
      expect(
        (await harness.getLinkStatus(admin.userId, admin.orgId)).emails,
      ).toStrictEqual([admin.email]);
      await harness.completeRun(execution, "Your original request is complete");
      expect(
        harness.sentEmails.filter((email) => {
          return (
            email.to === admin.email &&
            email.text.includes("Your original request is complete")
          );
        }),
      ).toHaveLength(1);
    },
  );

  it(
    "integrations-email-015 identifies the selected Gmail mailbox without reading provider history at launch",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin(),
      ]);
      const login = await harness.connectGmailMailbox(admin, admin.email);
      await harness.applyMailboxPermissions(admin, "gmail", [
        { permission: "messages.read", action: "allow" },
        { permission: "messages.detail", action: "allow" },
        { permission: "threads.read", action: "allow" },
      ]);
      let reads = 0;
      server.use(
        http.get(
          "https://gmail.googleapis.com/gmail/v1/users/me/messages",
          () => {
            reads++;
            return HttpResponse.error();
          },
        ),
      );
      const parent = `<previous-${randomUUID()}@example.test>`;
      const sent = await harness.deliverInboundEmail({
        from: admin.email,
        subject: "Fwd: Customer discussion",
        text: "Original message content",
        headers: { "In-Reply-To": parent, References: parent },
      });
      const execution = await harness.nextExecution(runnerGroup, admin.actor);
      expect(execution.prompt).toContain("Original message content");
      expect(execution.prompt).toContain(sent.messageId);
      expect(execution.prompt).toContain(parent);
      expect(execution.prompt).toContain("Fwd: Customer discussion");
      expect(reads).toBe(0);
      expect(execution.firewalls).toContainEqual(
        expect.objectContaining({
          name: "gmail",
          sourceId: login.connectionId,
        }),
      );
      const runContext = execution.platformEnvironment.OKOU_RUN_CONTEXT;
      expect(runContext).toContain(login.connectionId);
      expect(runContext).toContain("GMAIL_TOKEN");
      expect(runContext).not.toContain("OUTLOOK_MAIL_TOKEN");
      expect(runContext).toContain("single exact match for the RFC Message-ID");
      expect(runContext).toContain("rfc822msgid:");
    },
  );

  it(
    "routes Gmail history through MCP without a background REST read under remediation",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [runnerGroup, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin(),
      ]);
      const login = await harness.connectGmailMailbox(admin, admin.email);
      await harness.applyMailboxPermissions(admin, "gmail", [
        { permission: "messages.read", action: "allow" },
        { permission: "messages.detail", action: "allow" },
        { permission: "threads.read", action: "allow" },
      ]);
      await createConnectorBddApi(context).updateFeatureSwitches(admin.actor, {
        _googleOAuthRemediation: true,
      });
      let reads = 0;
      server.use(
        http.get(
          "https://gmail.googleapis.com/gmail/v1/users/me/messages",
          () => {
            reads++;
            return HttpResponse.error();
          },
        ),
      );
      const parent = `<previous-${randomUUID()}@example.test>`;
      const sent = await harness.deliverInboundEmail({
        from: admin.email,
        subject: "Fwd: Customer discussion",
        text: "Original message content",
        headers: { "In-Reply-To": parent, References: parent },
      });
      const execution = await harness.nextExecution(runnerGroup, admin.actor);
      expect(execution.prompt).toContain("Original message content");
      expect(execution.prompt).toContain(sent.messageId);
      expect(execution.prompt).toContain(parent);
      expect(execution.prompt).toContain("Fwd: Customer discussion");
      const runContext = execution.platformEnvironment.OKOU_RUN_CONTEXT;
      expect(runContext).toContain(login.connectionId);
      expect(runContext).not.toContain("GMAIL_TOKEN");
      expect(runContext).toContain("Gmail MCP");
      expect(runContext).toContain("search_threads");
      expect(runContext).not.toContain("OUTLOOK_MAIL_TOKEN");
      expect(execution.platformEnvironment.OKOU_WORKSPACE_MCP_ONLY).toBe("1");

      await harness.deliverInboundEmail({
        from: admin.email,
        headers: { "In-Reply-To": sent.messageId },
        text: "Check the earlier replies",
      });
      const { input } = await runsApi.nextSteerableInput(
        execution.sandboxToken,
        execution.runId,
      );
      expect(input?.prompt).toContain(login.connectionId);
      expect(input?.prompt).toContain("Gmail MCP");
      expect(reads).toBe(0);
    },
  );

  it(
    "uses the Chat's selected Gmail account alongside Outlook on the next Email launch",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [group, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin(),
      ]);
      const login = await harness.connectGmailMailbox(admin, admin.email);
      const other = await harness.connectGmailMailbox(
        admin,
        `work-${randomUUID()}@external.test`,
      );
      const outlook = await harness.connectOutlookMailbox(
        admin,
        `outlook-${randomUUID()}@external.test`,
      );
      const sent = await harness.deliverInboundEmail({
        from: admin.email,
        text: "Check the proposal",
      });
      const initial = await harness.nextExecution(group, admin.actor);
      expect(initial.platformEnvironment.OKOU_RUN_CONTEXT).toContain(
        login.connectionId,
      );
      expect(initial.platformEnvironment.OKOU_RUN_CONTEXT).not.toContain(
        other.connectionId,
      );
      await accept(
        setupApp({ context, routes: runConnectorAccountRoutes })(
          runConnectorAccountsContract,
        ).select({
          headers: {
            authorization: `Bearer ${okouTokenFromExecution(initial)}`,
          },
          body: {
            target: { kind: "builtin", connectorSlug: "gmail" },
            connectionId: other.connectionId,
          },
        }),
        [200],
      );
      await harness.completeRun(initial, "Checked the proposal");
      await harness.deliverInboundEmail({
        from: admin.email,
        headers: { "In-Reply-To": sent.messageId },
        text: "Check the revision",
      });
      const next = await harness.nextExecution(group, admin.actor);
      expect(threadIdFromExecution(next)).toBe(threadIdFromExecution(initial));
      const runContext = next.platformEnvironment.OKOU_RUN_CONTEXT;
      expect(runContext).not.toContain(login.connectionId);
      expect(runContext).toContain(other.connectionId);
      expect(runContext).toContain(outlook.connectionId);
      expect(next.secretConnectorMetadataMap?.GMAIL_TOKEN?.sourceId).toBe(
        other.connectionId,
      );
      expect(
        next.secretConnectorMetadataMap?.OUTLOOK_MAIL_TOKEN?.sourceId,
      ).toBe(outlook.connectionId);
    },
  );

  it(
    "integrations-email-016 keeps forwarded content and shows only the allowed Outlook mailbox",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const harness = createEmailRunHarness();
      const [group, admin] = await Promise.all([
        harness.configureRunner(),
        harness.provisionProAdmin(),
      ]);
      const mailboxEmail = `outlook-${randomUUID()}@external.test`;
      const account = await harness.connectOutlookMailbox(admin, mailboxEmail);
      await accept(
        setupApp({ context, routes: connectorAccountRoutes })(
          connectorAccountsContract,
        ).rename({
          headers: AUTH_HEADERS,
          params: { connectionId: account.connectionId },
          body: {
            target: { kind: "builtin", connectorSlug: "outlook-mail" },
            displayName: "Work Outlook",
          },
        }),
        [200],
      );
      const denied = await harness.connectGmailMailbox(admin, admin.email);
      await harness.setAccountChatPolicy(
        admin,
        denied.connectionId,
        "gmail",
        "deny",
      );
      let reads = 0;
      server.use(
        http.get("https://graph.microsoft.com/v1.0/me/messages", () => {
          reads++;
          return HttpResponse.error();
        }),
      );
      const parent = `<outlook-parent-${randomUUID()}@example.test>`;
      const sent = await harness.deliverInboundEmail({
        from: admin.email,
        subject: "Fwd: Customer discussion",
        text: "Original message content from Outlook",
        headers: { "In-Reply-To": parent, References: parent },
      });
      const run = await harness.nextExecution(group, admin.actor);
      expect(run.prompt).toContain("Original message content from Outlook");
      expect(run.prompt).toContain(sent.messageId);
      expect(run.prompt).toContain(parent);
      expect(reads).toBe(0);
      expect(run.secretConnectorMetadataMap?.OUTLOOK_MAIL_TOKEN?.sourceId).toBe(
        account.connectionId,
      );
      const runContext = run.platformEnvironment.OKOU_RUN_CONTEXT;
      expect(runContext).toContain(`Verified sender: "${admin.email}"`);
      expect(runContext).toContain(
        `Connected mailbox for this Run: ${JSON.stringify({
          connectorSlug: "outlook-mail",
          connectionId: account.connectionId,
          emailAddress: mailboxEmail,
          displayName: "Work Outlook",
        })}`,
      );
      expect(runContext).not.toContain(denied.connectionId);
      expect(runContext).not.toContain("GMAIL_TOKEN");
      expect(runContext).toContain("OUTLOOK_MAIL_TOKEN");
      expect(runContext).toContain("X-Okou-Connector-Intent: outlook-mail");
      expect(runContext).toContain('Prefer: IdType="ImmutableId"');
      expect(runContext).toContain("internetMessageId");
      expect(runContext).toContain("conversationId");
    },
  );
});
