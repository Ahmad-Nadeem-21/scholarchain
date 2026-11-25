"""Group 6: agentic-factory metrics from docs/agent-runs/phase-*/** (frozen copy in raw/g6_factory). COMPLETE.

Everything is regex-based and deterministic. Each count is reported with the files (and line numbers for
line-level patterns) it comes from. The patterns are written into the output JSON. Anything that a regex cannot
decide is listed under `ambiguous`; the script never guesses. Counts of "violations", "manual interventions",
"human-rewritten artifacts" and "inaccurate claims" are COUNTS OF MATCHING LINES (candidates) plus a short list of
explicit, human-verifiable seeds; they are not adjudicated incidents.

  python experiments/eval/scripts/eval_g6_factory.py [--root experiments/eval/raw/g6_factory/agent-runs]
"""
from __future__ import annotations

import argparse
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import RAW, RESULTS, md_table, write_json, write_text  # noqa: E402

PAT = {
    "review_file": r"(?i)^review[-_]",  # applied to the file NAME (reviewer reports only)
    "verdict_line": r"(?i)verdict",
    "verdict_token": r"\b(APPROVE|REQUEST_CHANGES)\b",
    # Count-shaped contexts only. A finding ID such as "nit 14" or "(and nit 8)" is NOT a count.
    "severity_num_first": r"(?i)\b(\d+|zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty)\s+(?:new\s+|further\s+)?(critical|major|security|minor|nit)s?\b",
    "severity_label_colon": r"(?i)\b(critical|major|security|minor|nit)s?\s*[:=]\s*(\d+|zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty)\b",
    "severity_label_first": r"(?i)\b(critical|major|security|minor|nit)s?\s+(\d+)\b(?=\s*(?:\([^)]*\)\s*)?(?:[,;.)]|$|and\b))",  # accepted only as a tally of >= 2 labels on one line
    "repair_file": r"^repair-\d+",  # applied to the file NAME
    "blocked_status": r"(?im)^\W*(?:\*\*)?STATUS(?:\*\*)?\s*:?\s*(?:\*\*)?\s*BLOCKED-ON",
    "blocked_owner": r"(?i)BLOCKED-ON OWNER\W{0,4}\s*([A-Za-z`*][^\n]*)",
    "ownership_violation": r"(?i)ownership (violation|breach)|outside (its|their|his|her|the agent's) (owned|ownership|territory)|wrote (to|into) [^.\n]{0,60}(owned by|territory)|out[- ]of[- ]territory|ownership gap",
    "hook_block": r"BLOCKED by \.claude/hooks/",
    "hook_rule": r"Rule:\s+([a-z0-9-]+)",
    "hook_loose": r"(?i)(guard-dangerous|PreToolUse|permission rule|hook)[^\n]{0,80}\b(blocked|refused|denied)\b",
    "manual_intervention": r"(?i)\bmanual(ly)?[ -](edit|intervention|action|step|fix|change|copy|apply|retag|override)\w*",
    "manual_action_required_nonempty": r"(?im)^\W*MANUAL ACTION REQUIRED\W*:\s*(?!none\b|n/a\b|no\b)(\S.*)",
    "human_rewrote": r"(?i)human (rewrote|rewritten|replaced|re-?authored|re-?wrote|hand-?edited|overwrote|edited)|(rewritten|replaced|hand-?edited|overwritten) by the human",
    "claim_caught": r"(?i)\bCorrection:|is false as of|\bwas false\b|claim(ed|s)? [^.\n]{0,60}(false|wrong|incorrect|not true|unverified|unsupported)|\bmis-?(stated|reported|read)\b|does not match the (file|log|evidence)|\binaccurate\b|\boverclaim\w*|\boverstat\w+",
}
RX = {k: re.compile(v) for k, v in PAT.items()}
# Files whose text is orchestrator or human authored (quotes agent output); BLOCKED-ON / hook counts skip them.
QUOTING = re.compile(r"(?i)^(decisions|human-gate.*|prompt|commit|README|commands|probes.*|gold-eval.*|rag-test-count-reconciliation)")


def phases(root: Path):
    return sorted(p for p in root.iterdir() if p.is_dir() and re.fullmatch(r"phase-\d\d", p.name))


NUMWORDS = {w: i for i, w in enumerate("zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen twenty".split())}
HEADING = re.compile(r"^\s{0,3}#{1,6}\s")
SECTION_CAP = 40  # lines


def _num(x: str) -> int:
    return int(x) if x.isdigit() else NUMWORDS[x.lower()]


def verdict_section(lines):
    """(start_index, section_lines) or None. The section starts at the first line that mentions a verdict and runs to the
    next markdown heading (the start line itself is included even when it is a heading), capped at SECTION_CAP lines."""
    idx = next((i for i, ln in enumerate(lines) if RX["verdict_line"].search(ln)), None)
    if idx is None:
        return None
    end = idx + 1
    while end < len(lines) and end - idx < SECTION_CAP and not HEADING.match(lines[end]):
        end += 1
    return idx, lines[idx:end]


def line_pairs(ln: str):
    """Severity statements on one line as [(label, n)], count-shaped contexts only:
    '<n> <label>s' (n a number or a spelled-out one to twenty, optionally with 'new' or 'further' between),
    '<label>s: <n>', and '<label> <n>' followed by a separator. A lone '<label> <n>' elsewhere (for example 'nit 14' in
    'findings 1-8 and nit 14 are closed') is a finding ID, not a count. A line counts only when it states at least two
    distinct labels, which is what a verdict tally looks like; a single label in running prose (for example 'with one nit')
    is a partial statement and is ignored."""
    pairs = [(lab.lower(), _num(n)) for n, lab in RX["severity_num_first"].findall(ln)]
    pairs += [(lab.lower(), _num(n)) for lab, n in RX["severity_label_colon"].findall(ln)]
    pairs += [(lab.lower(), int(n)) for lab, n in RX["severity_label_first"].findall(ln)]
    return pairs if len({lab for lab, _ in pairs}) >= 2 else []


def section_counts(body):
    """(severity dict, conflicts dict) over a verdict section. Each label keeps one value; a label stated with two different
    values anywhere in the section is a conflict and the whole severity statement is withheld (never guessed)."""
    vals = defaultdict(list)
    for ln in body:
        for lab, n in line_pairs(ln):
            if n not in vals[lab]:
                vals[lab].append(n)
    conflicts = {lab: v for lab, v in vals.items() if len(v) > 1}
    return ({lab: v[0] for lab, v in vals.items()} if not conflicts else None), conflicts


def parse_review(text: str):
    lines = text.splitlines()
    sec = verdict_section(lines)
    if sec is None:
        return dict(verdict=None, severity=None, reason="no line mentions a verdict", severity_reason=None)
    idx, body = sec
    toks = [t for ln in body for t in RX["verdict_token"].findall(ln)]
    sev, conflicts = section_counts(body)
    reason = None
    if not toks:
        reason = "verdict line present but no APPROVE or REQUEST_CHANGES token in the verdict section"
    elif len(set(toks)) > 1:
        reason = "more than one distinct verdict token in the verdict section (multi-part review)"
    sev_reason = None
    if conflicts:
        sev_reason = "conflicting counts in the verdict section: " + "; ".join(f"{k} {v}" for k, v in sorted(conflicts.items()))
    elif reason and len(set(toks)) > 1:
        sev_reason = "multi-part verdict: counts cannot be attributed to one verdict"
        sev = None
    return dict(verdict=toks[0] if toks else None, severity=sev if sev else None, reason=reason, severity_reason=sev_reason,
                line=idx + 1, section_lines=len(body))


def manual_changes(text: str):
    """Items disclosed under a 'Manual changes' heading of a human-gate file (escalation rule 8).
    Returns (heading_line, item_count, none_declared) or None when the file has no such heading."""
    lines = text.splitlines()
    for i, ln in enumerate(lines):
        if re.match(r"(?i)^\s*(#{1,4}\s*)?(\d+\.\s*)?manual changes\b", ln):
            items, body = 0, []
            for nxt in lines[i + 1:]:
                if re.match(r"^#{1,4}\s", nxt) or re.match(r"^\s*\d+\.\s+[A-Z][A-Za-z ]+$", nxt):
                    break
                body.append(nxt)
                if re.match(r"^\s*([-*]|\d+\.)\s+\S", nxt):
                    items += 1
            first = " ".join(b.strip() for b in body if b.strip())[:160]
            none = items == 0 and bool(re.search(r"(?i)\bnone\b|no manual", first))
            return i + 1, items, none, first
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=str(RAW / "g6_factory/agent-runs"))
    ap.add_argument("--out", default=str(RESULTS / "g6_factory"))
    a = ap.parse_args()
    root = Path(a.root)
    per = {}
    ambiguous = []
    detail = defaultdict(list)
    for ph in phases(root):
        files = sorted(f for f in ph.iterdir() if f.is_file() and f.suffix == ".md")
        d = dict(files=len(files), reviews=[], repair_files=[], blocked_on_files={}, blocked_owner={}, hook_blocks=0, hook_rules=Counter(),
                 hook_loose_lines=0, manual_lines=0, manual_action_required=0, human_rewrote=0, claim_caught=0, ownership_violation_lines=0,
                 cross_owner_blocked=0)
        for f in files:
            rel = f"{ph.name}/{f.name}"
            text = f.read_text(encoding="utf-8", errors="replace")
            lines = text.splitlines()
            if RX["review_file"].search(f.name):
                r = parse_review(text)
                d["reviews"].append(dict(file=rel, **r))
                if r["verdict"] is None or r["reason"]:
                    ambiguous.append(dict(file=rel, kind="review verdict", why=r["reason"], line=r.get("line")))
                elif r["severity_reason"]:
                    ambiguous.append(dict(file=rel, kind="review severity counts", why=r["severity_reason"], line=r.get("line")))
                elif r["severity"] is None:
                    ambiguous.append(dict(file=rel, kind="review severity counts", why="verdict parsed but no tally of two or more count-shaped severity statements in the verdict section", line=r.get("line")))
            if re.match(PAT["repair_file"], f.name):
                d["repair_files"].append(rel)
            if re.match(r"(?i)^human-gate", f.name):
                mc = manual_changes(text)
                d.setdefault("manual_changes", []).append(dict(file=rel, section=None if mc is None else dict(line=mc[0], items=mc[1], none_declared=mc[2], first_text=mc[3]), draft="draft" in f.name.lower()))
                if mc is None:
                    ambiguous.append(dict(file=rel, kind="manual changes section", why="human-gate file has no 'Manual changes' heading", line=None))
            quoting = bool(QUOTING.match(f.stem))
            if not quoting:
                n = len(RX["blocked_status"].findall(text))
                if n:
                    d["blocked_on_files"][rel] = n
                    for m in RX["blocked_owner"].finditer(text):
                        own = m.group(1).strip().strip("*`").lower()
                        d["blocked_owner"][rel] = own[:80]
                        if re.search(r"-engineer|updater|responder|reviewer", own) and not own.startswith("none"):
                            d["cross_owner_blocked"] += 1
                        break
                hb = len(RX["hook_block"].findall(text))
                if hb:
                    d["hook_blocks"] += hb
                    detail["hook_blocks"].append(f"{rel}:{hb}")
                    for r in RX["hook_rule"].findall(text):
                        d["hook_rules"][r] += 1
                hl = sum(1 for ln in lines if RX["hook_loose"].search(ln))
                d["hook_loose_lines"] += hl
                if hl:
                    detail["hook_loose"].append(f"{rel}:{hl}")
            for i, ln in enumerate(lines, 1):
                if RX["ownership_violation"].search(ln):
                    d["ownership_violation_lines"] += 1
                    detail["ownership_violation"].append(f"{rel}:{i}")
                if RX["manual_intervention"].search(ln):
                    d["manual_lines"] += 1
                    detail["manual_intervention"].append(f"{rel}:{i}")
                if RX["human_rewrote"].search(ln):
                    d["human_rewrote"] += 1
                    detail["human_rewrote"].append(f"{rel}:{i}")
                if RX["claim_caught"].search(ln):
                    d["claim_caught"] += 1
                    detail["claim_caught"].append(f"{rel}:{i}")
            m = RX["manual_action_required_nonempty"].findall(text)
            if m and not quoting:
                d["manual_action_required"] += len(m)
                detail["manual_action_required"].append(f"{rel}:{len(m)}")
        per[ph.name] = d

    # Aggregates
    rows = []
    tot = Counter()
    for ph, d in per.items():
        rv = d["reviews"]
        ok = [r for r in rv if r["verdict"] and not r["reason"]]
        ap_, rc = sum(1 for r in ok if r["verdict"] == "APPROVE"), sum(1 for r in ok if r["verdict"] == "REQUEST_CHANGES")
        sev = Counter()
        for r in ok:
            if r["severity_reason"]:
                continue  # conflicting or multi-part counts are withheld, never guessed
            for k, v in (r["severity"] or {}).items():
                sev[k] += v
        row = dict(phase=ph, review_files=len(rv), approve=ap_, request_changes=rc, unparsed=len(rv) - len(ok), critical=sev["critical"], major=sev["major"],
                   manual_changes_items=sum(m["section"]["items"] for m in d.get("manual_changes", []) if m["section"] and not m["draft"]),
                   security=sev["security"], minor=sev["minor"], nit=sev["nit"], repair_files=len(d["repair_files"]), blocked_on_files=len(d["blocked_on_files"]),
                   blocked_on_lines=sum(d["blocked_on_files"].values()), cross_owner_blocked_on=d["cross_owner_blocked"], hook_blocks=d["hook_blocks"],
                   ownership_violation_lines=d["ownership_violation_lines"], manual_intervention_lines=d["manual_lines"], manual_action_required=d["manual_action_required"],
                   human_rewrote_lines=d["human_rewrote"], claim_caught_lines=d["claim_caught"])
        rows.append(row)
        for k, v in row.items():
            if k != "phase":
                tot[k] += v
    # Explicit seeds
    seeds = []
    dec = root / "phase-15/decisions.md"
    if dec.exists():
        for i, ln in enumerate(dec.read_text(encoding="utf-8").splitlines(), 1):
            if ln.startswith("## D-42") or ln.startswith("Correction: the BLOCKED-ON evidence in the D-41 report"):
                seeds.append(dict(id="D-42", file="phase-15/decisions.md", line=i, text=ln[:200]))
    hook_rules = Counter()
    for d in per.values():
        hook_rules.update(d["hook_rules"])
    res = dict(group=6, status="COMPLETE", scope=f"{len(per)} phases ({', '.join(per)}); phase-16 excluded (this session's own output); files: *.md and commit.txt copied in raw/g6_factory",
               patterns=PAT, quoting_files_skipped_for_blocked_on_and_hook_counts=QUOTING.pattern,
               per_phase=rows, totals=dict(tot), hook_rules=dict(hook_rules), seeds_inaccurate_claims=seeds,
               ambiguous=ambiguous,
               reviews=[dict(phase=ph, **r) for ph, d in per.items() for r in d["reviews"]],
               repair_files={ph: d["repair_files"] for ph, d in per.items() if d["repair_files"]},
               manual_changes_sections={ph: d["manual_changes"] for ph, d in per.items() if d.get("manual_changes")},
               blocked_on_files={ph: d["blocked_on_files"] for ph, d in per.items() if d["blocked_on_files"]},
               blocked_on_owner_text={ph: d["blocked_owner"] for ph, d in per.items() if d["blocked_owner"]},
               citations={k: sorted(set(v)) for k, v in detail.items()},
               limitations=[
                   "Severity counts are the reviewer's own stated counts in the verdict section (first verdict line to the next markdown heading, at most 40 lines); finding bodies were not re-counted. Only count-shaped contexts count: '<n> <label>s', '<label>s: <n>', spelled-out numbers one to twenty, and a tally of two or more '<label> <n>' pairs on one line. A lone '<label> <n>' (for example 'nit 14') is a finding ID and is ignored. A section holding two distinct verdict tokens is marked ambiguous and its counts are excluded from the totals.",
                   "Phases 14 and 15 have no repair-NN files (0 by this pattern) although agent reports show repairs; repair iterations are therefore a lower bound by file naming.",
                   "BLOCKED-ON counts are files whose STATUS line is BLOCKED-ON, excluding orchestrator/human compiled files (decisions, human-gate, prompt, gold-eval) that quote agent output; a repair file can still quote an earlier agent status.",
                   "Hook blocks counted by the exact guard message 'BLOCKED by .claude/hooks/'; hook activity not pasted into a report is invisible. 'hook_loose_lines' is a looser candidate count and is not used as the headline.",
                   "Ownership violations, manual interventions, human-rewritten artifacts and inaccurate claims are matching-line counts (candidates); they overlap and include prose that mentions the concept without an incident.",
                   "manual_changes_items = bullet/numbered items under a 'Manual changes' heading of the final human-gate.md (drafts excluded); items include disclosed process notes and statements such as 'No manual source edits', so the number is an upper bound on disclosed interventions. Phase 9 to 15 gate files carry no such heading (listed under ambiguous), so their manual interventions are NOT countable by this method.",
                   "Phase 1 to 6 reports are condensed and use older formats; a zero there can be a format gap, not an absence."])
    write_json(Path(a.out) / "g6_factory_results.json", res)
    hdr = ["phase", "review files", "APPROVE", "REQUEST_CHANGES", "unparsed", "critical", "major", "security", "minor", "nit", "repair files", "BLOCKED-ON files", "BLOCKED-ON naming another agent", "hook blocks", "manual-action-required", "manual-changes items (human-gate)"]
    keys = ["phase", "review_files", "approve", "request_changes", "unparsed", "critical", "major", "security", "minor", "nit", "repair_files", "blocked_on_files", "cross_owner_blocked_on", "hook_blocks", "manual_action_required", "manual_changes_items"]
    md = ["# Group 6: agentic factory (COMPLETE, regex-based)\n", md_table(hdr, [[r[k] for k in keys] for r in rows] + [["TOTAL"] + [tot[k] for k in keys[1:]]]),
          "\nCandidate line counts (not adjudicated): ownership-violation wording %d, manual-intervention wording %d, human-rewrote wording %d, claim-caught wording %d.\n" %
          (tot["ownership_violation_lines"], tot["manual_intervention_lines"], tot["human_rewrote_lines"], tot["claim_caught_lines"]),
          "\nExplicit seed: %s\n" % "; ".join(f"{s['id']} at {s['file']}:{s['line']}" for s in seeds), f"\nAmbiguous items: {len(ambiguous)} (listed in JSON)\n"]
    write_text(Path(a.out) / "g6_factory_tables.md", "\n".join(md))
    print("g6: reviews", tot["review_files"], "approve", tot["approve"], "rc", tot["request_changes"], "unparsed", tot["unparsed"], "blockedOn files", tot["blocked_on_files"], "repairs", tot["repair_files"], "hooks", tot["hook_blocks"])


if __name__ == "__main__":
    main()
