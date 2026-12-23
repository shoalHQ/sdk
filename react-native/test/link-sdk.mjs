// Tests run against the TypeScript SDK in this repository, not a published copy: link it in and build it.
import { execSync } from "node:child_process";
import { mkdirSync, rmSync, symlinkSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
const here = dirname(fileURLToPath(import.meta.url));
const sdk = resolve(here, "../../typescript");
execSync("npm run build", { cwd: sdk, stdio: "ignore" });
const at = resolve(here, "../node_modules/@useshoal");
mkdirSync(at, { recursive: true });
rmSync(resolve(at, "sdk"), { force: true, recursive: true });
symlinkSync(sdk, resolve(at, "sdk"), "dir");
