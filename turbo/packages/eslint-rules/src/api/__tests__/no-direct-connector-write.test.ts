import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";
import { noDirectConnectorWrite } from "../rules/no-direct-connector-write.ts";
RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;
new RuleTester().run("no-direct-connector-write", noDirectConnectorWrite, {
  valid: [
    "db.select().from(connectors)",
    "db.update(connectors).set(fields).returning({seq:connectorMutation()})",
    "sql`INSERT INTO ${connectorPermissionGrants} VALUES (1) RETURNING ${connectorPermissionMutation()}`",
    "sql`DELETE FROM public.connectors RETURNING public.connector_mutation(connectors,true)`",
    "const fields=sql`id,${connectorMutation()}`; conditionalInsert(connectors, data, fields)",
  ],
  invalid: [
    "db.insert(connectors).values(fields)",
    "db.update(schema.connectors).set(fields).returning({seq:connectorPermissionMutation()})",
    "import { connectorPermissionGrants as g } from 'schema'; db.delete(g).returning({seq:connectorPermissionMutation()})",
    "sql`INSERT INTO ${connectorPermissionGrants} SELECT 1`",
    "sql`DELETE FROM ${connectors} RETURNING ${connectorMutation()}`",
    "db.execute('UPDATE public.connector_permission_grants SET action = 1')",
    "dialect.buildDeleteQuery({table:connectorPermissionGrants,returning:[{field:connectorPermissionMutation()}]})",
    "dialect.buildInsertQuery({table:connectors,values})",
    "dialect.buildUpdateQuery({table:connectors,returning:[]})",
    "tokenPublicationConditionalInsert(connectors, data, sql`id`)",
  ].map((code) => ({ code, errors: [{ messageId: "directWrite" as const }] })),
});
