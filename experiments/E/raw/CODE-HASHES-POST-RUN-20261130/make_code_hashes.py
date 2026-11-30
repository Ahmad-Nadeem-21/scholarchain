#!/usr/bin/env python3
"""Post-run code hashes for Experiment E (review-17 finding 9). Evidence only.
Run from the repository root. Writes code-hashes.tsv and git state files here."""
import datetime
import hashlib
import os
import subprocess

D = "experiments/E/raw/CODE-HASHES-POST-RUN-20261130"
FILES = [
    "experiments/E/tools/run_retrieval.py",
    "experiments/E/tools/retrieval_contract.py",
    "experiments/E/tools/score_retrieval.py",
    "experiments/E/tools/build_relevance_labels.py",
    "modules/rag/tools/offline_retriever_bridge.py",
    "modules/rag/tools/logback-stderr.xml",
]
UTC = datetime.timezone.utc
START = datetime.datetime(2026, 11, 30, 1, 52, 31, tzinfo=UTC)


def git(*a):
    return subprocess.run(["git", *a], capture_output=True, text=True).stdout


def w(name, text):
    with open(f"{D}/{name}", "w", newline="\n") as fh:
        fh.write(text)


rows = ["path\tbytes\tsha256\tmtime_utc\tvs_run_start_2026-11-30T01:52:31Z"]
for f in FILES:
    b = open(f, "rb").read()
    m = datetime.datetime.fromtimestamp(os.path.getmtime(f), UTC)
    rows.append(f"{f}\t{len(b)}\t{hashlib.sha256(b).hexdigest()}\t"
                f"{m.strftime('%Y-%m-%dT%H:%M:%SZ')}\t{'BEFORE' if m < START else 'AFTER'}")
w("code-hashes.tsv", "\n".join(rows) + "\n")
w("git-rev-parse-HEAD.txt", git("rev-parse", "HEAD"))
w("git-status-porcelain.txt", git("status", "--porcelain"))
w("git-modules-state.txt",
  "$ git status --porcelain -- modules/\n" + git("status", "--porcelain", "--", "modules/")
  + "$ git diff --stat HEAD -- modules/\n" + git("diff", "--stat", "HEAD", "--", "modules/"))
scala = git("ls-files", "modules/core", "modules/storage", "modules/rag", "modules/services")
w("scala-sources-tracked-list.txt",
  "\n".join(sorted(l for l in scala.splitlines() if l.endswith(".scala"))) + "\n")
dirty = git("status", "--porcelain", "--", "modules/core", "modules/storage",
            "modules/rag/src", "modules/services")
w("scala-dirty-check.txt", "git status --porcelain -- modules/core modules/storage modules/rag/src modules/services\n"
  + (dirty if dirty else "(empty: no modified or untracked files)\n"))
print("\n".join(rows)); print("scala dirty:", repr(dirty))
