import { createSignalsHelperRule } from "./signals-helper-rule.ts";

export default createSignalsHelperRule({
  name: "no-with-cleanup",
  helper: "withCleanup",
  description: "Disallow new Platform withCleanup usages",
  messageId: "noWithCleanup",
  message:
    "Do not use withCleanup or add a waiver. What would still be broken after a page reload? Drop unnecessary failure handling and let the server clean up persistent resources. See docs/apps/withCleanup.md.",
});
