// Inferred results depend on imported files. Run outside the per-file ESLint
// cache and resolve every import with the application's own compiler options.
import { globSync } from "node:fs";
import { resolve } from "node:path";
import ts from "typescript";
import {
  checkClientState,
  clientStateMessage,
} from "../packages/eslint-rules/src/ccstate/client-state.ts";
import { createStateReturnCheck } from "../packages/eslint-rules/src/ccstate/state-return.ts";

const [pattern = "src/**/*.{ts,tsx}", ...exclude] = process.argv.slice(2);
const files = globSync(pattern, { exclude }).sort();
if (!files.length) throw new Error(`Empty state lint group: ${pattern}`);
const configFile = resolve("tsconfig.json");
const config = ts.getParsedCommandLineOfConfigFile(
  configFile,
  {},
  {
    ...ts.sys,
    onUnRecoverableConfigFileDiagnostic(diagnostic) {
      throw new Error(
        ts.flattenDiagnosticMessageText(diagnostic.messageText, "\n"),
      );
    },
  },
);
if (!config) throw new Error(`Cannot load ${configFile}`);
// Keep ambient declarations in every group. TypeScript follows runtime and
// type imports transitively without loading unrelated test roots.
const roots = new Set(
  config.fileNames.filter((name) => name.endsWith(".d.ts")),
);
for (const file of files) roots.add(resolve(file));
const program = ts.createProgram([...roots], config.options);
const check = createStateReturnCheck(program);
let errors = 0;
for (const file of files) {
  const source = program.getSourceFile(resolve(file));
  if (!source) throw new Error(`Missing source: ${file}`);
  if (
    /[/\\]apps[/\\]platform[/\\]src[/\\]/.test(source.fileName) &&
    !file.includes("__tests__")
  ) {
    checkClientState(program.getTypeChecker(), source, (position) => {
      const { line, character } =
        source.getLineAndCharacterOfPosition(position);
      console.error(
        `${file}:${line + 1}:${character + 1} ccstate/no-client-in-state: ${clientStateMessage}`,
      );
      errors++;
    });
  }
  check(source, (position, path) => {
    const { line, character } = source.getLineAndCharacterOfPosition(position);
    const message =
      path === undefined
        ? "Remove obsolete legacy marker"
        : `Writable ccstate State at ${path}`;
    console.error(
      `${file}:${line + 1}:${character + 1} ccstate/no-state-return ${message}`,
    );
    errors++;
  });
}
console.log(`Checked ${files.length} files in ${pattern}, ${errors} errors`);
if (errors > 0) process.exitCode = 1;
