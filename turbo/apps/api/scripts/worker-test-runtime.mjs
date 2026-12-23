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
