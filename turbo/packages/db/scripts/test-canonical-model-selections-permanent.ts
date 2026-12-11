import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { Client } from "pg";

/** Invariants shared by replayed migrations and a freshly generated schema. */
export async function validateCanonicalModelSelections(databaseUrl: string) {
  const db = new Client({ connectionString: databaseUrl });
  await db.connect();
  const user = `selection-${randomUUID()}`;
  const org = `selection-${randomUUID()}`;
  const thread = randomUUID();
  const input = randomUUID();
  try {
    const defaults = await db.query(
      `INSERT INTO chat_threads (id, user_id, org_id) VALUES ($1,$2,$3) RETURNING selected_model`,
      [thread, user, org],
    );
    assert.deepEqual(defaults.rows, [{ selected_model: "auto" }]);
    const member = await db.query(
      `INSERT INTO org_members_metadata (org_id, user_id) VALUES ($1,$2) RETURNING selected_model`,
      [org, user],
    );
    assert.deepEqual(member.rows, [{ selected_model: "auto" }]);
    await assert.rejects(
      db.query(`UPDATE chat_threads SET selected_model = '' WHERE id = $1`, [
        thread,
      ]),
      /chat_threads_selected_model_check/,
    );
    await assert.rejects(
      db.query(`UPDATE chat_threads SET selected_model = NULL WHERE id = $1`, [
        thread,
      ]),
      /not-null/,
    );
    await assert.rejects(
      db.query(
        `UPDATE org_members_metadata SET selected_model = '' WHERE org_id = $1 AND user_id = $2`,
        [org, user],
      ),
      /org_members_metadata_selected_model_check/,
    );
    await db.query(
      `UPDATE chat_threads SET selected_model = 'gpt-6-luna', model_settings = '{"gpt-6-luna":{"effort":"high"}}' WHERE id = $1`,
      [thread],
    );
    await assert.rejects(
      db.query(
        `UPDATE chat_threads SET model_settings = '{"auto":{"effort":"high"}}' WHERE id = $1`,
        [thread],
      ),
      /explicit_model_settings_check/,
    );
    await assert.rejects(
      db.query(
        `UPDATE org_members_metadata SET model_settings = '{"@preset/captured":{"effort":"high"}}' WHERE org_id = $1 AND user_id = $2`,
        [org, user],
      ),
      /explicit_model_settings_check/,
    );
    // Optional control/event fields remain absent, rather than invented Auto.
    await db.query(
      `INSERT INTO chat_thread_events (user_id,org_id,chat_thread_id,seq_id,kind) VALUES ($1,$2,$3,1,'renamed')`,
      [user, org, thread],
    );
    await assert.rejects(
      db.query(
        `INSERT INTO chat_thread_events (user_id,org_id,chat_thread_id,seq_id,kind,selected_model) VALUES ($1,$2,$3,2,'model_selection_updated','')`,
        [user, org, thread],
      ),
      /chat_thread_events_selected_model_check/,
    );
    await db.query(
      `INSERT INTO chat_events (id,chat_thread_id,user_id,org_id,event_type,context_type,seq_id,payload) VALUES ($1,$2,$3,$4,'input.prompt','web',1,'{"userMessage":{"version":1,"parts":[{"type":"text","text":"uncaptured"}]}}')`,
      [input, thread, user, org],
    );
    assert.deepEqual(
      (
        await db.query(`SELECT model_selection FROM chat_events WHERE id=$1`, [
          input,
        ])
      ).rows,
      [{ model_selection: null }],
    );
    for (const invalid of [
      {},
      { selectedModel: null },
      { selectedModel: "" },
    ]) {
      await assert.rejects(
        db.query(`UPDATE chat_events SET model_selection=$1 WHERE id=$2`, [
          invalid,
          input,
        ]),
        /chat_events_model_selection_check/,
      );
    }
    await db.query(
      `UPDATE chat_events SET model_selection='{"selectedModel":"auto","reasoningEffort":null,"codexServiceTier":null}' WHERE id=$1`,
      [input],
    );
    await assert.rejects(
      db.query(
        `UPDATE chat_events SET payload='{"userMessage":{"parts":[{"type":"model","selectedModel":""}]}}' WHERE id=$1`,
        [input],
      ),
      /chat_events_model_annotation_check/,
    );
    for (const selected of [
      "okou-1.0",
      "okou-1.0-pro",
      "okou-1.0-max",
      "@preset/runtime-only",
    ]) {
      for (const statement of [
        `UPDATE chat_threads SET selected_model=$1 WHERE id='${thread}'`,
        `UPDATE org_members_metadata SET selected_model=$1 WHERE org_id='${org}' AND user_id='${user}'`,
        `UPDATE chat_events SET model_selection=jsonb_build_object('selectedModel',$1::text) WHERE id='${input}'`,
        `UPDATE chat_events SET payload=jsonb_build_object('userMessage',jsonb_build_object('parts',jsonb_build_array(jsonb_build_object('type','model','selectedModel',$1::text)))) WHERE id='${input}'`,
      ]) {
        await assert.rejects(
          db.query(statement, [selected]),
          /canonical_(selection|annotation)_check/,
        );
      }
    }
    await assert.rejects(
      db.query(
        `INSERT INTO chat_thread_events (user_id,org_id,chat_thread_id,seq_id,kind) VALUES ($1,$2,$3,3,'model_selection_updated')`,
        [user, org, thread],
      ),
      /chat_thread_events_canonical_selection_check/,
    );
  } finally {
    await db.query(
      `DELETE FROM chat_thread_events WHERE user_id=$1 AND org_id=$2`,
      [user, org],
    );
    await db.query(`DELETE FROM chat_threads WHERE id=$1`, [thread]);
    await db.query(
      `DELETE FROM org_members_metadata WHERE user_id=$1 AND org_id=$2`,
      [user, org],
    );
    await db.end();
  }
}
