import { transactionSqlParser } from "../sql-analysis/transaction-statements.ts";
import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";
import { noDirectRemoteDeviceWrite } from "../rules/no-direct-remote-device-write.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const filename =
  "/repo/turbo/apps/api/src/signals/services/remote-device-mutation.ts";
new RuleTester().run(
  "no-direct-remote-device-write",
  noDirectRemoteDeviceWrite,
  {
    valid: [
      "db.select().from(computerUseHosts)",
      "db.update(computerUseHosts).set({status:'offline',updatedAt:now})",
      "sql`UPDATE ${computerUseHosts} SET access_expires_at = ${deadline} WHERE id=${id}`",
      {
        filename,
        code: "db.delete(computerUseHosts).returning({seq:remoteDeviceMutation(true)})",
      },
      {
        filename,
        code: "db.update(computerUseHosts).set(change).returning({seq:remoteDeviceMutation()})",
      },
    ],
    invalid: [
      ...[
        "db.insert(computerUseHosts).values(values)",
        "import { computerUseHosts as h } from 'schema'; db.update(h).set({displayName:'new'})",
        "db.update(computerUseHosts).set({status:'offline', ...changes})",
        "db.update(computerUseHosts).set({status:'offline',revokedAt:now})",
        "const hosts = computerUseHosts; db.delete(hosts)",
        "sql`UPDATE ${computerUseHosts} SET access_allowed=false,display_name='new' WHERE id=${id}`",
        "db.execute('DELETE FROM public.computer_use_hosts')",
      ].map((code) => ({
        code,
        errors: [{ messageId: "directWrite" as const }],
      })),
      {
        filename,
        code: "db.delete(computerUseHosts).returning({seq:remoteDeviceMutation()})",
        errors: [{ messageId: "directWrite" }],
      },
    ],
  },
);

const migration = "packages/db/src/migrations/2000_device_change.sql";
const update =
  "UPDATE computer_use_hosts SET display_name = 'Desk' WHERE id = target";
const publication =
  "RETURNING public.remote_device_mutation(computer_use_hosts, false);";
const errors = [{ messageId: "directWrite" as const }];
new RuleTester({ languageOptions: { parser: transactionSqlParser } }).run(
  "no-direct-remote-device-write SQL",
  noDirectRemoteDeviceWrite,
  {
    valid: [{ filename: migration, code: update + " " + publication }],
    invalid: [
      {
        filename: migration,
        code: update + "; " + update + " " + publication,
        errors,
      },
      {
        filename: migration,
        code:
          update +
          " RETURNING public.remote_device_mutation(computer_use_hosts, true);",
        errors,
      },
      {
        filename: "packages/db/src/functions/other.sql",
        code: update + " " + publication,
        errors,
      },
    ],
  },
);
