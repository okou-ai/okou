import { campaignContract } from "@okouai/api-contracts/contracts/campaign";
import { chatThreadByIdContract } from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { campaignRoutes } from "../campaign";
import { chatThreadDeleteRoutes } from "../chat-threads-delete";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createGmailDraftFixture } from "./helpers/gmail-draft-fixture";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

const context = testContext();
const fixture = createGmailDraftFixture(context);
const runCredentials = createRunExecutionCredentials(context, {
  plan: "limited-free",
});
const campaignApi = setupApp({ context, routes: campaignRoutes })(
  campaignContract,
);
const threadsApi = setupApp({ context, routes: chatThreadDeleteRoutes })(
  chatThreadByIdContract,
);

function bearerHeaders(token: string) {
  return { authorization: `Bearer ${token}` };
}

async function enablePeopleCampaign(actor: {
  readonly userId: string;
  readonly orgId: string | null;
}) {
  if (!actor.orgId) {
    throw new Error("Expected actor to belong to an organization");
  }
  await updateFeatureSwitchesForUser(
    context,
    { userId: actor.userId, orgId: actor.orgId },
    { [FeatureSwitchKey.PeopleCampaign]: true },
  );
}

describe("campaign API routes", () => {
  it(
    "denies access when peopleCampaign switch is disabled",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.gmailMember();

      // Human session without the switch gets 403
      const sessionDenied = await accept(
        campaignApi.listCampaigns({
          headers: fixture.as(actor),
          query: {},
        }),
        [403],
      );
      expect(sessionDenied.body.error.code).toBe("FORBIDDEN");

      // Agent run token minted while disabled lacks campaign:read and gets 403
      const agentHeaders = bearerHeaders(await runCredentials.okouToken(actor));
      const agentDenied = await accept(
        campaignApi.listCampaigns({
          headers: agentHeaders,
          query: {},
        }),
        [403],
      );
      expect(agentDenied.status).toBe(403);
    },
  );

  it(
    "supports standalone people_forms with agent create/read and human-only confirm",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, thread } = await fixture.gmailMember();
      await enablePeopleCampaign(actor);
      const agentHeaders = bearerHeaders(await runCredentials.okouToken(actor));

      const created = await accept(
        campaignApi.createForm({
          headers: agentHeaders,
          body: {
            threadId: thread.id,
            title: "Clarify your target persona",
            confirmLabel: "Start finding people",
            fields: [
              {
                key: "role",
                label: "Role",
                type: "single_select",
                required: true,
                options: [
                  { value: "cto", label: "CTO" },
                  { value: "vp_eng", label: "VP Engineering" },
                ],
                defaultValue: "cto",
              },
              {
                key: "regions",
                label: "Regions",
                type: "multi_select",
                allowCustom: true,
                options: [
                  { value: "us", label: "US" },
                  { value: "eu", label: "EU" },
                ],
              },
              {
                key: "count",
                label: "Count",
                type: "number",
                defaultValue: 10,
              },
            ],
          },
        }),
        [200],
      );

      expect(created.body.form.isConfirmed).toBeFalsy();
      expect(created.body.formUrl).toContain(created.body.formId);

      // Agent tokens cannot confirm a human criteria form
      await accept(
        campaignApi.confirmForm({
          headers: agentHeaders,
          params: { formId: created.body.formId },
          body: { values: { role: "cto", count: 10 } },
        }),
        [403],
      );

      // Reject invalid single_select value before confirmation
      await accept(
        campaignApi.confirmForm({
          headers: fixture.as(actor),
          params: { formId: created.body.formId },
          body: { values: { role: "invalid_role", count: 10 } },
        }),
        [400],
      );

      // Human session confirms with a custom region allowed by allowCustom
      const confirmed = await accept(
        campaignApi.confirmForm({
          headers: fixture.as(actor),
          params: { formId: created.body.formId },
          body: {
            values: {
              role: "vp_eng",
              regions: ["us", "Singapore"],
              count: 15,
            },
          },
        }),
        [200],
      );

      expect(confirmed.body.form.isConfirmed).toBeTruthy();
      expect(confirmed.body.form.values).toStrictEqual({
        role: "vp_eng",
        regions: ["us", "Singapore"],
        count: 15,
      });

      // Double-confirm returns 409
      await accept(
        campaignApi.confirmForm({
          headers: fixture.as(actor),
          params: { formId: created.body.formId },
          body: { values: { role: "cto" } },
        }),
        [409],
      );

      // Agent can read back the confirmed form
      const fetched = await accept(
        campaignApi.getForm({
          headers: agentHeaders,
          params: { formId: created.body.formId },
        }),
        [200],
      );
      expect(fetched.body.form.isConfirmed).toBeTruthy();
    },
  );

  it(
    "manages campaign lifecycle, N:M threads, contact deduplication, default sender connector, and emails",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, gmail, thread: thread1 } = await fixture.gmailMember();
      await enablePeopleCampaign(actor);
      const thread2 = await fixture.chats.createThread(actor, { model: null });
      const agentHeaders = bearerHeaders(await runCredentials.okouToken(actor));

      // 1. Create target campaign in thread1 and promote sourcing -> draft
      const targetCreated = await accept(
        campaignApi.createCampaign({
          headers: agentHeaders,
          body: {
            title: "Series B Engineering Leaders",
            threadId: thread1.id,
            persona: [
              { key: "target", label: "Target", value: "VP Eng at Series B+" },
              { key: "offer", label: "Offer", value: "Design partner invite" },
            ],
          },
        }),
        [200],
      );
      expect(targetCreated.body.campaign.status).toBe("sourcing");

      // Direct jump sourcing -> running is rejected
      await accept(
        campaignApi.updateCampaign({
          headers: agentHeaders,
          params: { campaignId: targetCreated.body.campaignId },
          body: { status: "running" },
        }),
        [409],
      );

      const targetDraft = await accept(
        campaignApi.updateCampaign({
          headers: agentHeaders,
          params: { campaignId: targetCreated.body.campaignId },
          body: { status: "draft" },
        }),
        [200],
      );
      expect(targetDraft.body.campaign.status).toBe("draft");

      // Add initial contact to target campaign
      const addedTarget = await accept(
        campaignApi.addContacts({
          headers: agentHeaders,
          params: { campaignId: targetCreated.body.campaignId },
          body: {
            contacts: [
              {
                name: "Alex Rivera",
                email: "Alex@Acme.io",
                profile: [{ key: "role", label: "Role", value: "VP Eng" }],
              },
            ],
          },
        }),
        [200],
      );
      expect(addedTarget.body.addedCount).toBe(1);
      const alexContactId = addedTarget.body.contacts[0]!.id;

      // 2. Link a second chat thread (N:M) and add contacts with case-insensitive email deduplication
      await accept(
        campaignApi.linkCampaignThread({
          headers: agentHeaders,
          params: { campaignId: targetCreated.body.campaignId },
          body: { threadId: thread2.id },
        }),
        [200],
      );

      const addedBatch = await accept(
        campaignApi.addContacts({
          headers: agentHeaders,
          params: { campaignId: targetCreated.body.campaignId },
          body: {
            contacts: [
              { name: "Alex Dup", email: "alex@acme.io" },
              {
                name: "Sam Chen",
                email: "sam@beta.dev",
                profile: [{ key: "company", label: "Company", value: "Beta" }],
              },
            ],
          },
        }),
        [200],
      );
      expect(addedBatch.body.addedCount).toBe(1);
      expect(addedBatch.body.skippedDuplicateCount).toBe(1);
      expect(addedBatch.body.contacts).toHaveLength(2);

      const linkedCampaign = await accept(
        campaignApi.getCampaign({
          headers: agentHeaders,
          params: { campaignId: targetCreated.body.campaignId },
        }),
        [200],
      );
      expect(linkedCampaign.body.campaign.threadIds).toStrictEqual(
        expect.arrayContaining([thread1.id, thread2.id]),
      );

      // 3. Deleting thread1 never deletes the campaign
      await accept(
        threadsApi.delete({
          headers: fixture.as(actor),
          params: { id: thread1.id },
        }),
        [204],
      );

      const afterDeleteThread = await accept(
        campaignApi.getCampaign({
          headers: agentHeaders,
          params: { campaignId: targetCreated.body.campaignId },
        }),
        [200],
      );
      expect(afterDeleteThread.body.campaign.threadIds).toStrictEqual([
        thread2.id,
      ]);

      // 4. Default sender connector lookup + auto-bind in email strategy
      const senders = await accept(
        campaignApi.listSenderConnectors({ headers: agentHeaders }),
        [200],
      );
      expect(senders.body.defaultConnectorId).toBe(gmail.connectionId);

      const strategy = await accept(
        campaignApi.createEmailStrategy({
          headers: agentHeaders,
          body: {
            campaignId: targetCreated.body.campaignId,
            strategy: "direct",
            followUpDays: [7, 3, 7],
            templates: [
              {
                key: "direct",
                label: "Direct outreach",
                recommended: true,
                subject: "Quick question",
                body: "Hi {{name}}",
              },
            ],
          },
        }),
        [200],
      );
      expect(strategy.body.emailStrategy.followUpDays).toStrictEqual([3, 7]);
      expect(strategy.body.emailStrategy.senderConnectorId).toBe(
        gmail.connectionId,
      );
      expect(strategy.body.emailStrategy.sender?.externalEmail).toBe(
        "sender@example.com",
      );

      // 5. Link a real mail draft to step 0 + pre-generate follow-up step 1
      fixture.mockGmail(gmail.token, {
        "r-step0": fixture.gmailJson("r-step0"),
      });
      const linkedDraft = await fixture.linked(actor, thread2.id, "r-step0");

      const emails = await accept(
        campaignApi.upsertEmails({
          headers: agentHeaders,
          params: { campaignId: targetCreated.body.campaignId },
          body: {
            emails: [
              {
                contactId: alexContactId,
                sequenceStep: 0,
                delayDays: 0,
                mailDraftId: linkedDraft.mailDraftId,
              },
              {
                contactId: alexContactId,
                sequenceStep: 1,
                delayDays: 3,
                subject: "Re: Quick question",
                body: "Floating this back up.",
              },
            ],
          },
        }),
        [200],
      );
      expect(emails.body.counts.all).toBe(2);
      expect(emails.body.counts.drafts).toBe(2);
      expect(emails.body.emails[0]?.mailDraft?.id).toBe(
        linkedDraft.mailDraftId,
      );

      // Cross-user isolation
      const other = fixture.bdd.user();
      await enablePeopleCampaign(other);
      await accept(
        campaignApi.getCampaign({
          headers: fixture.as(other),
          params: { campaignId: targetCreated.body.campaignId },
        }),
        [404],
      );
    },
  );

  it("preserves independent edits and arbitrates concurrent contact and step upserts", async () => {
    const actor = fixture.bdd.user();
    await enablePeopleCampaign(actor);
    const headers = fixture.as(actor);
    const created = await accept(
      campaignApi.createCampaign({
        headers,
        body: { title: "Outreach", status: "draft" },
      }),
      [200],
    );
    const params = { campaignId: created.body.campaignId };
    await Promise.all([
      accept(
        campaignApi.updateCampaign({
          headers,
          params,
          body: { status: "completed" },
        }),
        [200],
      ),
      accept(
        campaignApi.updateCampaign({
          headers,
          params,
          body: { title: "Final list" },
        }),
        [200],
      ),
    ]);
    const detail = await accept(
      campaignApi.getCampaign({ headers, params }),
      [200],
    );
    expect(detail.body.campaign).toMatchObject({
      status: "completed",
      title: "Final list",
    });
    await accept(
      campaignApi.updateCampaign({
        headers,
        params,
        body: { status: "running" },
      }),
      [409],
    );

    const batches = await Promise.all(
      ["Alex@example.org", "alex@example.org"].map((email) => {
        return accept(
          campaignApi.addContacts({
            headers,
            params,
            body: {
              contacts: [{ name: "Alex", email }],
              onEmailConflict: "update",
            },
          }),
          [200],
        );
      }),
    );
    expect(
      batches
        .map(({ body }) => {
          return body.addedCount;
        })
        .sort(),
    ).toStrictEqual([0, 1]);
    expect(
      batches
        .map(({ body }) => {
          return body.updatedCount;
        })
        .sort(),
    ).toStrictEqual([0, 1]);
    const contactId = batches[0]!.body.contacts[0]!.id;
    const contactParams = { ...params, contactId };
    await accept(
      campaignApi.updateContact({
        headers,
        params: contactParams,
        body: { status: "contacted" },
      }),
      [200],
    );
    const added = await accept(
      campaignApi.addContacts({
        headers,
        params,
        body: { contacts: [{ name: "Sam", email: "sam@example.org" }] },
      }),
      [200],
    );
    expect(added.body.contacts).toContainEqual(
      expect.objectContaining({ id: contactId, status: "contacted" }),
    );
    await accept(
      campaignApi.updateContact({
        headers,
        params: contactParams,
        body: { email: "SAM@example.org" },
      }),
      [409],
    );

    await Promise.all(
      [{ subject: "Hello" }, { body: "A short note" }].map((copy) => {
        return accept(
          campaignApi.upsertEmails({
            headers,
            params,
            body: {
              emails: [{ contactId, sequenceStep: 1, ...copy }],
            },
          }),
          [200],
        );
      }),
    );
    const saved = await accept(
      campaignApi.listEmails({ headers, params, query: { contactId } }),
      [200],
    );
    expect(saved.body.emails).toMatchObject([
      { subject: "Hello", body: "A short note" },
    ]);
    await accept(
      campaignApi.updateEmail({
        headers,
        params: { ...params, emailId: saved.body.emails[0]!.id },
        body: {
          scheduledAt: "2026-12-19T09:00:00.000Z",
        },
      }),
      [200],
    );
    const queued = await accept(
      campaignApi.listEmails({ headers, params, query: { tab: "queued" } }),
      [200],
    );
    expect(queued.body.emails).toMatchObject([
      { subject: "Hello", body: "A short note", deliveryState: "queued" },
    ]);
    await accept(
      campaignApi.deleteContact({ headers, params: contactParams }),
      [204],
    );
    const cleared = await accept(
      campaignApi.listCampaigns({ headers, query: { status: "completed" } }),
      [200],
    );
    expect(cleared.body.campaigns).toMatchObject([
      { counts: { totalContacts: 1, queuedEmails: 0 } },
    ]);
  });

  it("keeps the selected strategy valid when a concurrent edit removes its template", async () => {
    const actor = fixture.bdd.user();
    await enablePeopleCampaign(actor);
    const headers = fixture.as(actor);
    const short = {
      key: "short",
      label: "Short",
      subject: "Hi",
      body: "Hello",
    };
    const long = { ...short, key: "long", label: "Long" };
    const created = await accept(
      campaignApi.createEmailStrategy({
        headers,
        body: { strategy: "short", templates: [short, long] },
      }),
      [200],
    );
    const params = { strategyId: created.body.strategyId };
    const edits = await Promise.all(
      [{ strategy: "long" }, { templates: [short] }].map((body) => {
        return accept(
          campaignApi.updateEmailStrategy({ headers, params, body }),
          [200, 400, 409],
        );
      }),
    );
    expect(
      edits.filter((edit) => {
        return edit.status === 200;
      }),
    ).toHaveLength(1);
    const saved = await accept(
      campaignApi.getEmailStrategy({ headers, params }),
      [200],
    );
    expect(saved.body.emailStrategy.templates).toContainEqual(
      expect.objectContaining({ key: saved.body.emailStrategy.strategy }),
    );
  });

  it("checks sender and draft ownership and reserves campaign deletion for the human session", async () => {
    const { actor: owner, gmail, thread } = await fixture.gmailMember();
    fixture.mockGmail(gmail.token, { "r-owner": fixture.gmailJson("r-owner") });
    const draft = await fixture.linked(owner, thread.id, "r-owner");
    const actor = fixture.bdd.user();
    await enablePeopleCampaign(actor);
    const headers = bearerHeaders(await runCredentials.okouToken(actor));
    const strategy = {
      strategy: "short",
      templates: [
        { key: "short", label: "Short", subject: "Hi", body: "Hello" },
      ],
    };
    await accept(
      campaignApi.createEmailStrategy({
        headers,
        body: { ...strategy, senderConnectorId: gmail.connectionId },
      }),
      [404],
    );
    const created = await accept(
      campaignApi.createEmailStrategy({ headers, body: strategy }),
      [200],
    );
    const strategyParams = { strategyId: created.body.strategyId };
    await accept(
      campaignApi.updateEmailStrategy({
        headers,
        params: strategyParams,
        body: { followUpDays: [5, 2, 5] },
      }),
      [200],
    );
    const updated = await accept(
      campaignApi.getEmailStrategy({ headers, params: strategyParams }),
      [200],
    );
    expect(updated.body.emailStrategy).toMatchObject({
      ...strategy,
      followUpDays: [2, 5],
      sender: null,
    });
    const campaign = await accept(
      campaignApi.createCampaign({
        headers,
        body: { title: "Personal", emailStrategyId: strategyParams.strategyId },
      }),
      [200],
    );
    const params = { campaignId: campaign.body.campaignId };
    const contacts = await accept(
      campaignApi.addContacts({
        headers,
        params,
        body: { contacts: [{ name: "Taylor" }] },
      }),
      [200],
    );
    await accept(
      campaignApi.upsertEmails({
        headers,
        params,
        body: {
          emails: [
            {
              contactId: contacts.body.contacts[0]!.id,
              sequenceStep: 0,
              mailDraftId: draft.mailDraftId,
            },
          ],
        },
      }),
      [404],
    );
    await accept(campaignApi.deleteCampaign({ headers, params }), [403]);
    await accept(
      campaignApi.deleteCampaign({ headers: fixture.as(actor), params }),
      [204],
    );
    await accept(campaignApi.getCampaign({ headers, params }), [404]);
  });
});
