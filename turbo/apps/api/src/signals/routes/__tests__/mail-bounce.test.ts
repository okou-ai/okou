import { randomUUID } from "node:crypto";
import { cronCheckMailBouncesContract } from "@okouai/api-contracts/contracts/cron";
import { mailDraftChangedEvent } from "@okouai/api-contracts/contracts/realtime";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { cronCheckMailBouncesRoutes } from "../cron-check-mail-bounces";
import { createGmailDraftFixture } from "./helpers/gmail-draft-fixture";
import {
  CRON_HEADERS,
  REPORT_TYPE,
  bounceCheck,
  checked,
  deliveryStatus,
  gmailBounceThread,
} from "./helpers/mail-bounce";
import { countPublishedTo } from "./helpers/realtime-publications";

describe("mail bounce checks", () => {
  const context = testContext();
  const {
    bdd,
    connectors,
    chats,
    mail,
    GMAIL,
    as,
    base64Url,
    mockGmail,
    gmailJson,
    connectGmail,
    gmailMember,
    linked,
    draftOf,
    listThread,
    send,
  } = createGmailDraftFixture(context);

  const MINUTE = 60_000;
  const HOUR = 60 * MINUTE;

  // These schedules finish before the live-clock sends in the other mail suites.
  // The cron claims every due draft before checking its owner, so each case
  // must also reach a terminal check regardless of the order it runs in.
  const cron = setupApp({ context, routes: cronCheckMailBouncesRoutes })(
    cronCheckMailBouncesContract,
  );
  function checkBounces() {
    return bounceCheck(cron.check({ headers: CRON_HEADERS }));
  }

  function mockSentDraft(token: string) {
    const id = randomUUID();
    const draftId = `draft-${id}`;
    const threadId = `thread-${id}`;
    const messageId = `sent-${id}`;
    const sentId = `<${messageId}@mail.gmail.com>`;
    mockGmail(token, { [draftId]: gmailJson(draftId) }, () => {
      return HttpResponse.json({ id: messageId, threadId });
    });
    const reads: string[] = [];
    function get(path: string, respond: () => Response) {
      return http.get(`${GMAIL}/${path}`, ({ request }) => {
        if (request.headers.get("authorization") !== `Bearer ${token}`) {
          return undefined;
        }
        reads.push(path);
        return respond();
      });
    }
    const threadPath = `threads/${threadId}`;
    return {
      draftId,
      threadId,
      messageId,
      sentId,
      threadPath,
      takeReads() {
        // Compare each tick's requests with multiplicity, independent of fetch order.
        return reads.splice(0).sort();
      },
      get,
      ...gmailBounceThread(threadId),
    };
  }

  it.each(["flat", "nested"] as const)(
    "mail-084 records bounced recipients from the sent thread on schedule and stops after 24 hours (%s DSN)",
    async (format) => {
      const start = Date.parse("2026-12-09T08:00:00.000Z");
      mockNow(start);
      const actor = bdd.user();
      // Later checks run after the first access token expires.
      const gmail = await connectGmail(actor, {
        grantedScope: "https://www.googleapis.com/auth/gmail.modify",
      });
      const thread = await chats.createThread(actor, { model: null });
      const {
        draftId,
        threadId,
        messageId,
        sentId,
        threadPath,
        takeReads,
        get,
        threadMessage,
        bounceReport,
      } = mockSentDraft(gmail.token);
      const { mailDraftId } = await linked(actor, thread.id, draftId);
      const batch = await accept(
        mail.createBatch({
          headers: as(actor),
          body: {
            threadId: thread.id,
            mailDraftIds: [mailDraftId],
            title: "Pilot",
          },
        }),
        [200],
      );
      expect((await send(actor, mailDraftId)).status).toBe(200);

      const oldId = `old-${messageId}`;
      const firstId = `first-${messageId}`;
      const laterId = `later-${messageId}`;
      const sent = threadMessage(messageId, ["SENT"], start, {
        "Content-Type": "text/plain",
        To: "Ada <ada@example.com>, bob@example.com",
        Cc: "cy@example.com",
        "Message-ID": sentId,
      });
      // An older bounce in the same conversation belongs to an earlier email.
      const earlier = threadMessage(oldId, ["INBOX"], start - 10 * MINUTE, {
        "Content-Type": REPORT_TYPE,
        "In-Reply-To": "<earlier@mail.gmail.com>",
        References: "<earlier@mail.gmail.com>",
      });
      const reply = threadMessage("reply", ["INBOX"], start + 3000, {
        "Content-Type": "text/plain",
      });
      const firstReport = threadMessage(firstId, ["INBOX"], start + 5000, {
        "Content-Type": REPORT_TYPE,
        "In-Reply-To": sentId,
        References: sentId,
      });
      const laterReport = threadMessage(
        laterId,
        ["INBOX"],
        start + 30 * MINUTE,
        {
          "Content-Type": REPORT_TYPE,
          "In-Reply-To": sentId,
          References: sentId,
        },
      );
      let threadMessages = [sent, earlier, reply, firstReport];
      const failedStatus = deliveryStatus(
        [
          "Final-Recipient: rfc822; ada@example.com",
          "Action: failed",
          "Status: 5.1.1",
          "Diagnostic-Code: smtp; The email account that you tried to reach",
          "  does not exist.",
        ],
        [
          "Final-Recipient: rfc822; bob@example.com",
          "Action: delayed",
          "Status: 4.4.1",
        ],
        [
          "Final-Recipient: rfc822; stranger@example.com",
          "Action: failed",
          "Status: 5.1.1",
        ],
      );
      const fullStatus = deliveryStatus([
        "Final-Recipient: rfc822; BOB@example.com",
        "Action: failed",
        "Status: 5.0.0",
        "Diagnostic-Code: smtp; 552-5.2.2 The recipient's inbox is out of storage space.",
      ]);
      server.use(
        get(threadPath, () => {
          return HttpResponse.json({
            id: threadId,
            messages: threadMessages,
          });
        }),
        get(`messages/${oldId}`, () => {
          return HttpResponse.json(
            bounceReport(oldId, {
              data: base64Url(
                deliveryStatus([
                  "Final-Recipient: rfc822; cy@example.com",
                  "Action: failed",
                  "Status: 5.1.1",
                ]),
              ),
            }),
          );
        }),
        get(`messages/${firstId}`, () => {
          return HttpResponse.json(
            bounceReport(firstId, { data: base64Url(failedStatus) }, format),
          );
        }),
        get(`messages/${laterId}`, () => {
          return HttpResponse.json(
            bounceReport(laterId, { attachmentId: "status-part" }, format),
          );
        }),
        get(`messages/${laterId}/attachments/status-part`, () => {
          return HttpResponse.json({
            size: fullStatus.length,
            data: base64Url(fullStatus),
          });
        }),
      );
      const channel = `user-org:${actor.userId}:${actor.orgId}`;
      const changes = () => {
        return countPublishedTo(context.mocks, {
          channel,
          topic: mailDraftChangedEvent(mailDraftId),
        });
      };
      const publishedBeforeBounce = changes();

      const firstReads = [
        threadPath,
        `messages/${oldId}`,
        `messages/${firstId}`,
      ].sort();
      const laterReads = [
        ...firstReads,
        `messages/${laterId}`,
        `messages/${laterId}/attachments/status-part`,
      ].sort();
      mockNow(start + 30_000);
      await expect(checkBounces()).resolves.toStrictEqual(checked({}));
      expect(takeReads()).toStrictEqual([]);

      mockNow(start + MINUTE + 1000);
      await expect(checkBounces()).resolves.toStrictEqual(
        checked({ due: 1, bounced: 1 }),
      );
      expect(takeReads()).toStrictEqual(firstReads);
      const ada = {
        recipient: "ada@example.com",
        reason: "address_not_found",
        bouncedAt: new Date(start + 5000).toISOString(),
      };
      await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
        status: "sent",
        bounces: [ada],
      });
      expect(changes()).toBe(publishedBeforeBounce + 1);
      const read = await accept(
        mail.getBatch({
          headers: as(actor),
          params: { batchId: batch.body.batchId },
        }),
        [200],
      );
      expect(read.body.drafts).toStrictEqual([
        { mailDraftId, provider: "gmail", status: "sent", bounced: true },
      ]);
      const listed = await listThread(actor, thread.id);
      expect(listed.status).toBe(200);
      expect(listed.body).toMatchObject({
        mails: [{ mailDraftId, status: "sent", bounced: true }],
      });

      // The next check waits for its scheduled time and adds nothing new.
      await expect(checkBounces()).resolves.toStrictEqual(checked({}));
      expect(takeReads()).toStrictEqual([]);
      mockNow(start + 10 * MINUTE + 1000);
      await expect(checkBounces()).resolves.toStrictEqual(
        checked({ due: 1, checked: 1 }),
      );
      expect(changes()).toBe(publishedBeforeBounce + 1);

      expect(takeReads()).toStrictEqual(firstReads);
      threadMessages = [...threadMessages, laterReport];
      mockNow(start + HOUR + 1000);
      await expect(checkBounces()).resolves.toStrictEqual(
        checked({ due: 1, bounced: 1 }),
      );
      await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
        bounces: [
          ada,
          {
            recipient: "bob@example.com",
            reason: "mailbox_full",
            bouncedAt: new Date(start + 30 * MINUTE).toISOString(),
          },
        ],
      });
      expect(changes()).toBe(publishedBeforeBounce + 2);

      expect(takeReads()).toStrictEqual(laterReads);
      for (const offset of [6 * HOUR, 24 * HOUR]) {
        mockNow(start + offset + 1000);
        await expect(checkBounces()).resolves.toStrictEqual(
          checked({ due: 1, checked: 1 }),
        );
        expect(takeReads()).toStrictEqual(laterReads);
      }
      mockNow(start + 72 * HOUR);
      await expect(checkBounces()).resolves.toStrictEqual(checked({}));
      expect(changes()).toBe(publishedBeforeBounce + 2);
      expect(takeReads()).toStrictEqual([]);
    },
  );

  it("mail-085 leaves emails unchecked while bounce status is off and stops when the sent thread is gone", async () => {
    const start = Date.parse("2026-12-09T09:00:00.000Z");
    mockNow(start);
    const { actor, gmail, thread } = await gmailMember();
    await connectors.updateFeatureSwitches(actor, {
      mailBounceStatus: false,
    });
    const disabled = mockSentDraft(gmail.token);
    server.use(
      disabled.get(disabled.threadPath, () => {
        return HttpResponse.json({ id: disabled.threadId, messages: [] });
      }),
    );
    const plain = await linked(actor, thread.id, disabled.draftId);
    expect((await send(actor, plain.mailDraftId)).status).toBe(200);
    // With the bounce switch opted out, the first check ends the schedule without reading Gmail.
    mockNow(start + 2 * MINUTE);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, skipped: 1 }),
    );

    expect(disabled.takeReads()).toStrictEqual([]);
    const staff = bdd.user({ orgId: createUniqueStaffOrgIdFixture() });
    const staffGmail = await connectGmail(staff);
    const staffThread = await chats.createThread(staff, { model: null });
    const missing = mockSentDraft(staffGmail.token);
    server.use(
      missing.get(missing.threadPath, () => {
        return HttpResponse.json({ error: { code: 404 } }, { status: 404 });
      }),
    );
    const gone = await linked(staff, staffThread.id, missing.draftId);
    expect((await send(staff, gone.mailDraftId)).status).toBe(200);
    mockNow(start + 3 * MINUTE + 1000);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, skipped: 1 }),
    );
    expect(missing.takeReads()).toStrictEqual([missing.threadPath]);
    mockNow(start + 2 * HOUR);
    await expect(checkBounces()).resolves.toStrictEqual(checked({}));
    expect(disabled.takeReads()).toStrictEqual([]);
    expect(missing.takeReads()).toStrictEqual([]);
    await expect(draftOf(staff, gone.mailDraftId)).resolves.not.toHaveProperty(
      "bounces",
    );
    await expect(draftOf(actor, plain.mailDraftId)).resolves.not.toHaveProperty(
      "bounces",
    );
  });

  it("mail-087 stops checking once every recipient has bounced", async () => {
    const start = Date.parse("2026-12-09T11:00:00.000Z");
    mockNow(start);
    const actor = bdd.user({ orgId: createUniqueStaffOrgIdFixture() });
    const gmail = await connectGmail(actor);
    const thread = await chats.createThread(actor, { model: null });
    const {
      draftId,
      threadId,
      messageId,
      sentId,
      threadPath,
      takeReads,
      get,
      threadMessage,
      bounceReport,
    } = mockSentDraft(gmail.token);
    const { mailDraftId } = await linked(actor, thread.id, draftId);
    expect((await send(actor, mailDraftId)).status).toBe(200);
    const reportId = `dsn-${messageId}`;
    server.use(
      get(threadPath, () => {
        return HttpResponse.json({
          id: threadId,
          messages: [
            threadMessage(messageId, ["SENT"], start, {
              "Content-Type": "text/plain",
              To: "ada@example.com",
              Cc: "Bob <BOB@example.com>",
              "Message-ID": sentId,
            }),
            threadMessage(reportId, ["INBOX"], start + 5000, {
              "Content-Type": REPORT_TYPE,
              "In-Reply-To": sentId,
              References: sentId,
            }),
          ],
        });
      }),
      get(`messages/${reportId}`, () => {
        return HttpResponse.json(
          bounceReport(reportId, {
            data: base64Url(
              deliveryStatus(
                [
                  "Final-Recipient: rfc822; ada@example.com",
                  "Action: failed",
                  "Status: 5.1.1",
                ],
                [
                  "Final-Recipient: rfc822; bob@example.com",
                  "Action: failed",
                  "Status: 5.1.1",
                ],
              ),
            ),
          }),
        );
      }),
    );

    mockNow(start + MINUTE + 1000);
    await expect(checkBounces()).resolves.toStrictEqual(
      checked({ due: 1, bounced: 1 }),
    );
    await expect(draftOf(actor, mailDraftId)).resolves.toMatchObject({
      bounces: [
        { recipient: "ada@example.com", reason: "address_not_found" },
        { recipient: "BOB@example.com", reason: "address_not_found" },
      ],
    });

    expect(takeReads()).toStrictEqual([`messages/${reportId}`, threadPath]);
    // Nothing is left to find, so the later checks never run.
    for (const offset of [10 * MINUTE, HOUR, 6 * HOUR, 24 * HOUR]) {
      mockNow(start + offset + 1000);
      await expect(checkBounces()).resolves.toStrictEqual(checked({}));
    }
    expect(takeReads()).toStrictEqual([]);
  });
});
