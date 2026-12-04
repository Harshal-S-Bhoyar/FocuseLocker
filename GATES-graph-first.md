# Gates: graph-first enforcement hook

Scope: block content *and* filename search in OpenCode, redirect content
search to code-review-graph MCP or graphify-out, redirect filename search to
the `glob` tool.

- [x] G1: OpenCode discovers the hook
  CHECK: opencode plugin list
  EXPECT: `graph-first` listed with the project path
  EVIDENCE: `graph-first  local  ...\.opencode\plugins\graph-first.js`

- [x] G2: `grep` tool is blocked
  CHECK: node .opencode/checks/graph-first.check.mjs
  EXPECT: `PASS  blocks the grep tool`
  EVIDENCE: 14/14 checks passed, exit 0.

- [x] G3: shell content search is blocked, including prefixed forms
  CHECK: same check + probe matrix
  EXPECT: every search form BLOCK, every non-search PASS
  EVIDENCE: covers bare, pathed (`C:\tools\grep.exe`), `&`, `sudo`, `env`,
  `command`, `git -C x grep`, `git --no-pager grep`.

- [x] G4: compound commands are segmented
  CHECK: same check
  EXPECT: `cmd | grep`, `cmd && grep`, `cmd; grep`, `cmd || grep` all block
  EVIDENCE: quote-aware `splitSegments` splits on `&&`, `||`, `;`, `|`,
  newline. `git commit -m "fix; grep"` and `echo "a && grep"` stay allowed.

- [x] G5: graphify's echo prefix does not whitelist the real command
  CHECK: same check
  EXPECT: `PASS  graphify's echo prefix does not whitelist the real command`
  EVIDENCE: exemption is per segment, not per command string.

- [x] G6: nested shells are inspected
  CHECK: same check
  EXPECT: `PASS  detects nested shells, xargs, find and rtk wrappers`
  EVIDENCE: `bash -c "grep …"`, `sh -c`, `pwsh -NoProfile -Command`,
  `powershell -c`, `cmd /c` all recurse into the inner command. Depth cap 3.
  Live: `bash -c "grep -r foo app/src/main"` was blocked.

- [x] G7: `xargs` is inspected
  CHECK: same check
  EXPECT: same PASS line
  EVIDENCE: `xargs grep foo`, `xargs -0 grep -l foo`, `xargs -n 1 rg foo`
  all block. Live: `xargs grep foo` was blocked.

- [x] G8: filename search is blocked and redirected to `glob`
  CHECK: same check
  EXPECT: `find . -name '*.kt'` blocks
  EVIDENCE: `find`, `C:\tools\find.exe`, and `find … -exec grep` all block.
  Live: `find . -name "*.kt" -not -path "./build/*"` was blocked with
  "Filenames: use the glob tool." `git log --grep=fix` still passes.

- [x] G9: `rtk` wrappers cannot hide a search
  CHECK: same check
  EXPECT: `rtk grep`, `rtk rg`, `rtk find` block
  EVIDENCE: `RTK_SEARCH` matched before the head check. Live: `rtk grep foo`
  was blocked.

- [x] G10: override works on both shells
  CHECK: same check
  EXPECT: `PASS  allows the documented override`
  EVIDENCE: `GRAPH_OVERRIDE=1 grep -r foo .` and
  `$env:GRAPH_OVERRIDE=1; Select-String foo` both pass. `=0` does not.
  Live: `$env:GRAPH_OVERRIDE=1; Select-String …` ran.

- [x] G11: graph data reads are exempt
  CHECK: same check
  EXPECT: `PASS  allows reads under graphify-out`
  EVIDENCE: `grep` with `path: graphify-out/graph.json` passes.

- [x] G12: non-search calls are untouched
  CHECK: same check
  EXPECT: `PASS  leaves non-search tools and commands alone`
  EVIDENCE: `read`, `glob`, `git status`, `rtk ls`, `rtk read`,
  `bash -c "git status"` pass through.

- [x] G13: enforcement self-disables safely
  CHECK: same check
  EXPECT: two PASS lines for missing index and `GRAPH_ENFORCE=off`
  EVIDENCE: no `graphify-out/graph.json` -> hook not registered.
  `GRAPH_ENFORCE=off` -> hook not registered.

- [x] G14: V1 and V2 hook shapes both block
  CHECK: same check
  EXPECT: `PASS  V1 server() blocks the same calls`
  EVIDENCE: V2 `setup()` and V1 `server()` share `isSearchText()`.

- [x] G15: live block inside a running OpenCode session
  CHECK: real tool calls after restart
  EXPECT: rejection with "Graph-first rule"
  EVIDENCE: `grep` tool, `grep -rn`, `Select-String`, `git grep`, `find`,
  `bash -c "grep"`, `xargs grep`, `rtk grep` all rejected live.
  Plugin hot-reloads: every edit appeared on the next call without restart.

## Known ceilings

- Aliases and shell functions are invisible to string matching.
- Nesting deeper than 3 levels is not followed.
- `rtk bypass grep …` runs raw on purpose; it is an explicit escape hatch.
- `glob`, `list`, `read` tools stay allowed: they are the sanctioned path.
- `graphify` CLI is not installed. Enforcement points to graphify-out files.
