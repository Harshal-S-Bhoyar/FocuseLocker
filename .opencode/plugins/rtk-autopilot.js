// RTK autopilot hook for OpenCode.
//
// README mapping this enforces, per command situation:
//   tests    -> rtk cargo test / pytest / go test / npm test
//   git      -> rtk git status / diff / log / commit / push
//   search   -> rtk ls / tree / grep / rg
//               (excluded on native Windows: those proxies need Unix binaries)
//   services -> rtk docker ps / kubectl
//   quality  -> rtk ruff / eslint / lint / tsc / mypy
//
// All rewrite decisions live in `rtk hook opencode` (src/discover/registry.rs).
// This hook is transport plus discovery hardening, not a second rule table:
// a local table would drift from the Rust registry and could lift a deny.
//
// Two jobs the stock `rtk init -g --opencode` plugin cannot do here:
//   1. Resolve rtk when it was installed by winget. The winget package dir is
//      on the user PATH but absent from rtk's own candidate list, so a stale
//      OpenCode process would otherwise disable the plugin silently.
//   2. Publish that path as RTK_BIN so the global plugin and the spawned shell
//      all run the same binary.
//
// ponytail: no local rewrite table and no tool-output compression. Both exist
// upstream; duplicating them risks disagreeing with the permission verdict.
import { execFile } from "node:child_process"
import { existsSync, readdirSync, readFileSync, statSync } from "node:fs"
import { homedir } from "node:os"
import { basename, delimiter, dirname, isAbsolute, join } from "node:path"
import { fileURLToPath } from "node:url"

const HOOK_TIMEOUT_MS = 3000
const PROBE_TIMEOUT_MS = 3000

let cached = null
let probed = null

function shellExtensions() {
  if (process.platform !== "win32") return [""]
  return (process.env.PATHEXT ?? ".EXE;.CMD;.BAT;.COM").split(";").filter(Boolean)
}

function fileExists(file) {
  try {
    return existsSync(file) && !statSync(file).isDirectory()
  } catch {
    return false
  }
}

function probeDirs(dirs, extensions) {
  for (const dir of dirs) {
    for (const ext of extensions) {
      const full = join(dir, `rtk${ext}`)
      if (fileExists(full)) return full
    }
  }
  return null
}

/** winget unpacks each package into `WinGet\Packages\<id>_<source>_<hash>`. */
function wingetRtkDirs() {
  const root = process.env.LOCALAPPDATA
  if (!root) return []
  const packages = join(root, "Microsoft", "WinGet", "Packages")
  try {
    return readdirSync(packages, { withFileTypes: true })
      .filter((entry) => entry.isDirectory() && entry.name.toLowerCase().startsWith("rtk-ai.rtk_"))
      .map((entry) => join(packages, entry.name))
  } catch {
    return []
  }
}

/** Directories rtk itself probes, plus the winget layout. */
export function candidateRtkDirs() {
  const home = homedir()
  const dirs = [
    join(home, ".local", "bin"),
    join(home, ".cargo", "bin"),
    "/opt/homebrew/bin",
    "/usr/local/bin",
    "/usr/bin",
  ]
  if (process.env.LOCALAPPDATA) dirs.push(join(process.env.LOCALAPPDATA, "cargo", "bin"))
  if (process.env.ProgramFiles) dirs.push(join(process.env.ProgramFiles, "rtk"))
  if (process.env["ProgramFiles(x86)"]) dirs.push(join(process.env["ProgramFiles(x86)"], "rtk"))
  return [...dirs, ...wingetRtkDirs()]
}

function isRtkExecutable(file, extensions) {
  const name = basename(file)
  if (process.platform === "win32") {
    const lower = name.toLowerCase()
    return extensions.some((ext) => lower === `rtk${ext.toLowerCase()}`)
  }
  return extensions.some((ext) => name === `rtk${ext}`)
}

/**
 * Resolves the rtk binary OpenCode's shell will run.
 * Returns the source so the caller only overrides RTK_BIN when PATH missed it.
 */
export function resolveRtk() {
  if (cached && fileExists(cached.bin)) return cached

  const extensions = shellExtensions()
  const onPath = probeDirs((process.env.PATH ?? "").split(delimiter).filter(Boolean), extensions)
  if (onPath) return (cached = { bin: onPath, source: "path" })

  const override = process.env.RTK_BIN
  if (override && isAbsolute(override) && isRtkExecutable(override, extensions) && fileExists(override)) {
    return (cached = { bin: override, source: "env" })
  }

  const found = probeDirs(candidateRtkDirs(), extensions)
  return (cached = found ? { bin: found, source: "candidate" } : null)
}

/** Windows Git ships ls/grep/wc/du/df/ps/find/xargs in `usr\bin`. */
export function candidateGitUnixDirs() {
  if (process.platform !== "win32") return []
  const roots = []
  if (process.env.ProgramFiles) roots.push(join(process.env.ProgramFiles, "Git"))
  if (process.env["ProgramFiles(x86)"]) roots.push(join(process.env["ProgramFiles(x86)"], "Git"))
  if (process.env.LOCALAPPDATA) roots.push(join(process.env.LOCALAPPDATA, "Programs", "Git"))
  for (const dir of (process.env.PATH ?? "").split(delimiter).filter(Boolean)) {
    const base = basename(dir).toLowerCase()
    if (base === "cmd" || base === "bin") roots.push(dirname(dir))
  }
  return [...new Set(roots.map((root) => join(root, "usr", "bin")))]
}

let gitUnixCache
/** Returns the Git Unix-tools dir, or null when this host has no Git for Windows. */
export function resolveGitUnixBin() {
  if (gitUnixCache !== undefined) return gitUnixCache
  const found = candidateGitUnixDirs().find((dir) => fileExists(join(dir, "ls.exe")))
  return (gitUnixCache = found ?? null)
}

/** Appends a directory once, so the shell resolves the same binaries rtk does. */
export function appendDirToPath(env, dir) {
  if (!env || !dir) return
  const isPathKey = (key) => (process.platform === "win32" ? key.toUpperCase() === "PATH" : key === "PATH")
  const key = Object.keys(env).find(isPathKey) ?? Object.keys(process.env).find(isPathKey) ?? "PATH"
  const current = env[key] ?? process.env[key] ?? ""
  if (!current) {
    env[key] = dir
    return
  }
  if (!current.split(delimiter).includes(dir)) env[key] = `${current}${delimiter}${dir}`
}

/** Probes only the subcommand, so a pre-registry rtk disables the hook cleanly. */
export function probeHook(rtkBin) {
  if (probed?.bin === rtkBin) return Promise.resolve(probed.capable)
  return new Promise((resolve) => {
    execFile(
      rtkBin,
      ["hook", "opencode", "--help"],
      { encoding: "utf8", timeout: PROBE_TIMEOUT_MS, windowsHide: true },
      (error) => {
        probed = { bin: rtkBin, capable: !error }
        resolve(!error)
      }
    )
  })
}

/** Returns the rewritten command, or null when rtk declines or anything breaks. */
export function rewriteCommand(rtkBin, command, agent) {
  if (process.env.RTK_DISABLED === "1") return Promise.resolve(null)
  const trimmed = command.trim()
  // Idempotent: the global rtk plugin may already have rewritten this command.
  if (trimmed === "rtk" || trimmed.startsWith("rtk ")) return Promise.resolve(null)

  const argv = ["hook", "opencode"]
  if (agent) argv.push("--agent", agent)
  argv.push(command)

  return new Promise((resolve) => {
    execFile(
      rtkBin,
      argv,
      { encoding: "utf8", timeout: HOOK_TIMEOUT_MS, windowsHide: true },
      (error, stdout) => {
        if (error) return resolve(null)
        let answer
        try {
          answer = JSON.parse(String(stdout ?? "").trim() || "{}")
        } catch {
          return resolve(null)
        }
        const next = typeof answer?.command === "string" ? answer.command.trim() : ""
        resolve(next && next !== command ? next : null)
      }
    )
  })
}

// rtk ls/wc/du/df/ps proxy to Unix binaries. Without Git's usr\bin the
// rewrite turns a working command into "program not found".
const UNIX_PROXY = /^rtk\s+(ls|wc|du|df|ps)\b/i
const SHELL_PREFIX = /^(?:&\s*|sudo\s+|env\s+|command\s+|time\s+|nohup\s+)+/i
const ENV_ASSIGN = /^(?:[A-Za-z_][A-Za-z0-9_]*=[^\s]*\s+)+/
const NESTED_BIN = /^(?:bash|sh|zsh|dash|ksh|pwsh|powershell|cmd)(?:\.exe)?\b/i
const NESTED_FLAG = /(?:^|\s)(?:-[a-z]*c|-command|--command|\/c)\s+([\s\S]+)$/i
const DEFAULT_DENY_PATTERNS = ["rm *", "git push *", "git reset *", "curl *", "wget *"]
const REPO_ROOT = dirname(dirname(dirname(fileURLToPath(import.meta.url))))

function globToRegex(pattern) {
  const escaped = String(pattern).trim().replace(/[.+^${}()|[\]\\]/g, "\\$&")
  return new RegExp(`^${escaped.replace(/\*/g, ".*").replace(/\?/g, ".")}$`, "i")
}

export function loadDenyRules(directory) {
  const dirs = [directory, process.cwd(), REPO_ROOT].filter(Boolean)
  for (const dir of dirs) {
    const configPath = join(dir, "opencode.json")
    if (!existsSync(configPath)) continue
    try {
      const parsed = JSON.parse(readFileSync(configPath, "utf8"))
      const rules = (parsed?.permissions ?? [])
        .filter((rule) => rule?.action === "shell" && rule?.effect === "deny" && typeof rule?.resource === "string")
        .map((rule) => ({ pattern: rule.resource, regex: globToRegex(rule.resource) }))
      if (rules.length > 0) return rules
    } catch {
      // Fall back to next candidate or default deny patterns.
    }
  }
  return DEFAULT_DENY_PATTERNS.map((pattern) => ({ pattern, regex: globToRegex(pattern) }))
}

function splitSegments(command) {
  const parts = []
  let current = ""
  let quote = ""
  for (let i = 0; i < command.length; i += 1) {
    const char = command[i]
    if (quote) {
      current += char
      if (char === "\\" && quote === '"' && i + 1 < command.length) {
        current += command[i + 1]
        i += 1
        continue
      }
      if (char === quote) quote = ""
      continue
    }
    if (char === '"' || char === "'") {
      quote = char
      current += char
      continue
    }
    const pair = command.slice(i, i + 2)
    if (pair === "&&" || pair === "||") {
      parts.push(current)
      current = ""
      i += 1
      continue
    }
    const prev = i > 0 ? command[i - 1] : ""
    if (char === ";" || char === "|" || char === "\n" || (char === "&" && prev !== ">" && prev !== "<")) {
      parts.push(current)
      current = ""
      continue
    }
    current += char
  }
  parts.push(current)
  return parts
}

function stripWrappingQuotes(text) {
  const trimmed = text.trim()
  if (trimmed.length < 2) return trimmed
  const first = trimmed[0]
  if ((first === '"' || first === "'") && trimmed[trimmed.length - 1] === first) {
    return trimmed.slice(1, -1)
  }
  return trimmed
}

function normalizeShellWords(text) {
  const tokens = []
  let current = ""
  let quote = ""
  let hasToken = false
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i]
    if (quote === "'") {
      if (ch === "'") quote = ""
      else current += ch
      continue
    }
    if (quote === '"') {
      if (ch === "\\" && i + 1 < text.length) current += text[++i]
      else if (ch === '"') quote = ""
      else current += ch
      continue
    }
    if (ch === "\\" && i + 1 < text.length) {
      current += text[++i]
      hasToken = true
      continue
    }
    if (ch === '"' || ch === "'") {
      quote = ch
      hasToken = true
      continue
    }
    if (/\s/.test(ch)) {
      if (hasToken) {
        tokens.push(current)
        current = ""
        hasToken = false
      }
      continue
    }
    current += ch
    hasToken = true
  }
  if (hasToken) tokens.push(current)
  return tokens.join(" ")
}

function extractCommandSubstitutions(text) {
  const subs = []
  let quote = ""
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i]
    if (quote === "'") {
      if (ch === "'") quote = ""
      continue
    }
    if (ch === "\\") {
      i += 1
      continue
    }
    if (ch === '"' && !quote) {
      quote = '"'
      continue
    }
    if (ch === '"' && quote === '"') {
      quote = ""
      continue
    }
    if (ch === "'" && !quote) {
      quote = "'"
      continue
    }
    if (ch === "$" && text[i + 1] === "(") {
      let depth = 1
      let innerQuote = ""
      let j = i + 2
      for (; j < text.length && depth > 0; j += 1) {
        const c = text[j]
        if (innerQuote === "'") {
          if (c === "'") innerQuote = ""
          continue
        }
        if (c === "\\") {
          j += 1
          continue
        }
        if (c === '"' || c === "'") {
          innerQuote = innerQuote === c ? "" : innerQuote || c
          continue
        }
        if (!innerQuote) {
          if (c === "(") depth += 1
          else if (c === ")") depth -= 1
        }
      }
      if (depth !== 0) return null
      subs.push(text.slice(i + 2, j - 1))
      i = j - 1
      continue
    }
    if (ch === "`") {
      let j = i + 1
      for (; j < text.length; j += 1) {
        if (text[j] === "\\") {
          j += 1
          continue
        }
        if (text[j] === "`") break
      }
      if (j >= text.length) return null
      subs.push(text.slice(i + 1, j))
      i = j
    }
  }
  return subs
}

export function findDeniedSegment(command, denyRules, depth = 0) {
  if (depth > 3 || typeof command !== "string" || !command.trim()) return null
  for (const segment of splitSegments(command)) {
    const head = segment.trim().replace(ENV_ASSIGN, "").replace(SHELL_PREFIX, "").trim()
    if (!head) continue
    const normalizedHead = normalizeShellWords(head)
    const candidates = normalizedHead.toLowerCase().startsWith("rtk ")
      ? [normalizedHead, normalizedHead.slice(4).trim()]
      : [normalizedHead]
    for (const candidate of candidates) {
      const hit = denyRules.find((rule) => rule.regex.test(candidate))
      if (hit) return { segment: head, pattern: hit.pattern }
    }
    const subs = extractCommandSubstitutions(head)
    if (subs === null) return { segment: head, pattern: "unsupported command substitution" }
    for (const sub of subs) {
      const inner = findDeniedSegment(sub, denyRules, depth + 1)
      if (inner) return inner
    }
    const nested = NESTED_BIN.exec(normalizedHead)
    if (nested) {
      const flag = NESTED_FLAG.exec(head.slice(head.search(/\s/)))
      if (flag) {
        const inner = findDeniedSegment(stripWrappingQuotes(flag[1]), denyRules, depth + 1)
        if (inner) return inner
      }
    }
  }
  return null
}

export function hasUnavailableUnixProxy(command, resolveUnixBin = resolveGitUnixBin) {
  let unixBin
  for (const segment of splitSegments(command)) {
    const match = UNIX_PROXY.exec(segment.trim())
    if (!match) continue
    if (unixBin === undefined) unixBin = resolveUnixBin()
    if (!unixBin || !fileExists(join(unixBin, `${match[1].toLowerCase()}.exe`))) return true
  }
  return false
}

export async function handleTool(rtkBin, tool, input, agent, denyRules = loadDenyRules()) {
  if (!input || typeof input !== "object") return
  const name = String(tool ?? "").toLowerCase()
  if (name !== "bash" && name !== "shell") return
  if (typeof input.command !== "string" || !input.command.trim()) return
  const deniedBefore = findDeniedSegment(input.command, denyRules)
  if (deniedBefore) {
    throw new Error(`Denied shell command segment (${deniedBefore.pattern}): ${deniedBefore.segment}`)
  }
  if (!rtkBin) return
  const next = await rewriteCommand(rtkBin, input.command, agent)
  if (!next) return
  const deniedAfter = findDeniedSegment(next, denyRules)
  if (deniedAfter) {
    throw new Error(`Denied shell command segment (${deniedAfter.pattern}): ${deniedAfter.segment}`)
  }
  if (process.platform === "win32" && hasUnavailableUnixProxy(next)) return
  input.command = next
}

async function activate() {
  const found = resolveRtk()
  if (!found) {
    console.warn("[rtk-autopilot] rtk not found on PATH, RTK_BIN, or known install dirs — hook disabled")
    return null
  }
  if (found.source !== "path") process.env.RTK_BIN = found.bin
  if (!(await probeHook(found.bin))) {
    console.warn(`[rtk-autopilot] ${found.bin} lacks \`rtk hook opencode\` — hook disabled`)
    return null
  }
  return found.bin
}

const RtkAutopilotPlugin = {
  id: "rtk-autopilot",

  // OpenCode 2.x: `{tool, sessionID, agent, messageID, id, input}`.
  async setup(ctx) {
    const denyRules = loadDenyRules(ctx?.location?.directory ?? ctx?.directory)
    const rtkBin = await activate()
    if (rtkBin) {
      const rtkDir = dirname(rtkBin)
      const unixDir = resolveGitUnixBin()

      await ctx?.shell?.hook?.("create.before", (event) => {
        if (!event) return
        if (!event.env) event.env = {}
        appendDirToPath(event.env, rtkDir)
        if (unixDir) appendDirToPath(event.env, unixDir)
      })
    }

    await ctx?.tool?.hook?.("execute.before", (event) =>
      handleTool(rtkBin, event?.tool, event?.input, typeof event?.agent === "string" ? event.agent : undefined, denyRules)
    )
  },

  // OpenCode 1.x (>= 1.18.29): `{tool, sessionID, callID}`.
  async server(ctx) {
    const denyRules = loadDenyRules(ctx?.directory)
    const rtkBin = await activate()
    if (!rtkBin) {
      return {
        "tool.execute.before": (input, output) =>
          handleTool(null, input?.tool, output?.args, undefined, denyRules),
      }
    }
    const rtkDir = dirname(rtkBin)
    const unixDir = resolveGitUnixBin()

    return {
      "shell.env": (_input, output) => {
        if (!output) return
        if (!output.env) output.env = {}
        appendDirToPath(output.env, rtkDir)
        if (unixDir) appendDirToPath(output.env, unixDir)
      },
      "tool.execute.before": (input, output) =>
        handleTool(rtkBin, input?.tool, output?.args, undefined, denyRules),
    }
  },
}

export default RtkAutopilotPlugin
export { RtkAutopilotPlugin }
