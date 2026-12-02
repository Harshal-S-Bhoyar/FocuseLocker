// Self-check for the RTK autopilot hook. Run: node .opencode/checks/rtk-autopilot.check.mjs
// Fails if discovery, PATH injection, or the README rewrite cases regress.
import assert from "node:assert/strict"
import { existsSync } from "node:fs"
import { delimiter, dirname, isAbsolute } from "node:path"
import plugin, {
  appendDirToPath,
  candidateGitUnixDirs,
  candidateRtkDirs,
  probeHook,
  resolveGitUnixBin,
  resolveRtk,
  rewriteCommand,
} from "../plugins/rtk-autopilot.js"

const checks = []
const check = async (name, fn) => {
  try {
    await fn()
    checks.push(`PASS  ${name}`)
  } catch (error) {
    checks.push(`FAIL  ${name}: ${error.message}`)
  }
}

const found = resolveRtk()

await check("discovers an absolute rtk binary", () => {
  assert.ok(found, "resolveRtk returned null")
  assert.ok(isAbsolute(found.bin), `not absolute: ${found.bin}`)
})

await check("reports a usable hook subcommand", async () => {
  assert.ok(found, "no binary")
  assert.equal(await probeHook(found.bin), true)
})

await check("candidate dirs cover the winget package layout", () => {
  const dirs = candidateRtkDirs()
  assert.ok(dirs.length > 0)
  if (process.platform === "win32") {
    assert.ok(dirs.some((dir) => dir.toLowerCase().includes("winget")), "winget dir missing")
  }
})

await check("appends a directory to PATH exactly once", () => {
  const env = { PATH: "C:\\one" }
  appendDirToPath(env, "C:\\two")
  appendDirToPath(env, "C:\\two")
  assert.equal(env.PATH, `C:\\one${delimiter}C:\\two`)
})

await check("locates Git for Windows Unix tools", () => {
  if (process.platform !== "win32") return
  const dirs = candidateGitUnixDirs()
  assert.ok(dirs.length > 0, "no candidate dirs")
  const unixBin = resolveGitUnixBin()
  assert.ok(unixBin, "usr\\bin with ls.exe not found")
  assert.ok(existsSync(`${unixBin}\\ls.exe`))
})

await check("rewrites the README test case", async () => {
  const next = await rewriteCommand(found.bin, "pytest")
  assert.equal(next, "rtk pytest")
})

await check("rewrites the README git case allowed by project permissions", async () => {
  const next = await rewriteCommand(found.bin, "git status")
  assert.equal(next, "rtk git status")
})

await check("leaves an already-prefixed command untouched", async () => {
  assert.equal(await rewriteCommand(found.bin, "rtk git status"), null)
})

await check("leaves graph-first commands to the graph hook", async () => {
  // rtk must not rewrite these, or the search would hide behind an `rtk` head.
  for (const command of ["grep -r foo .", "rg pattern", "find . -name '*.kt'"]) {
    assert.equal(await rewriteCommand(found.bin, command), null, `${command} must not be rewritten`)
  }
})

await check("rewrites ls/wc/du/df/ps now that Git usr\\bin is on PATH", async () => {
  if (process.platform !== "win32") return
  const expected = {
    "ls -la": "rtk ls -la",
    "wc -l README.md": "rtk wc -l README.md",
    "du -sh .": "rtk du -sh .",
    "df -h": "rtk df -h",
    "ps aux": "rtk ps aux",
  }
  for (const [command, want] of Object.entries(expected)) {
    assert.equal(await rewriteCommand(found.bin, command), want, command)
  }
})

await check("still skips tree and wget, which have no binary here", async () => {
  if (process.platform !== "win32") return
  for (const command of ["tree src", "wget https://x.dev"]) {
    assert.equal(await rewriteCommand(found.bin, command), null, `${command} must not be rewritten`)
  }
})

await check("rewrites the pnpm forms the registry knows", async () => {
  assert.equal(await rewriteCommand(found.bin, "pnpm run test"), "rtk pnpm run test")
  assert.equal(await rewriteCommand(found.bin, "pnpm install"), "rtk pnpm install")
  assert.equal(await rewriteCommand(found.bin, "pnpm lint"), "rtk lint")
})

await check("has no rule for yarn/node/java (documented ceiling)", async () => {
  for (const command of ["yarn test", "yarn build", "node build.js", "java -jar app.jar"]) {
    assert.equal(await rewriteCommand(found.bin, command), null, `${command} unexpectedly rewritten`)
  }
})

await check("leaves an uncompressible command untouched", async () => {
  assert.equal(await rewriteCommand(found.bin, "echo hi"), null)
})

await check("respects RTK_DISABLED=1", async () => {
  process.env.RTK_DISABLED = "1"
  assert.equal(await rewriteCommand(found.bin, "pytest"), null)
  delete process.env.RTK_DISABLED
})

await check("setup() wires shell.env and execute.before", async () => {
  const hooks = {}
  const ctx = {
    shell: { hook: async (name, fn) => void (hooks[name] = fn) },
    tool: { hook: async (name, fn) => void (hooks[name] = fn) },
  }
  await plugin.setup(ctx)
  assert.ok(hooks["create.before"], "shell hook missing")
  assert.ok(hooks["execute.before"], "tool hook missing")

  const shellEvent = { env: { Path: process.env.Path ?? process.env.PATH ?? "" } }
  hooks["create.before"](shellEvent)
  const pathKey = Object.keys(shellEvent.env).find((key) => key.toUpperCase() === "PATH")
  assert.ok(pathKey, "no PATH key written")
  assert.ok(shellEvent.env[pathKey].includes(dirname(found.bin)), "rtk dir not on shell PATH")
  const unixBin = resolveGitUnixBin()
  if (unixBin) assert.ok(shellEvent.env[pathKey].includes(unixBin), "git unix dir not on shell PATH")

  const testEvent = { tool: "bash", input: { command: "pytest" } }
  await hooks["execute.before"](testEvent)
  assert.equal(testEvent.input.command, "rtk pytest")

  for (const denied of ["rm -rf build", "git push origin main", "curl https://example.com"]) {
    const deniedEvent = { tool: "bash", input: { command: denied } }
    await hooks["execute.before"](deniedEvent)
    assert.equal(deniedEvent.input.command, denied, `denied command must pass through: ${denied}`)
  }

  const otherToolEvent = { tool: "read", input: { command: "pytest" } }
  await hooks["execute.before"](otherToolEvent)
  assert.equal(otherToolEvent.input.command, "pytest", "non-shell tool must pass through")
})

console.log(checks.join("\n"))
const failed = checks.filter((line) => line.startsWith("FAIL")).length
console.log(`\n${checks.length - failed}/${checks.length} checks passed`)
process.exit(failed === 0 ? 0 : 1)
