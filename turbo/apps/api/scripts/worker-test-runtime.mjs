import { resolve } from "node:path";
import { bundleTaskWorkflow } from "./worker-modules.mjs";

export function workerModules(files) {
  const scripts = [];
  const wasm = [];
  for (const { path, contents } of files) {
    if (path.endsWith(".js")) {
      scripts.push({ type: "ESModule", path, contents });
    } else if (path.endsWith(".wasm")) {
      wasm.push({ type: "CompiledWasm", path, contents });
    }
  }
  // Miniflare treats the first module as the entry point.
  return [...scripts, ...wasm];
}

export async function scheduledWorkflowOptions(apiRoot, name) {
  const bundle = await bundleTaskWorkflow(apiRoot);
  return {
    name,
    compatibilityDate: "2026-09-02",
    modulesRoot: apiRoot,
    modules: [
      {
        type: "ESModule",
        path: resolve(apiRoot, "schedule.js"),
        // Local Workflow.create has no scheduled event source.
        contents: `
          import { ApiTaskWorkflow } from "./dist-worker/task-workflow.js";
          export { default } from "./dist-worker/task-workflow.js";
          export class Scheduled extends ApiTaskWorkflow {
            run(event, step) {
              return super.run({ ...event, schedule: event.payload.schedule }, step);
            }
          }
        `,
      },
      {
        type: "ESModule",
        path: bundle.outputFiles[0].path,
        contents: bundle.outputFiles[0].text,
      },
    ],
    workflowExports: { Scheduled: { name } },
    workflows: { MONITOR: { name, className: "Scheduled" } },
    serviceBindings: {
      TASKS: { name: "api", entrypoint: "ApiTaskRunner" },
    },
  };
}
