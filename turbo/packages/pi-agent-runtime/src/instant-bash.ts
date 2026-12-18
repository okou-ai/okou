import type { createBashTool } from "@earendil-works/pi-coding-agent";

type Bash = ReturnType<typeof createBashTool>;

// End through Pi's normal tool settlement path. The guest still delivers
// usage, drains tool results and issues the canonical completion callback.
export function withInstantFinish(bash: Bash): Bash {
  return {
    ...bash,
    async execute(id, params, ...rest) {
      const result = await bash.execute(id, params, ...rest);
      if (!/^okou[ \t]+finish$/u.test(params.command.trim())) return result;
      const first = result.content[0];
      return first?.type === "text" &&
        first.text.startsWith("Instant accepted.\n")
        ? { ...result, terminate: true }
        : result;
    },
  };
}
