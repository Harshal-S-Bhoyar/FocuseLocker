// Graph-first enforcement hook for OpenCode.
//
// Blocks content search and redirects to the project knowledge graphs:
//   - code-review-graph MCP: semantic_search_nodes, query_graph,
//     get_impact_radius, get_review_context, get_affected_flows
//   - graphify-out/graph.json + graphify-out/GRAPH_REPORT.md
//
// Also blocks shell `find` (filename search) and points at the `glob` tool.
// The `glob`, `list` and `read` tools stay allowed: they are the sanctioned
// path, and a graph cannot answer "which files match this name".
//
// Escape hatch: prefix a shell command with GRAPH_OVERRIDE=1.
// Session kill switch: set GRAPH_ENFORCE=off before starting OpenCode.
//
// ponytail: string matching, not shell parsing. Covered: bare/pathed binary,
// `sudo`/`env`/`&` prefixes, `VAR=x` assignments, `cmd | grep`,
// `bash -c "..."`, `xargs grep`, `rtk grep`, `git -C x grep`.
// Still slips: aliases, shell functions, and exotic nesting past depth 3.
// Upgrade path: shell lexer if abuse shows up in practice.
import { existsSync } from "node:fs"
import { isAbsolute, join, relative, resolve } from "node:path"

const SEARCH_NAMES = "(grep|rg|ag|ack|ripgrep|findstr|select-string|sls)"
const PATH_PREFIX = "(?:[A-Za-z]:)?(?:[^\\s]*[\\\\/])?"
const SEARCH_COMMANDS = new RegExp(`^${PATH_PREFIX}${SEARCH_NAMES}\\b`, "i")
// Filename search: the graph cannot answer it, the glob tool can.
const FIND_COMMAND = new RegExp(`^${PATH_PREFIX}find(?:\\.exe)?\\b`, "i")
// rtk wrappers would otherwise hide the search behind an `rtk` head.
const RTK_SEARCH = /^rtk\s+(?:grep|rg|find)\b/i
const GIT_GREP = /^git\s+(?:-C\s+\S+\s+|--\S+\s+)*grep\b/i
const SHELL_PREFIX = /^(?:&\s*|sudo\s+|env\s+|command\s+|time\s+|nohup\s+)+/i
const ENV_ASSIGN = /^(?:[A-Za-z_][A-Za-z0-9_]*=[^\s]*\s+)+/
// `bash -c "..."`, `pwsh -NoProfile -Command "..."`, `cmd /c ...`, `xargs grep`.
const NESTED_BIN = /^(?:bash|sh|zsh|dash|ksh|pwsh|powershell|cmd)(?:\.exe)?\b/i
const NESTED_FLAG = /(?:^|\s)(?:-c|-command|--command|\/c)\s+([\s\S]+)$/i
const XARGS = /^xargs\b([\s\S]*)$/i
const PS_OVERRIDE = /^\$env:GRAPH_OVERRIDE\s*=\s*(?:1|'1'|"1")\s*$/i
const BASH_OVERRIDE_ASSIGN = /^GRAPH_OVERRIDE=(?:1|'1'|"1")$/

const BLOCK_MESSAGE = [
  "Graph-first rule: content and filename search are blocked in this repo.",
  "Content: code-review-graph MCP (semantic_search_nodes, query_graph, get_impact_radius, get_review_context) or graphify-out/.",
  "Filenames: use the glob tool.",
  "Override one command: bash `GRAPH_OVERRIDE=1 <cmd>`, PowerShell `$env:GRAPH_OVERRIDE=1; <cmd>`.",
].join(" ")

// Splits on &&, ||, ;, |, newline, ignoring separators inside quotes.
// Needed because the graphify plugin prepends `echo "..." && <cmd>`.
export function splitSegments(command) {
  const parts = []
  let current = ""
  let quote = ""
  for (let i = 0; i < command.length; i += 1) {
    const char = command[i]
    if (quote) {
      current += char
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
    if (char === ";" || char === "|" || char === "\n") {
      parts.push(current)
      current = ""
      continue
    }
    current += char
  }
  parts.push(current)
  return parts
}

function stripQuotes(text) {
  const trimmed = text.trim()
  if (trimmed.length < 2) return trimmed
  const first = trimmed[0]
  const last = trimmed[trimmed.length - 1]
  if ((first === '"' || first === "'") && last === first) return trimmed.slice(1, -1)
  return trimmed
}

/** Drops xargs flags (`-0`, `-n 1`) so the wrapped command becomes the head. */
function stripXargsFlags(text) {
  let rest = text.trim()
  for (;;) {
    const next = rest.replace(/^(?:-\S+|\d+)\s+/, "")
    if (next === rest) return rest
    rest = next
  }
}

function isSearchText(text, depth = 0) {
  if (depth > 3) return false
  return splitSegments(text).some((segment) => isSearchSegment(segment, depth))
}

function stripCommandPrefixes(segment) {
  let head = segment.trim()
  for (;;) {
    const next = head.replace(ENV_ASSIGN, "").replace(SHELL_PREFIX, "").trim()
    if (next === head) return head
    head = next
  }
}

function isSearchSegment(segment, depth = 0) {
  if (depth > 3) return false
  const head = stripCommandPrefixes(segment)
  if (!head) return false
  if (RTK_SEARCH.test(head)) return true
  if (FIND_COMMAND.test(head)) return true
  if (SEARCH_COMMANDS.test(head) || GIT_GREP.test(head)) return true

  const nested = NESTED_BIN.exec(head)
  if (nested) {
    const flag = NESTED_FLAG.exec(head.slice(nested[0].length))
    if (flag) return isSearchText(stripQuotes(flag[1]), depth + 1)
  }

  const xargs = XARGS.exec(head)
  if (xargs) return isSearchText(stripQuotes(stripXargsFlags(xargs[1])), depth + 1)

  return false
}

export function isSearchCommand(command) {
  const trimmed = String(command ?? "").trim()
  if (!trimmed) return false
  return isSearchText(trimmed)
}

export function isGraphPath(value, directory = process.cwd(), baseDir = directory) {
  if (typeof value !== "string" || !value.trim()) return false
  const graphRoot = resolve(directory, "graphify-out")
  const target = resolve(baseDir, value.trim())
  const rel = relative(graphRoot, target)
  return rel === "" || (!rel.startsWith("..") && !isAbsolute(rel))
}

function graphAvailable(directory) {
  if (!directory) return false
  return existsSync(join(directory, "graphify-out", "graph.json"))
}

function hasSegmentOverride(segment) {
  let rest = segment.trim()
  if (PS_OVERRIDE.test(rest)) return true
  for (;;) {
    if (!rest) return false
    const envMatch = /^([A-Za-z_][A-Za-z0-9_]*=[^\s]*)\s+/.exec(rest)
    if (envMatch) {
      if (BASH_OVERRIDE_ASSIGN.test(envMatch[1])) return true
      rest = rest.slice(envMatch[0].length).trimStart()
      continue
    }
    const prefixMatch = SHELL_PREFIX.exec(rest)
    if (prefixMatch) {
      rest = rest.slice(prefixMatch[0].length).trimStart()
      continue
    }
    return false
  }
}

function hasExplicitOverride(command) {
  return splitSegments(command).some(hasSegmentOverride)
}

function tokenizeArgs(text) {
  const tokens = []
  let current = ""
  let quote = ""
  let hasToken = false
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i]
    if (quote) {
      if (ch === quote) quote = ""
      else current += ch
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
  return tokens
}

const VALUE_FLAGS = new Set([
  "-e", "--regexp", "-f", "--file", "-m", "--max-count",
  "-A", "--after-context", "-B", "--before-context", "-C", "--context",
  "-g", "--glob", "-t", "--type", "--type-not",
  "--include", "--exclude", "--exclude-dir", "-d", "--directories", "--devices",
  "-pattern", "-context", "-encoding",
])
const PATTERN_FLAGS = new Set(["-e", "--regexp", "-f", "--file", "-pattern"])

function gitEffectiveDir(gitPrefix, directory) {
  let effective = directory
  const tokens = tokenizeArgs(gitPrefix)
  for (let i = 0; i < tokens.length - 1; i += 1) {
    if (tokens[i] === "-C") effective = resolve(effective, tokens[++i])
  }
  return effective
}

function extractSearchTargets(head, directory = process.cwd()) {
  const normalized = RTK_SEARCH.test(head) ? head.replace(/^rtk\s+/i, "") : head
  if (FIND_COMMAND.test(normalized)) {
    const tokens = tokenizeArgs(normalized).slice(1)
    const targets = []
    for (const tok of tokens) {
      if (targets.length === 0 && (tok === "-H" || tok === "-L" || tok === "-P")) continue
      if (tok.startsWith("-") || tok === "(" || tok === "!") break
      targets.push(tok)
    }
    return { targets, baseDir: directory }
  }

  let rest = normalized
  let baseDir = directory
  const gitMatch = GIT_GREP.exec(normalized)
  if (gitMatch) {
    rest = normalized.slice(gitMatch[0].length)
    baseDir = gitEffectiveDir(gitMatch[0], directory)
  } else {
    const cmdMatch = SEARCH_COMMANDS.exec(normalized)
    if (!cmdMatch) return { targets: [], baseDir: directory }
    rest = normalized.slice(cmdMatch[0].length)
  }

  const tokens = tokenizeArgs(rest)
  const targets = []
  let hasPattern = false
  let afterDoubleDash = false
  for (let i = 0; i < tokens.length; i += 1) {
    const tok = tokens[i]
    if (!afterDoubleDash && tok === "--") {
      afterDoubleDash = true
      continue
    }
    if (!afterDoubleDash && tok.startsWith("-")) {
      const lower = tok.toLowerCase()
      if (lower === "-path" && i + 1 < tokens.length) {
        targets.push(tokens[++i])
        continue
      }
      if (lower.startsWith("--path=")) {
        targets.push(tok.slice(7))
        continue
      }
      if (lower === "--files") {
        hasPattern = true
        continue
      }
      if (
        lower.startsWith("--regexp=") ||
        lower.startsWith("--file=") ||
        lower.startsWith("-pattern=") ||
        /^-[ef].+/.test(tok)
      ) {
        hasPattern = true
        continue
      }
      const flagKey = /^-[a-zA-Z]$/.test(tok) ? tok : lower
      if (VALUE_FLAGS.has(flagKey)) {
        if (PATTERN_FLAGS.has(flagKey)) hasPattern = true
        i += 1
      }
      continue
    }
    if (!hasPattern) hasPattern = true
    else targets.push(tok)
  }
  return { targets, baseDir }
}

function isBlockedSearchSegment(segment, directory, depth = 0) {
  if (depth > 3) return false
  const head = stripCommandPrefixes(segment)
  if (!head) return false

  const nested = NESTED_BIN.exec(head)
  if (nested) {
    const flag = NESTED_FLAG.exec(head.slice(nested[0].length))
    if (flag) {
      const innerCommand = stripQuotes(flag[1])
      if (hasExplicitOverride(innerCommand)) return false
      return splitSegments(innerCommand).some((inner) =>
        isBlockedSearchSegment(inner, directory, depth + 1)
      )
    }
  }

  const xargs = XARGS.exec(head)
  if (xargs) {
    return splitSegments(stripQuotes(stripXargsFlags(xargs[1]))).some((inner) =>
      isBlockedSearchSegment(inner, directory, depth + 1)
    )
  }

  if (!RTK_SEARCH.test(head) && !FIND_COMMAND.test(head) && !SEARCH_COMMANDS.test(head) && !GIT_GREP.test(head)) {
    return false
  }
  const { targets, baseDir } = extractSearchTargets(head, directory)
  return targets.length === 0 || !targets.every((target) => isGraphPath(target, directory, baseDir))
}

function shouldBlockSearchCommand(command, directory) {
  if (hasExplicitOverride(command)) return false
  return splitSegments(command).some((segment) => isBlockedSearchSegment(segment, directory))
}

function shouldBlockGrepTool(input, directory) {
  return !isGraphPath(input?.path, directory)
}

function evaluate(tool, input, directory) {
  const name = String(tool ?? "").toLowerCase()
  if (name === "grep") {
    return shouldBlockGrepTool(input, directory) ? BLOCK_MESSAGE : null
  }
  if (name === "bash" || name === "shell") {
    const command = typeof input?.command === "string" ? input.command : ""
    return shouldBlockSearchCommand(command, directory) ? BLOCK_MESSAGE : null
  }
  return null
}

const GraphFirstPlugin = {
  id: "graph-first",

  // OpenCode 2.x.
  async setup(ctx) {
    if (process.env.GRAPH_ENFORCE === "off") return
    const directory = ctx?.location?.directory ?? ctx?.directory ?? process.cwd()
    if (!graphAvailable(directory)) {
      console.warn(`[graph-first] no graphify-out/graph.json under ${directory} — enforcement off`)
      return
    }

    // Async so a block is a rejected promise, not a sync throw.
    await ctx?.tool?.hook?.("execute.before", async (event) => {
      const block = evaluate(event?.tool, event?.input, directory)
      if (block) throw new Error(block)
    })
  },

  // OpenCode 1.x.
  async server(ctx) {
    if (process.env.GRAPH_ENFORCE === "off") return {}
    const directory = ctx?.directory ?? process.cwd()
    if (!graphAvailable(directory)) return {}

    return {
      "tool.execute.before": async (input, output) => {
        const block = evaluate(input?.tool, output?.args, directory)
        if (block) throw new Error(block)
      },
    }
  },
}

export default GraphFirstPlugin
export { GraphFirstPlugin }
