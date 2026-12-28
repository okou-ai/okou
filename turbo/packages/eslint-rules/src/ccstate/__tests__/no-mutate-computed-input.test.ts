import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";
import rule from "../rules/no-mutate-computed-input.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const tester = new RuleTester();

tester.run("no-mutate-computed-input", rule, {
  valid: [
    `import { computed } from "ccstate";
     computed(get => {
       const copy = { ...get(source$) };
       copy.title = "Edited";
       return copy;
     });`,
    `import { command } from "ccstate";
     command(({ get }) => { get(viewport$).scrollTop = 0; });`,
    `import { computed } from "ccstate";
     computed(get => {
       const item = get(item$);
       return items.map(item => { item.count++; return item; });
     });`,
    `import { computed } from "ccstate";
     computed(get => {
       let item = get(item$);
       item = { ...item };
       item.count++;
       return item;
     });`,
    `import { computed } from "another-library";
     computed(get => { get(item$).count++; });`,
  ],
  invalid: [
    {
      code: `import { computed } from "ccstate";
        computed(async get => {
          const publication = get(publication$);
          const detail = await loadDetail();
          publication.artifactId = detail.id;
          return detail;
        });`,
      errors: [{ messageId: "mutateInput" }],
    },
    {
      code: `import { computed as derive } from "ccstate";
        derive(read => {
          read(item$).counts[key]++;
          delete read(item$).title;
          delete read(item$)?.details;
        });`,
      errors: [
        { messageId: "mutateInput" },
        { messageId: "mutateInput" },
        { messageId: "mutateInput" },
      ],
    },
    {
      code: `import * as cc from "ccstate";
        cc.computed(async function (read) {
          const item = await read(item$);
          const owner = item.owner!;
          owner.name += "!";
        });`,
      errors: [{ messageId: "mutateInput" }],
    },
  ],
});
