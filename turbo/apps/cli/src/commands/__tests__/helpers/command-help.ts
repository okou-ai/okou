import type { Command } from "commander";

export function commandHelp(root: Command, ...path: string[]): string {
  let command = root;
  for (const name of path) {
    const child = command.commands.find((candidate) => {
      return candidate.name() === name;
    });
    if (!child) throw new Error(`Missing command: ${name}`);
    command = child;
  }
  let output = "";
  const original = { ...command.configureOutput() };
  command.configureOutput({
    writeOut: (text) => {
      output += text;
    },
  });
  try {
    command.outputHelp();
    return output;
  } finally {
    command.configureOutput(original);
  }
}
