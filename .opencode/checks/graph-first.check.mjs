// Self-check for the graph-first hook.
// Run: node .opencode/checks/graph-first.check.mjs
import assert from "node:assert/strict"
import { isGraphPath, isSearchCommand } from "../plugins/graph-first.js"
import plugin from "../plugins/graph-first.js"

const checks = []
const check = async (name, fn) => {
  try {
    await fn()
    checks.push(`PASS  ${name}`)
  } catch (error) {
    checks.push(`FAIL  ${name}: ${error.message}`)
  }
}

const repo = process.cwd()

await check("detects shell search commands", () => {
  for (const command of ["grep -r foo .", "rg pattern", "git grep foo", "Select-String foo", "findstr foo"]) {
    assert.equal(isSearchCommand(command), true, command)
  }
})

await check("detects prefixed and piped search forms", () => {
  const blocked = [
    "Grep -r foo .",
    "grep.exe -r foo .",
    "C:\\tools\\grep.exe -r foo .",
    "& grep -r foo .",
    "sudo grep foo",
    "env grep foo",
    "env FOO=bar grep foo app/src",
    "sudo env FOO=bar time rg foo",
    "command grep foo",
    "git -C app grep foo",
    "git --no-pager grep foo",
    "rg foo | head",
    "Get-ChildItem -Recurse | Select-String foo",
    "ls -la | grep kt",
    'echo "[graphify] graph available" && grep -r foo .',
    "git status && rg foo",
    "npm test; grep foo",
  ]
  for (const command of blocked) {
    assert.equal(isSearchCommand(command), true, command)
  }
})

await check("detects nested shells, xargs, find and rtk wrappers", () => {
  const blocked = [
    'bash -c "grep -r foo ."',
    "sh -c 'grep -r foo .'",
    'pwsh -NoProfile -Command "Select-String foo"',
    'powershell -c "dir | findstr foo"',
    'cmd /c "findstr foo"',
    "xargs grep foo",
    "xargs -0 grep -l foo",
    "xargs -n 1 rg foo",
    "find . -name '*.kt'",
    "C:\\tools\\find.exe . -name '*.kt'",
    "find . -name '*.kt' -exec grep -l foo {} \\;",
    "rtk grep foo",
    "rtk rg foo",
    "rtk find . -name '*.kt'",
  ]
  for (const command of blocked) {
    assert.equal(isSearchCommand(command), true, command)
  }
})

await check("ignores non-search commands", () => {
  const allowed = [
    "git status",
    "git log --grep=fix",
    "npm test",
    "echo hi",
    "cat README.md",
    "FOO=bar npm test",
    "env FOO=bar npm test",
    'git commit -m "fix; grep"',
    'echo "a && grep"',
    "rtk ls -la",
    "rtk read README.md",
    'bash -c "git status"',
    'pwsh -Command "Get-ChildItem"',
  ]
  for (const command of allowed) {
    assert.equal(isSearchCommand(command), false, command)
  }
})

await check("detects graph data paths", () => {
  assert.equal(isGraphPath("graphify-out/graph.json"), true)
  assert.equal(isGraphPath("graphify-out\\GRAPH_REPORT.md"), true)
  assert.equal(isGraphPath("graphify-out"), true)
  assert.equal(isGraphPath("graphify-out/../app/src"), false)
  assert.equal(isGraphPath("app/src/main"), false)
})

// V2 hooks throw synchronously, which assert.rejects does not treat as a rejection.
async function expectBlock(fn, pattern) {
  try {
    await fn()
  } catch (error) {
    assert.match(error.message, pattern)
    return
  }
  assert.fail("expected the call to be blocked")
}

async function withGraphEnforce(value, fn) {
  const hadKey = Object.prototype.hasOwnProperty.call(process.env, "GRAPH_ENFORCE")
  const saved = process.env.GRAPH_ENFORCE
  if (value === undefined) delete process.env.GRAPH_ENFORCE
  else process.env.GRAPH_ENFORCE = value
  try {
    return await fn()
  } finally {
    if (hadKey) process.env.GRAPH_ENFORCE = saved
    else delete process.env.GRAPH_ENFORCE
  }
}

async function hooksFor(directory, env = {}) {
  return withGraphEnforce(env.GRAPH_ENFORCE, async () => {
    const hooks = {}
    await plugin.setup({
      location: { directory },
      tool: { hook: async (name, fn) => void (hooks[name] = fn) },
    })
    return hooks["execute.before"]
  })
}

await check("blocks the grep tool", async () => {
  const before = await hooksFor(repo)
  assert.ok(before, "hook not registered")
  await expectBlock(() => before({ tool: "grep", input: { pattern: "foo" } }), /Graph-first rule/)
})

await check("blocks shell search", async () => {
  const before = await hooksFor(repo)
  await expectBlock(() => before({ tool: "bash", input: { command: "grep -r foo ." } }), /Graph-first rule/)
})

await check("allows the documented override", async () => {
  const before = await hooksFor(repo)
  await before({ tool: "bash", input: { command: "GRAPH_OVERRIDE=1 grep -r foo ." } })
  // PowerShell form: `$env:GRAPH_OVERRIDE=1; <cmd>` is the only valid spelling on Windows.
  await before({ tool: "bash", input: { command: "$env:GRAPH_OVERRIDE=1; Select-String foo" } })
  await before({ tool: "bash", input: { command: 'bash -c "GRAPH_OVERRIDE=1 grep -r foo app/src"' } })
  await expectBlock(() => before({ tool: "bash", input: { command: 'bash -c "grep \"GRAPH_OVERRIDE=1\" app/src"' } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: 'grep "GRAPH_OVERRIDE=1" app/src' } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: "rg foo GRAPH_OVERRIDE=1" } }), /Graph-first rule/)
})

await check("graphify's echo prefix does not whitelist the real command", async () => {
  const before = await hooksFor(repo)
  const prefixed =
    'echo "[graphify] Knowledge graph available. Read graphify-out/GRAPH_REPORT.md before searching." && grep -r foo .'
  await expectBlock(() => before({ tool: "bash", input: { command: prefixed } }), /Graph-first rule/)
  const safe = 'echo "[graphify] Read graphify-out/GRAPH_REPORT.md." && git status'
  await before({ tool: "bash", input: { command: safe } })
})

await check("allows reads under graphify-out", async () => {
  const before = await hooksFor(repo)
  await before({ tool: "grep", input: { pattern: "foo", path: "graphify-out/graph.json" } })
  await before({ tool: "bash", input: { command: "grep foo graphify-out/graph.json" } })
  await before({ tool: "bash", input: { command: "find -P graphify-out -name '*.json'" } })
  await before({ tool: "bash", input: { command: "grep --regexp=foo graphify-out/graph.json" } })
  await before({ tool: "bash", input: { command: "grep -efoo graphify-out/graph.json" } })
  await before({ tool: "bash", input: { command: "grep -e foo graphify-out/graph.json" } })
  await before({ tool: "bash", input: { command: "grep -c foo graphify-out/graph.json" } })
  await before({ tool: "bash", input: { command: "grep -C 2 foo graphify-out/graph.json" } })
  await before({ tool: "bash", input: { command: "rg --files graphify-out/" } })
  await before({ tool: "bash", input: { command: "git -C graphify-out grep foo ." } })
  await before({ tool: "bash", input: { command: "git -C graphify-out grep --no-index foo graph.json" } })
  await before({ tool: "bash", input: { command: 'bash -c "rg foo graphify-out/graph.json"' } })
  await expectBlock(() => before({ tool: "bash", input: { command: "find -P app/src -name '*.kt'" } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: "grep --regexp=foo app/src" } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: "grep -c foo app/src" } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: "rg --files app/src" } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: "rg --files" } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: "git -C .. grep foo graphify-out/graph.json" } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: "git -C app grep foo ." } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "grep", input: { pattern: "foo", path: "graphify-out/../app/src" } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: "grep foo graphify-out/../app/src" } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: "grep foo graphify-out/graph.json app/src" } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: 'bash -c "grep foo graphify-out/../app/src"' } }), /Graph-first rule/)
})

await check("leaves non-search tools and commands alone", async () => {
  const before = await hooksFor(repo)
  await before({ tool: "read", input: { filePath: "README.md" } })
  await before({ tool: "bash", input: { command: "git status" } })
  await before({ tool: "glob", input: { pattern: "**/*.kt" } })
})

await check("stays off when the graph index is missing", async () => {
  const before = await hooksFor("C:\\definitely-not-a-repo")
  assert.equal(before, undefined)
})

await check("stays off with GRAPH_ENFORCE=off", async () => {
  const before = await hooksFor(repo, { GRAPH_ENFORCE: "off" })
  assert.equal(before, undefined)
})

await check("V1 server() blocks the same calls", async () => {
  const hooks = await withGraphEnforce(undefined, () => plugin.server({ directory: repo }))
  await assert.rejects(
    () => hooks["tool.execute.before"]({ tool: "bash" }, { args: { command: "rg foo" } }),
    /Graph-first rule/
  )
  await hooks["tool.execute.before"]({ tool: "bash" }, { args: { command: "git log" } })
})

await check("blocks rtk-wrapped search in both hook orders", async () => {
  const before = await hooksFor(repo)
  await expectBlock(() => before({ tool: "bash", input: { command: "rtk rg foo" } }), /Graph-first rule/)
  await expectBlock(() => before({ tool: "bash", input: { command: "rg foo" } }), /Graph-first rule/)
})

console.log(checks.join("\n"))
const failed = checks.filter((line) => line.startsWith("FAIL")).length
console.log(`\n${checks.length - failed}/${checks.length} checks passed`)
process.exit(failed === 0 ? 0 : 1)
