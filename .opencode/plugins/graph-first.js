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
import { join } from "node:path"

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
const OVERRIDE = /\bGRAPH_OVERRIDE=1\b/
const GRAPH_PATH = /graphify-out[\\/]/i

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

function isSearchSegment(segment, depth = 0) {
  if (depth > 3) return false
  const head = segment.trim().replace(ENV_ASSIGN, "").replace(SHELL_PREFIX, "").trim()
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

export function isGraphPath(value) {
  return typeof value === "string" && GRAPH_PATH.test(value)
}

function graphAvailable(directory) {
  if (!directory) return false
  return existsSync(join(directory, "graphify-out", "graph.json"))
}

function shouldBlockSearchCommand(command) {
  if (OVERRIDE.test(command)) return false
  return splitSegments(command).some((segment) => {
    if (!isSearchSegment(segment)) return false
    // A search that targets graph data is allowed; merely mentioning
    // graphify-out in another segment must not whitelist the whole command.
    return !isGraphPath(segment)
  })
}

function shouldBlockGrepTool(input) {
  const path = input?.path
  if (isGraphPath(path)) return false
  return true
}

function evaluate(tool, input, directory) {
  const name = String(tool ?? "").toLowerCase()
  if (name === "grep") {
    return shouldBlockGrepTool(input) ? BLOCK_MESSAGE : null
  }
  if (name === "bash" || name === "shell") {
    const command = typeof input?.command === "string" ? input.command : ""
    return shouldBlockSearchCommand(command) ? BLOCK_MESSAGE : null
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
