// Self-check for the RTK autopilot hook. Run: node .opencode/checks/rtk-autopilot.check.mjs
// Fails if discovery, PATH injection, or the README rewrite cases regress.
import assert from "node:assert/strict"
import { execFileSync } from "node:child_process"
import { existsSync, mkdtempSync, rmSync, writeFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { delimiter, dirname, isAbsolute, join } from "node:path"
import { pathToFileURL } from "node:url"
import plugin, {
  appendDirToPath,
  candidateGitUnixDirs,
  candidateRtkDirs,
  handleTool,
  hasUnavailableUnixProxy,
  loadDenyRules,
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

  const initialKey = process.platform === "win32" ? "Path" : "PATH"
  const shellEvent = { env: { [initialKey]: process.env.Path ?? process.env.PATH ?? "" } }
  hooks["create.before"](shellEvent)
  const pathKey = Object.keys(shellEvent.env).find((key) =>
    process.platform === "win32" ? key.toUpperCase() === "PATH" : key === "PATH"
  )
  assert.ok(pathKey, "no PATH key written")
  assert.ok(shellEvent.env[pathKey].includes(dirname(found.bin)), "rtk dir not on shell PATH")
  const unixBin = resolveGitUnixBin()
  if (unixBin) assert.ok(shellEvent.env[pathKey].includes(unixBin), "git unix dir not on shell PATH")

  const testEvent = { tool: "bash", input: { command: "pytest" } }
  await hooks["execute.before"](testEvent)
  assert.equal(testEvent.input.command, "rtk pytest")

  for (const denied of ["rm -rf build", "git push origin main", "curl https://example.com"]) {
    const deniedEvent = { tool: "bash", input: { command: denied } }
    await assert.rejects(() => hooks["execute.before"](deniedEvent), /Denied shell command segment/)
    assert.equal(deniedEvent.input.command, denied, `denied command must not rewrite: ${denied}`)
  }

  const marker = join(tmpdir(), `rtk-deny-marker-${process.pid}.tmp`)
  writeFileSync(marker, "keep")
  try {
    for (const compound of [
      `git status && rm -f "${marker}"`,
      `rtk git status && rm -f "${marker}"`,
      "rtk git status; git push origin main",
      "git status | curl https://example.com",
      'rtk git status && bash -c "git reset --hard"',
    ]) {
      const compoundEvent = { tool: "bash", input: { command: compound } }
      await assert.rejects(() => hooks["execute.before"](compoundEvent), /Denied shell command segment/, compound)
    }
    assert.equal(existsSync(marker), true, "harmless temp marker must survive blocked compound command")
  } finally {
    rmSync(marker, { force: true })
  }

  const otherToolEvent = { tool: "read", input: { command: "pytest" } }
  await hooks["execute.before"](otherToolEvent)
  assert.equal(otherToolEvent.input.command, "pytest", "non-shell tool must pass through")
})

await check("RTK_BIN override rejects non-exact names and falls back to candidates", () => {
  const dir = mkdtempSync(join(tmpdir(), "rtk-override-"))
  try {
    const ext = process.platform === "win32" ? ".exe" : ""
    const badBin = join(dir, `rtk-evil${ext}`)
    const goodBin = join(dir, `rtk${ext}`)
    writeFileSync(badBin, "")
    writeFileSync(goodBin, "")
    const modUrl = pathToFileURL(join(process.cwd(), ".opencode", "plugins", "rtk-autopilot.js")).href
    const runResolve = (rtkBin) =>
      JSON.parse(
        execFileSync(
          process.execPath,
          ["--input-type=module", "-e", `import { resolveRtk } from ${JSON.stringify(modUrl)}; console.log(JSON.stringify(resolveRtk()))`],
          { encoding: "utf8", env: { ...process.env, PATH: "", Path: "", RTK_BIN: rtkBin } }
        ).trim()
      )
    const rejected = runResolve(badBin)
    assert.notEqual(rejected?.bin, badBin, "non-exact RTK_BIN must be rejected")
    if (rejected) assert.equal(rejected.source, "candidate")
    const accepted = runResolve(goodBin)
    assert.deepEqual(accepted, { bin: goodBin, source: "env" })
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

await check("hasUnavailableUnixProxy inspects all segments in compound commands", () => {
  const dir = mkdtempSync(join(tmpdir(), "rtk-unix-"))
  try {
    writeFileSync(join(dir, "ls.exe"), "")
    assert.equal(hasUnavailableUnixProxy("rtk git status && rtk ls -la", () => null), true)
    assert.equal(hasUnavailableUnixProxy("rtk ls -la | rtk wc -l", () => dir), true)
    assert.equal(hasUnavailableUnixProxy("rtk git status && rtk ls -la", () => dir), false)
    assert.equal(hasUnavailableUnixProxy("echo 'a && rtk ls'", () => null), false)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

await check("denies quoted/escaped executables, combined nested-shell flags, and double-quoted substitutions", async () => {
  const rules = loadDenyRules(process.cwd())
  const blocked = [
    '"rm" -f marker',
    "'rm' -f marker",
    "\\rm -f marker",
    "r\\m -f marker",
    '"git" push origin main',
    'bash -lc "rm -rf build"',
    'sh -ec "rm -rf build"',
    'echo "$(rm -rf build)"',
    'echo "`git push origin main`"',
  ]
  for (const command of blocked) {
    const noRtkEvent = { command }
    await assert.rejects(() => handleTool(null, "bash", noRtkEvent, undefined, rules), /Denied shell command segment/, command)
    assert.equal(noRtkEvent.command, command)
    const rtkEvent = { command }
    await assert.rejects(() => handleTool(found.bin, "bash", rtkEvent, undefined, rules), /Denied shell command segment/, command)
    assert.equal(rtkEvent.command, command)
  }

  for (const command of [
    'echo "rm -f marker"',
    "bash -lc 'git status'",
    "sh -ec 'git status'",
    "echo '$(rm -rf build)'",
    "echo '`rm -rf build`'",
  ]) {
    await handleTool(null, "bash", { command }, undefined, rules)
  }
})

console.log(checks.join("\n"))
const failed = checks.filter((line) => line.startsWith("FAIL")).length
console.log(`\n${checks.length - failed}/${checks.length} checks passed`)
process.exit(failed === 0 ? 0 : 1)
