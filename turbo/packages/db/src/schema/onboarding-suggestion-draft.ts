import { jsonb, pgTable, text, uuid } from "drizzle-orm/pg-core";
import type { StoredOnboardingSuggestionSources } from "../jsonb-contracts/onboarding-draft";
import { backgroundJobs } from "./background-job";

// The recommendation checkpoint is strict, including on older API builds.
// Keep the unpublished card private to its job and inherit the job's cleanup.
export const onboardingSuggestionDrafts = pgTable(
  "onboarding_suggestion_drafts",
  {
    jobId: uuid("job_id")
      .primaryKey()
      .references(
        () => {
          return backgroundJobs.id;
        },
        { onDelete: "cascade" },
      ),
    sources: jsonb("sources")
      .$type<StoredOnboardingSuggestionSources>()
      .notNull(),
    title: text("title").notNull(),
    rationale: text("rationale").notNull(),
    label: text("label").notNull(),
    prompt: text("prompt").notNull(),
  },
);
