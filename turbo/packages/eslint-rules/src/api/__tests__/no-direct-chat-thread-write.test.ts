import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";

import { noDirectChatThreadWrite } from "../rules/no-direct-chat-thread-write.ts";
import { transactionSqlParser } from "../sql-analysis/transaction-statements.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const runtimeThreadModule = "@okouai/db/runtime/chat-thread";
const errors = [{ messageId: "directWrite" as const }];
new RuleTester().run("no-direct-chat-thread-write", noDirectChatThreadWrite, {
  valid: [
    'db.select().from(chatThreads).for("update", { of: chatThreads })',
    "db.update(chatThreadEvents).set({chatThreadId: chatThreads.id})",
    "db.delete(otherThreads).where(eq(otherThreads.id, chatThreads.id))",
    'chatThreadMutation({ kind: "runtime", set: { lastReadAt }, where })',
    'chatThreadMutation({ kind: "delete", threadId, userId, orgId })',
    'const threads = alias(chatThreads, "t"); db.select().from(threads)',
    "sql`WITH changed AS (UPDATE ${other} SET x=1 FROM ${chatThreads}) SELECT * FROM changed`",
    "sql`SELECT * FROM ${chatThreads} FOR UPDATE OF ${chatThreads}`",
    "sql`COPY public.chat_threads TO STDOUT`",
    "sql`INSERT INTO chat_threads_backup SELECT * FROM chat_threads`",
    "sql`SELECT 'DELETE FROM chat_threads' /* UPDATE chat_threads */`",
    "sql`SELECT '${'UPDATE chat_threads'}'`",
    "client.query('SELECT * FROM chat_threads -- UPDATE chat_threads')",
  ],
  invalid: [
    "db.insert(chatThreads).values(values)",
    "db.update(chatThreads).set({ lastReadAt: now })",
    "tx.delete(schema.chatThreads).where(where)",
    `import { chatThreads as t } from "${runtimeThreadModule}"; const target = t; tx["update"](target)`,
    'const target = alias(chatThreads, "t"); db.delete(target)',
    "const {chatThreads: target} = schema; db.insert(target)",
    'import { pendingLaunchUpdateSql as write } from "./pending-launch-sql"; write(chatThreads, set, where)',
    "const target = sql`${chatThreads}`; sql`UPDATE ${target} SET title = ${title}`",
    "db.update(flag ? other : chatThreads)",
    "dialect.buildUpdateQuery({table: chatThreads, set, where})",
    "dialect.buildDeleteQuery({table: chatThreads, where})",
    "const plan = { table: chatThreads, values, where }",
    "pendingLaunchUpdateSql(chatThreads, { framework: null }, where)",
    "copyInsertSql(chatThreads, values, eligible, returning)",
    "normalChatInputInsertSql(chatThreads, input)",
    "sql`WITH initial AS (${query}), changed AS (UPDATE ${chatThreads} SET title = ${title}) SELECT 1`",
    'import {chatThreads as t} from "../runtime/chat-thread"; sql`INSERT INTO ${t} SELECT * FROM source`',
    "sql`DELETE FROM ${schema.chatThreads} WHERE id = ${id}`",
    'sql`INSERT INTO ${sql.identifier("chat_threads")} VALUES (${values})`',
    'const target = "chat_threads"; sql`UPDATE ${sql.identifier(target)} SET title = ${title}`',
    'client.query("DELETE " + "FROM public.chat_threads WHERE id = " + id)',
    'client.query(\'UPDATE /* guard */ "public"."chat_threads" SET title=$1\')',
    "client.query('COPY public.chat_threads (id, title) FROM STDIN')",
    "client.query('TRUNCATE TABLE public.chat_threads')",
    "sql`SELECT public.delete_chat_thread_content(${id}, ${user}, ${org}, ${eventId}, now())`",
  ].map((code) => ({ code, errors })),
});

const filename = "packages/db/src/functions/another.sql";
const canonical = "packages/db/src/functions/delete-chat-thread-content.sql";
const ownedDelete =
  "DELETE FROM public.chat_threads WHERE id = owned_thread.id RETURNING id INTO deleted_id;";
const routine = `CREATE OR REPLACE FUNCTION public.delete_chat_thread_content() RETURNS void AS $$ BEGIN ${ownedDelete} END $$ LANGUAGE plpgsql;`;
new RuleTester({ languageOptions: { parser: transactionSqlParser } }).run(
  "no-direct-chat-thread-write SQL",
  noDirectChatThreadWrite,
  {
    valid: [
      { filename: canonical, code: routine },
      {
        filename:
          "packages/db/src/migrations/1777_strict_thread_deletion_event.sql",
        code: routine,
      },
      {
        filename,
        code: "SELECT 'UPDATE chat_threads', $$DELETE FROM chat_threads$$; -- INSERT INTO chat_threads",
      },
      {
        filename,
        code: "CREATE FUNCTION inspect() RETURNS void AS $$ BEGIN SELECT * FROM public.chat_threads FOR UPDATE; END $$ LANGUAGE plpgsql;",
      },
    ],
    invalid: [
      { filename: canonical, code: routine + ownedDelete, errors },
      {
        filename: canonical,
        code: routine + "UPDATE chat_threads SET muted = true;",
        errors,
      },
      { filename, code: ownedDelete, errors },
      {
        filename,
        code: "DO $$ BEGIN EXECUTE 'DELETE FROM chat_threads'; END $$;",
        errors,
      },
      {
        filename,
        code: 'CREATE FUNCTION mutate() RETURNS void AS $$ BEGIN UPDATE ONLY "public"."chat_threads" SET muted=true; END $$ LANGUAGE plpgsql;',
        errors,
      },
      {
        filename: "packages/db/src/migrations/2000_example.sql",
        code: "WITH x AS (INSERT INTO chat_threads SELECT * FROM src) SELECT 1;",
        errors,
      },
    ],
  },
);
