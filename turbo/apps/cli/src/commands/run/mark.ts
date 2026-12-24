import { Command, Option } from "commander";
import { runGenerationKindSchema } from "@okouai/api-contracts/contracts/run-phase-timing";
import { markRunPhase } from "../../lib/api/domains/run-phase-timing";

export function createRunMarkCommand(
  startTimer?: typeof AbortSignal.timeout,
): Command {
  return new Command("mark")
    .description("Record a best-effort phase boundary for the current Run")
    .addHelpText(
      "after",
      `\nFor artifact creation only, the coordinating agent marks each phase once, immediately before the action:
  okou run mark research-start                         First source lookup, reading or analysis
  okou run mark generation-start --kind <kind>         First creation or generation request
Discovery, planning and help are not generation. Combine marks with their actions while isolating exit status. Use --skip-research only if no research occurred, never to repair missing telemetry. No later research mark or manual completion mark is needed.
Valid marks are quiet by default and never fail the task on an API or transport error. HTTP deadline: 500 ms, no retries. Acceptance is not delivery confirmation; a timeout leaves delivery unknown. Run completion supplies the final boundary automatically.`,
    )
    .addCommand(
      new Command("research-start")
        .description("Mark the first research action before generation")
        .option("--json", "Print the versioned outcome")
        .action(async (options: { readonly json?: boolean }) => {
          const result = await markRunPhase(
            { phase: "research-start" },
            startTimer,
          );
          if (options.json) console.log(JSON.stringify(result));
        }),
    )
    .addCommand(
      new Command("generation-start")
        .description("Mark the first artifact creation action")
        .addOption(
          new Option(
            "--kind <kind>",
            "Intended deliverable type; other must be chosen explicitly",
          )
            .choices(runGenerationKindSchema.options)
            .makeOptionMandatory(),
        )
        .option(
          "--skip-research",
          "Explicitly declare that no research was needed",
        )
        .option("--json", "Print the versioned outcome")
        .action(
          async (options: {
            readonly kind: string;
            readonly skipResearch?: boolean;
            readonly json?: boolean;
          }) => {
            const result = await markRunPhase(
              {
                phase: "generation-start",
                kind: runGenerationKindSchema.parse(options.kind),
                skipResearch: options.skipResearch ?? false,
              },
              startTimer,
            );
            if (options.json) console.log(JSON.stringify(result));
          },
        ),
    );
}
