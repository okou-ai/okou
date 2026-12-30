import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";
import { noDirectArtifactWrite } from "../rules/no-direct-artifact-write.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

new RuleTester().run("no-direct-artifact-write", noDirectArtifactWrite, {
  valid: [
    "db.select().from(artifacts)",
    "db.update(artifacts).set(values).returning({seq:artifactMutation()})",
    "db.delete(artifacts).returning({seq:artifactMutation(true)})",
    "sql`INSERT INTO ${artifacts} SELECT * FROM snapshot RETURNING ${artifactMutation()}`",
    "sql`SELECT 'UPDATE artifacts' /* DELETE FROM artifacts */`",
  ],
  invalid: [
    "db.insert(artifacts).values(values)",
    "db.delete(artifacts).returning({seq:artifactMutation()})",
    "db.update(schema.artifacts).set(values).returning({id:artifacts.id})",
    "import { artifacts as a } from 'schema'; db.update(a).set(values)",
    "sql`UPDATE ${artifacts} SET title = ${title}`",
    "sql`DELETE FROM public.artifacts`",
    "db.execute('UPDATE artifacts SET title = 1')",
  ].map((code) => ({ code, errors: [{ messageId: "directWrite" as const }] })),
});
