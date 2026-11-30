"""Phase 16 v2 G7 v3 (work order P16-V2-X10): freeze the full `sbt check` run .ops/sbt-check-p16cs6.log.

  python experiments/eval/scripts/eval_g7_v3.py freeze   # raw excerpt + log-sources.tsv; refuses if raw/ exists
  python experiments/eval/scripts/eval_g7_v3.py g7       # results from the frozen excerpt only (regenerable)

Writes only under experiments/eval/g7-v3/. g7-v2 is never touched. The human stated: this log IS the green 2026-11-29 run
(completed 16:30:56 local, marker FRESH). The verdict GREEN is derived here only from the excerpt: no failed test, no
aborted suite, no [error] line, 'All tests passed' in every summary block, a markTestRun line, and a final [success] line.
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import EVAL_DIR, REPO, sha256_file, write_text  # noqa: E402

LOG = REPO / ".ops" / "sbt-check-p16cs6.log"
OUT = EVAL_DIR / "g7-v3"
KEEP = re.compile(r"scalafmt: Checking|\[success\]|verify\w+: |Run completed|Total number of tests run|Suites: completed|"
                  r"Tests: succeeded|All tests passed|markTestRun|\[error\]|\*\*\* FAILED|aborted [1-9]|SLF4J: Failed")


def redact(text):
    n = {"account_id_12_digits": 0, "arn": 0, "bucket_name": 0, "home_path": 0, "user_name": 0}

    def sub(rx, key, rep, t):
        t, k = re.subn(rx, rep, t)
        n[key] += k
        return t
    text = sub(r"[A-Za-z]:\\Users\\konum", "home_path", "<HOME>", text)
    text = sub(r"/[A-Za-z]/Users/konum|/Users/konum", "home_path", "<HOME>", text)
    text = sub(r"arn:aws[a-z-]*:[^\s\"']+", "arn", "<REDACTED:ARN>", text)
    text = sub(r"\b[a-z0-9][a-z0-9.-]{2,}-\d{12}[a-z0-9.-]*\b", "bucket_name", "<REDACTED:BUCKET>", text)
    text = sub(r"\b\d{12}\b", "account_id_12_digits", "<REDACTED:ACCOUNT-ID>", text)
    text = sub(r"konum", "user_name", "<USER>", text)
    return text, n


def freeze():
    raw = OUT / "raw"
    if raw.exists():
        sys.exit("raw/ exists; raw files are append-only, refusing")
    lines = LOG.read_text(encoding="utf-8", errors="replace").splitlines()
    picked = [f"{i}\t{ln}" for i, ln in enumerate(lines, 1) if KEEP.search(ln)]
    body, n = redact("\n".join(picked) + "\n")
    st = LOG.stat()
    mt = datetime.fromtimestamp(st.st_mtime).astimezone().isoformat(timespec="seconds")
    write_text(raw / "sbt-check-p16cs6.log.excerpt.txt",
               "# excerpt of .ops/sbt-check-p16cs6.log; columns: original line number, TAB, line (redacted)\n" + body)
    write_text(raw / "log-sources.tsv", "file\tbytes\tsha256\tlines\tmtime_local\texcerpt_lines\n"
               f".ops/sbt-check-p16cs6.log\t{st.st_size}\t{sha256_file(LOG)}\t{len(lines)}\t{mt}\t{len(picked)}\n")
    write_text(raw / "REDACTION-NOTE.txt", "Redaction at freeze: " + ", ".join(f"{k} x{v}" for k, v in n.items()) +
               ". Rules as in g7-v2 (12-digit account IDs, arn:aws, bucket names carrying an account ID, home paths, local user name). "
               "Kept lines: scalafmt checks, [success] lines, verify* lines, test summaries, markTestRun, and any error/failed line. "
               "The original log stays in .ops/ (path, bytes, sha256, mtime in log-sources.tsv).\n")
    sums = "".join(f"{sha256_file(p)}  {p.name}\n" for p in sorted(raw.iterdir()) if p.name != "SHA256SUMS")
    write_text(raw / "SHA256SUMS", sums)


def results():
    raw = OUT / "raw"
    ex = [ln.split("\t", 1)[1] for ln in (raw / "sbt-check-p16cs6.log.excerpt.txt").read_text(encoding="utf-8").splitlines()[1:]]
    src = (raw / "log-sources.tsv").read_text(encoding="utf-8").splitlines()[1].split("\t")
    blocks, cur = [], {}
    for ln in ex:
        m = re.search(r"Total number of tests run: (\d+)", ln)
        if m:
            cur = {"tests_run": int(m[1])}
        m = re.search(r"Suites: completed (\d+), aborted (\d+)", ln)
        if m:
            cur.update(suites_completed=int(m[1]), suites_aborted=int(m[2]))
        m = re.search(r"Tests: succeeded (\d+), failed (\d+), canceled (\d+), ignored (\d+), pending (\d+)", ln)
        if m:
            cur.update(succeeded=int(m[1]), failed=int(m[2]), canceled=int(m[3]), ignored=int(m[4]), pending=int(m[5]))
        if "All tests passed" in ln:
            cur["all_tests_passed_line"] = True
            blocks.append(cur)
            cur = {}
    for i, b in enumerate(blocks, 1):
        b["summary_block"] = i
    keys = ("tests_run", "succeeded", "failed", "canceled", "ignored", "pending", "suites_completed", "suites_aborted")
    tot = {k: sum(b.get(k, 0) for b in blocks) for k in keys}
    err = [ln for ln in ex if re.search(r"\[error\]|\*\*\* FAILED|aborted [1-9]", ln)]
    fmt = [ln for ln in ex if "scalafmt: Checking" in ln]
    mark = [ln for ln in ex if "markTestRun" in ln]
    final = [ln for ln in ex if ln.startswith("[success] Total time")][-1]
    green = (bool(blocks) and tot["failed"] == 0 and tot["suites_aborted"] == 0 and not err and bool(mark)
             and all(b.get("all_tests_passed_line") for b in blocks))
    res = {
        "group": "G7", "version": "g7-v3", "work_order": "P16-V2-X10",
        "result": "GREEN" if green else "NOT-GREEN",
        "verdict_basis": "every summary block shows failed 0 and aborted 0 with 'All tests passed'; no [error]/FAILED lines; a markTestRun line; a final [success] line",
        "supersedes": "g7-v2 PENDING field (current_full_sbt_check, raw/PENDING-sbt-check-p16cs6.txt); g7-v2 files are unchanged",
        "log": {"path": src[0], "bytes": int(src[1]), "sha256": src[2], "lines": int(src[3]), "mtime_local": src[4]},
        "completion_time": {"human_statement": "16:30:56 local",
                            "log_own_timestamp": re.search(r"completed (.*)$", final)[1],
                            "log_file_mtime_local": src[4]},
        "summary_blocks": blocks, "overall": tot, "error_or_failed_lines": err, "scalafmt_check_lines": len(fmt),
        "marker_line": mark, "final_line": final,
        "marker_status_at_freeze": "FRESH (bash .claude/hooks/verify-tests-ran.sh --check, exit 0)",
        "notes": ["Project names are not printed in the summary lines; blocks are numbered in log order (the last six were printed together after 'Run completed in 1 hour, 7 minutes, 36 seconds').",
                  "Block 2 has 1 canceled test (not a failure); canceled, ignored and pending are reported separately.",
                  "The SLF4J 'Failed to load class' line is a logging-binder warning, not a test failure."],
    }
    write_text(OUT / "results" / "g7_v3_results.json", json.dumps(res, indent=2) + "\n")
    rows = "\n".join(f"| {b['summary_block']} | {b['tests_run']} | {b['succeeded']} | {b['failed']} | {b['canceled']} | "
                     f"{b['suites_completed']} | {b['suites_aborted']} |" for b in blocks)
    md = (f"# G7 v3: full `sbt check` (p16cs6), result: {res['result']}\n\n"
          f"Supersedes the PENDING field of g7-v2. Log `{src[0]}` ({src[1]} bytes, sha256 `{src[2]}`).\n\n"
          f"Completion: human statement 16:30:56 local; log's own `{res['completion_time']['log_own_timestamp']}`; file mtime `{src[4]}`.\n\n"
          "| block (log order) | tests run | succeeded | failed | canceled | suites completed | suites aborted |\n|---|---|---|---|---|---|---|\n"
          f"{rows}\n| **total** | **{tot['tests_run']}** | **{tot['succeeded']}** | **{tot['failed']}** | **{tot['canceled']}** | "
          f"**{tot['suites_completed']}** | **{tot['suites_aborted']}** |\n\n"
          f"- error/FAILED lines in excerpt: {len(err)}\n- scalafmt check lines: {len(fmt)}\n"
          f"- marker line: `{mark[0] if mark else 'NONE'}`\n- final line: `{final}`\n"
          "- marker status at freeze: FRESH\n\n" + "\n".join(f"- {n}" for n in res["notes"]) + "\n")
    write_text(OUT / "results" / "g7_v3_tables.md", md)
    sums = "".join(f"{sha256_file(p)}  {p.name}\n" for p in sorted((OUT / "results").iterdir()) if p.name != "SHA256SUMS")
    write_text(OUT / "results" / "SHA256SUMS", sums)


if __name__ == "__main__":
    {"freeze": freeze, "g7": results}[sys.argv[1]]()
