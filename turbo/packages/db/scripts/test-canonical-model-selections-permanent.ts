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
  const run = randomUUID();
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
      `INSERT INTO chat_events (id,chat_thread_id,event_type,context_type,seq_id,payload) VALUES ($1,$2,'input.prompt','web',1,'{"userMessage":{"version":1,"parts":[{"type":"text","text":"uncaptured"}]}}')`,
      [input, thread],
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
    await db.query(
      `INSERT INTO agent_runs (id,user_id,org_id,status,prompt,trigger_source,autonomy_budget,model_provider,launch_snapshot)
      VALUES ($1,$2,$3,'failed','unresolved','chat',0,'built-in','{"schemaVersion":1,"framework":"pi","runnerProfile":"vm0/default"}')`,
      [run, user, org],
    );
    const captureChecks = await db.query<{
      definition: string;
      name: string;
      validated: boolean;
    }>(
      `
        SELECT
          conname AS name,
          convalidated AS validated,
          pg_get_constraintdef(oid, true) AS definition
        FROM pg_constraint
        WHERE conrelid = 'public.agent_runs'::regclass
          AND conname = ANY($1::text[])
        ORDER BY conname
      `,
      [
        [
          "agent_runs_builtin_capture_owner_check",
          "agent_runs_personal_capture_check",
        ],
      ],
    );
    assert.deepEqual(
      captureChecks.rows.map((row) => {
        return { name: row.name, validated: row.validated };
      }),
      [
        { name: "agent_runs_builtin_capture_owner_check", validated: true },
        { name: "agent_runs_personal_capture_check", validated: true },
      ],
    );
    for (const row of captureChecks.rows) {
      assert.ok(
        row.definition.includes("'antigravity'"),
        `Expected ${row.name} to reference 'antigravity'`,
      );
    }
    await assert.rejects(
      db.query(`UPDATE agent_runs SET status='running' WHERE id=$1`, [run]),
      /agent_runs_executable_builtin_capture_check/,
    );
    await db.query(
      `UPDATE agent_runs SET selected_model='auto',model_runtime_provider='openrouter-codex',model_runtime_model='@preset/captured',model_usage_provider='@preset/captured',built_in_model_key_id=$1,status='running' WHERE id=$2`,
      [randomUUID(), run],
    );
    await assert.rejects(
      db.query(
        `UPDATE agent_runs SET model_runtime_provider='antigravity' WHERE id=$1`,
        [run],
      ),
      /agent_runs_builtin_capture_owner_check/,
    );
    await assert.rejects(
      db.query(`UPDATE agent_runs SET model_runtime_model='' WHERE id=$1`, [
        run,
      ]),
      /agent_runs_executable_builtin_capture_check/,
    );
    for (const change of [
      `model_usage_provider=NULL`,
      `model_provider_id='${randomUUID()}'`,
      `built_in_model_key_id=NULL`,
      `model_long_context_min_total_input_tokens=0`,
    ]) {
      await assert.rejects(
        db.query(`UPDATE agent_runs SET ${change} WHERE id=$1`, [run]),
        /builtin_capture_owner_check|executable_builtin_capture_check|usage_capture_check/,
      );
    }
    for (const selected of [
      "okou-1.0",
      "okou-1.0-pro",
      "okou-1.0-max",
      "@preset/runtime-only",
    ]) {
      for (const statement of [
        `UPDATE chat_threads SET selected_model=$1 WHERE id='${thread}'`,
        `UPDATE org_members_metadata SET selected_model=$1 WHERE org_id='${org}' AND user_id='${user}'`,
        `UPDATE agent_runs SET selected_model=$1 WHERE id='${run}'`,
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
    // A canonical historical personal ID need not exist in today's catalog.
    await db.query(
      `UPDATE agent_runs SET status='completed', model_provider='codex-oauth-token',
      selected_model='retained-personal-model', model_runtime_provider=NULL, model_runtime_model=NULL,
      model_usage_provider=NULL, built_in_model_key_id=NULL WHERE id=$1`,
      [run],
    );
    await assert.rejects(
      db.query(`UPDATE agent_runs SET status='running' WHERE id=$1`, [run]),
      /personal_capture_check/,
    );
    await assert.rejects(
      db.query(
        `UPDATE agent_runs SET model_runtime_model='original-upstream' WHERE id=$1`,
        [run],
      ),
      /runtime_pair_check|personal_capture_check/,
    );
    await db.query(
      `UPDATE agent_runs SET model_runtime_provider='codex-oauth-token', model_runtime_model='original-upstream',
      model_provider_id=$1, status='pending' WHERE id=$2`,
      [randomUUID(), run],
    );
    for (const change of [
      `model_provider_id=NULL`,
      `model_runtime_provider='claude-code-oauth-token'`,
      `built_in_model_key_id='${randomUUID()}'`,
    ]) {
      await assert.rejects(
        db.query(`UPDATE agent_runs SET ${change} WHERE id=$1`, [run]),
        /personal_capture_check/,
      );
    }
    await db.query(`UPDATE agent_runs SET status='completed' WHERE id=$1`, [
      run,
    ]);
    // Known execution does not retroactively invent a missing selected decision.
    await db.query(`UPDATE agent_runs SET selected_model=NULL WHERE id=$1`, [
      run,
    ]);
    assert.deepEqual(
      (
        await db.query(
          `SELECT model_runtime_model,built_in_model_key_id FROM agent_runs WHERE id=$1`,
          [run],
        )
      ).rows,
      [
        {
          model_runtime_model: "original-upstream",
          built_in_model_key_id: null,
        },
      ],
    );
    // Antigravity personal-subscription runs share personal capture rules
    // (direct model_runtime_provider = 'antigravity', without an upstream alias).
    await db.query(
      `UPDATE agent_runs SET status='completed', model_provider='antigravity',
      selected_model='gemini-4-neon', model_runtime_provider=NULL, model_runtime_model=NULL,
      model_usage_provider=NULL, built_in_model_key_id=NULL, model_provider_id=NULL WHERE id=$1`,
      [run],
    );
    await assert.rejects(
      db.query(`UPDATE agent_runs SET status='running' WHERE id=$1`, [run]),
      /personal_capture_check/,
    );
    await db.query(
      `UPDATE agent_runs SET model_runtime_provider='antigravity', model_runtime_model='gemini-4-neon',
      model_provider_id=$1, status='pending' WHERE id=$2`,
      [randomUUID(), run],
    );
    for (const [change, expectedConstraint] of [
      [`model_provider_id=NULL`, /personal_capture_check/],
      [
        `model_runtime_provider='claude-code-oauth-token'`,
        /personal_capture_check/,
      ],
      [`model_runtime_provider='openai-codex'`, /personal_capture_check/],
      [`selected_model='auto'`, /personal_capture_check/],
      [`built_in_model_key_id='${randomUUID()}'`, /personal_capture_check/],
      [
        `model_usage_provider='gemini-4-neon'`,
        /personal_capture_check|usage_capture_check/,
      ],
      [
        `model_long_context_min_total_input_tokens=272001`,
        /personal_capture_check|usage_capture_check/,
      ],
    ] as const) {
      await assert.rejects(
        db.query(`UPDATE agent_runs SET ${change} WHERE id=$1`, [run]),
        expectedConstraint,
      );
    }
    await db.query(
      `UPDATE agent_runs SET status='completed', selected_model=NULL WHERE id=$1`,
      [run],
    );
    assert.deepEqual(
      (
        await db.query(
          `SELECT model_provider,model_runtime_provider,model_runtime_model,built_in_model_key_id FROM agent_runs WHERE id=$1`,
          [run],
        )
      ).rows,
      [
        {
          model_provider: "antigravity",
          model_runtime_provider: "antigravity",
          model_runtime_model: "gemini-4-neon",
          built_in_model_key_id: null,
        },
      ],
    );
  } finally {
    await db.query(`DELETE FROM agent_runs WHERE id=$1`, [run]);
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
