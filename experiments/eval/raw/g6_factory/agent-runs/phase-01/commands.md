# Phase 1 deterministic command output

All commands below were run against this working tree (`Documents/scholarchain` on the
human architect's machine) via the linked-device bridge. Working directory for every
command is the repository root unless noted. No secrets appear in any output below.

## 1. Apply the ratified control-plane patch

```text
$ git apply --check scholarchain-phase1-control.patch
(no output; exit 0)

$ git apply scholarchain-phase1-control.patch
(no output; exit 0)
```

## 2. Constitution validator (`.claude/hooks/validate-agent-files.sh`)

Run standalone immediately after applying the patch, before commit:

```text
$ bash .claude/hooks/validate-agent-files.sh
ok:   scanned 18 agent file(s) in .claude/agents
ok:   .claude/settings.json parses as JSON
ok:   .mcp.json parses as JSON
ok:   MCP server aws-api is granted to at least one agent
ok:   MCP server aws-docs is granted to at least one agent
ok:   MCP server github is granted to at least one agent
ok:   MCP server terraform is granted to at least one agent
ok:   hook .claude/hooks/format-scala.sh exists and is executable
ok:   hook .claude/hooks/guard-dangerous.sh exists and is executable
ok:   hook .claude/hooks/validate-agent-files.sh exists and is executable
ok:   hook .claude/hooks/verify-tests-ran.sh exists and is executable
validate-agent-files: all checks passed.
Exit code: 0
```

(That first run saw the hooks as executable because it ran against the freshly-applied
patch on the linked-device bridge's mount, before the files had gone through a Windows
git commit. See the mode-bit note below.)

## 3. Shell syntax check on every hook (`bash -n`), post-fix

```text
$ for f in .claude/hooks/*.sh; do echo "-- $f --"; bash -n "$f" && echo "syntax OK"; done
-- .claude/hooks/format-scala.sh --
syntax OK
-- .claude/hooks/guard-dangerous.sh --
syntax OK
-- .claude/hooks/validate-agent-files.sh --
syntax OK
-- .claude/hooks/verify-tests-ran.sh --
syntax OK
```

## 4. JSON parse check on both config files, post-fix

```text
$ python3 -m json.tool .claude/settings.json >/dev/null && echo "valid JSON"
valid JSON
$ python3 -m json.tool .mcp.json >/dev/null && echo "valid JSON"
valid JSON
```

## 5. Commit history for this phase

```text
$ git log --oneline -n 3
e67dcb6 Fix executable bit on Phase 1 hook scripts
0f4284a Phase 1: ratify ScholarChain agent control plane
26cac33 Phase 0: seed factory-engineer agent; add course spec reference
```

## 6. Executable-bit defect and repair

`git commit` on the human's Windows machine recorded all four hook scripts as `100644`
instead of the `100755` the patch applied (NTFS/Git-for-Windows does not reliably
preserve the exec bit on `git apply`/`git add` for a new file). Detected by inspecting
the index directly:

```text
$ git ls-files -s .claude/hooks/
100644 0791cc43d737a0d3026fc55ed258b3cf7d76bcc5 0	.claude/hooks/format-scala.sh
100644 979708dd03a91f508278807421eb5d1ef3982e44 0	.claude/hooks/guard-dangerous.sh
100644 02463c1c87d7693ea1d1002814da6dc1fc7ee3d5 0	.claude/hooks/validate-agent-files.sh
100644 1ddc197779a667b66dce9a34348c443c061a80d4 0	.claude/hooks/verify-tests-ran.sh
```

Repaired in commit `e67dcb6`:

```text
$ git update-index --chmod=+x .claude/hooks/format-scala.sh .claude/hooks/guard-dangerous.sh .claude/hooks/validate-agent-files.sh .claude/hooks/verify-tests-ran.sh
$ git commit -m "Fix executable bit on Phase 1 hook scripts"
[main e67dcb6] Fix executable bit on Phase 1 hook scripts
 4 files changed, 0 insertions(+), 0 deletions(-)
 mode change 100644 => 100755 .claude/hooks/format-scala.sh
 mode change 100644 => 100755 .claude/hooks/guard-dangerous.sh
 mode change 100644 => 100755 .claude/hooks/validate-agent-files.sh
 mode change 100644 => 100755 .claude/hooks/verify-tests-ran.sh
```

This defect and its repair belong in `human-gate.md` under manual/repaired changes,
since it was caught and fixed by inspection rather than by the factory-engineer agent
run itself.

## 7. Accepted commit

```text
$ git rev-parse HEAD
e67dcb6bd1dc5a4a25900f9c1ae47d7ea45cf35b
```

This is the hash to record in `human-gate.md` and `commit.txt` — it is the state where
the constitution is fully ratified (32 files present) and `validate-agent-files.sh`
passes with the hooks at the correct mode.

## 8. Pending: post-ratification probes

The seven probes required by the Phase 1 gate (spec "Required probes after
ratification and restart", also listed in `prompt.md` above) have **not** been run yet.
They must be run in a fresh Claude Code session, started after this commit, per the
constitutional-restart rule (spec lines 301, 387). Append their transcripts/output to
this file (or a `probes.md` in this same directory) before treating the Phase 1 gate as
satisfied in `human-gate.md`.
