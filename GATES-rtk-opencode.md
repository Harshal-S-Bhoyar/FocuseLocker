# Gates: RTK for OpenCode + project autopilot hook

Scope: install RTK per its README OpenCode path, then add a project hook that
runs the right rtk command per situation without breaking permission verdicts.

- [x] G1: RTK binary is installed and resolvable
  CHECK: winget list rtk-ai.rtk; rtk --version
  EXPECT: 1.2.1 installed; `rtk 1.2.1`
  EVIDENCE: winget reports `rtk 1.2.1`. Binary at
  `%LOCALAPPDATA%\Microsoft\WinGet\Packages\rtk-ai.rtk_Microsoft.Winget.Source_8wekyb3d8bbwe\rtk.exe`.
  That package dir is already in the user PATH; a restarted OpenCode inherits it.

- [x] G2: OpenCode plugin installed per README (`rtk init -g --opencode`)
  CHECK: rtk init --show
  EXPECT: `[ok] OpenCode: plugin installed`
  EVIDENCE: `~/.config/opencode/plugins/rtk.ts` created (331 lines). Claude Code
  settings.json was intentionally left unpatched (`--no-patch`), so
  `[warn] settings.json: PreToolUse hook missing` is expected and unrelated.

- [x] G3: Project hook resolves the winget install and wires both hook APIs
  CHECK: node .opencode/checks/rtk-autopilot.check.mjs
  EXPECT: 16/16 checks passed
  EVIDENCE: 16/16 passed, exit 0. Covers PATH discovery, winget dir, PATH
  injection idempotency, Git usr\bin discovery, setup() shell.env +
  execute.before wiring, and non-shell tool pass-through.

- [x] G4: README use cases rewrite; deny rules still pass through
  CHECK: rtk hook opencode "git status"; rtk hook opencode "rm -rf build"
  EXPECT: `{"command":"rtk git status"}`; `{}`
  EVIDENCE: git status/diff/log rewrite after adding `rtk git status*`,
  `rtk git diff*`, `rtk git log*` allow mirrors. `rm -rf build`,
  `git push origin main`, `git reset --hard`, `curl` all return `{}`, so the
  original deny verdict stands.

- [x] G5: Search commands are excluded so the graph hook owns them
  CHECK: rtk hook check "grep -r foo ."; rtk hook check "find . -name '*.kt'"
  EXPECT: `No rewrite for: ...`
  EVIDENCE: `[hooks] exclude_commands` is now
  `["grep", "rg", "find", "tree", "wget"]`. grep/rg/find must not be rewritten
  or the search hides behind an `rtk` head and escapes graph-first.
  tree/wget have no binary here (tree.com rejects Unix flags).

- [x] G6: Rewritten commands actually compress
  CHECK: rtk git status; rtk gain --history
  EXPECT: compact status; nonzero savings
  EVIDENCE: `rtk git status` printed the compact one-line-per-file form.
  `rtk gain --history` shows rtk git status 15.7%, rtk find 89.6%,
  rtk diff 100%.

- [x] G7: Hook and config are syntactically valid
  CHECK: node --check .opencode/plugins/rtk-autopilot.js; JSON.parse opencode.json
  EXPECT: exit 0; valid
  EVIDENCE: `node --check` exit 0; `ConvertFrom-Json` parsed opencode.json.

- [x] G8: Live rewrite in a running OpenCode session
  CHECK: run `git status` in the agent, then `rtk gain`
  EXPECT: rtk command count increments
  EVIDENCE: `rtk gain` went 8 -> 9 total commands after one `git status` call.
  `rtk gain --history` lists `rtk git status`. Rewrite confirmed live.

- [x] G9: Git for Windows Unix tools are discovered and put on the shell PATH
  CHECK: node .opencode/checks/rtk-autopilot.check.mjs
  EXPECT: `PASS  locates Git for Windows Unix tools`
  EVIDENCE: `resolveGitUnixBin()` returns
  `C:\Users\harshal.bhoyar\AppData\Local\Programs\Git\usr\bin`.
  Live: `Get-Command ls.exe` resolves and `$env:PATH` contains
  `C:\Users\harshal.bhoyar\AppData\Local\Programs\Git\usr\bin`.
  The dir is appended, never prepended, so Windows binaries still win.

- [x] G10: ls/wc/du/df/ps now rewrite and run
  CHECK: rtk hook opencode "ls -la"; live `ls -la`, `wc -l README.md`,
  `du -sh .`, `df -h .`
  EXPECT: `{"command":"rtk ls -la"}`; RTK-formatted output
  EVIDENCE: `ls -la` printed `755  .agents/` plus
  `[+22 hidden: rtk recall 88801750094e1585]`, which is RTK output, not
  PowerShell's alias. `wc -l README.md` printed bare `663`. `du -sh .`
  printed `3.0G  .`. `df -h .` printed the filesystem table
  (`C: 476G 353G 124G 75% /c`). All four ran live after the config change,
  so the rewrite fired in-session.

- [x] G11: pnpm rewrites where the registry has a rule
  CHECK: node .opencode/checks/rtk-autopilot.check.mjs
  EXPECT: `PASS  rewrites the pnpm forms the registry knows`
  EVIDENCE: `pnpm run test` -> `rtk pnpm run test`, `pnpm install` ->
  `rtk pnpm install`, `pnpm lint` -> `rtk lint`.

- [x] G12: yarn/node/java have no RTK rule (documented ceiling)
  CHECK: same check
  EXPECT: `PASS  has no rule for yarn/node/java`
  EVIDENCE: `rtk rewrite` returns nothing for `yarn test`, `yarn build`,
  `node build.js`, `java -jar app.jar`. RTK 1.2.1 ships no such filter, and a
  custom TOML filter only filters output, it cannot add a command.

- [x] G13: tree/wget stay excluded by necessity
  CHECK: same check
  EXPECT: `PASS  still skips tree and wget`
  EVIDENCE: Git ships no `tree.exe` or `wget.exe`. Windows `tree.com` rejects
  Unix flags, and `rtk wget` fails with "program not found".

- [x] G14: final rewrite/exclusion matrix is stable
  CHECK: rtk hook check over both sets; node --check both plugins; both checks
  EXPECT: rewrite for ls/wc/du/df/ps; `No rewrite` for grep/rg/find/tree/wget;
  exit 0 everywhere
  EVIDENCE: `rtk hook check` returned `rtk ls -la`, `rtk wc -l README.md`,
  `rtk du -sh .`, `rtk df -h .`, `rtk ps aux`; and
  `No rewrite for:` grep, rg, find, tree, wget. `node --check` 0/0.
  `rtk-autopilot.check.mjs` 16/16, `graph-first.check.mjs` 14/14, both exit 0.

- Note: `%APPDATA%\rtk\config.toml` sets `[hooks] exclude_commands = ["grep", "rg", "find", "tree", "wget"]` so `ls`/`wc`/`du`/`df`/`ps` rewrite via Git `usr\bin`, while `grep`/`rg`/`find` stay excluded for graph-first and `tree`/`wget` have no binary (`tree.com` rejects Unix flags).
