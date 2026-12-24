import { readFileSync, writeFileSync } from "node:fs";
import { URL } from "node:url";
import { cliBuildIdentity } from "./cli-build-identity.mjs";

const cliRoot = new URL("../", import.meta.url);
const manifest = new URL("dist/package.json", cliRoot);
const pkg = JSON.parse(readFileSync(manifest, "utf8"));
pkg.okouBuildIdentity = cliBuildIdentity(cliRoot, pkg.version);
writeFileSync(manifest, `${JSON.stringify(pkg, null, 2)}\n`);
