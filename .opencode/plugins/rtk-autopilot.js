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
import { existsSync, readdirSync, statSync } from "node:fs"
import { homedir } from "node:os"
import { basename, delimiter, dirname, isAbsolute, join } from "node:path"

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
  if (override && isAbsolute(override) && basename(override).toLowerCase().startsWith("rtk") && fileExists(override)) {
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
const UNIX_PROXY = /^rtk (?:ls|wc|du|df|ps)\b/i

async function handleTool(rtkBin, tool, input, agent) {
  if (!input || typeof input !== "object") return
  const name = String(tool ?? "").toLowerCase()
  if (name !== "bash" && name !== "shell") return
  if (typeof input.command !== "string" || !input.command.trim()) return
  const next = await rewriteCommand(rtkBin, input.command, agent)
  if (!next) return
  if (process.platform === "win32" && UNIX_PROXY.test(next) && !resolveGitUnixBin()) return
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
    const rtkBin = await activate()
    if (!rtkBin) return
    const rtkDir = dirname(rtkBin)
    const unixDir = resolveGitUnixBin()

    await ctx?.shell?.hook?.("create.before", (event) => {
      if (!event) return
      if (!event.env) event.env = {}
      appendDirToPath(event.env, rtkDir)
      if (unixDir) appendDirToPath(event.env, unixDir)
    })

    await ctx?.tool?.hook?.("execute.before", (event) =>
      handleTool(rtkBin, event?.tool, event?.input, typeof event?.agent === "string" ? event.agent : undefined)
    )
  },

  // OpenCode 1.x (>= 1.18.29): `{tool, sessionID, callID}`.
  async server() {
    const rtkBin = await activate()
    if (!rtkBin) return {}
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
        handleTool(rtkBin, input?.tool, output?.args),
    }
  },
}

export default RtkAutopilotPlugin
export { RtkAutopilotPlugin }
