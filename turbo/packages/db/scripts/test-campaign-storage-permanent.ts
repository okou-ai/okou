import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { Client } from "pg";

export async function validateCampaignStorage(databaseUrl: string) {
  const client = new Client({ connectionString: databaseUrl });
  await client.connect();
  const campaignId = randomUUID();
  const otherCampaignId = randomUUID();
  const contactId = randomUUID();
  try {
    await client.query(
      `INSERT INTO campaigns (id, org_id, user_id, title)
       VALUES ($1, $3, $4, 'First'), ($2, $3, $4, 'Second')`,
      [campaignId, otherCampaignId, randomUUID(), randomUUID()],
    );
    await client.query(
      "INSERT INTO campaign_contacts (id, campaign_id, name) VALUES ($1, $2, 'Alex')",
      [contactId, campaignId],
    );
    const insertStep =
      "INSERT INTO campaign_emails (campaign_id, contact_id) VALUES ($1, $2)";
    await client.query(insertStep, [campaignId, contactId]);
    await assert.rejects(
      client.query(insertStep, [otherCampaignId, contactId]),
      {
        code: "23503",
        constraint: "campaign_emails_campaign_contact_fk",
      },
    );
    await client.query("DELETE FROM campaign_contacts WHERE id = $1", [
      contactId,
    ]);
    const steps = await client.query(
      "SELECT id FROM campaign_emails WHERE contact_id = $1",
      [contactId],
    );
    assert.equal(steps.rowCount, 0);
  } finally {
    await client.query("DELETE FROM campaigns WHERE id IN ($1, $2)", [
      campaignId,
      otherCampaignId,
    ]);
    await client.end();
  }
}
