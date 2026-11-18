"""Offline self-test of filter_enrichment.py (FIXTURE only). Run by datasets/scripts/selftest.sh.

Builds synthetic nested subsets (n3 < n6 < full, example.invalid / DOI prefix 10.99999 / ORCID
0000-0000-*) and synthetic enrichment files with provenance sidecars, then checks: per-size
counts, nested outputs, author derivation, determinism (identical bytes on a second output dir),
idempotent rerun ("unchanged"), sidecars, DOI case/prefix normalisation, refusal of non-nested
lists, of incomplete inputs and of a missing provenance, and of a sha mismatch.
"""

from __future__ import annotations

import gzip
import hashlib
import json
import os
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
TOOL = os.path.join(HERE, "filter_enrichment.py")
failed = 0


def check(name, cond, detail=""):
    global failed
    if cond:
        print(f"PASS {name}")
    else:
        failed += 1
        print(f"FAIL {name} {detail}")


def gz(path, lines):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    body = "".join(json.dumps(l, sort_keys=True) + "\n" for l in lines).encode()
    with open(path, "wb") as fh, gzip.GzipFile(filename="", mode="wb", fileobj=fh, mtime=0) as g:
        g.write(body)
    data = open(path, "rb").read()
    prov = {"complete": True, "label": "FIXTURE", "retrieved_at_utc": "2026-01-01T00:00:00Z",
            "sha256": hashlib.sha256(data).hexdigest()}
    json.dump(prov, open(path + ".provenance.json", "w"))


def run(*args):
    p = subprocess.run([sys.executable, TOOL, *args], capture_output=True, text=True)
    return p.returncode, p.stdout + p.stderr


def tree(d):
    out = {}
    for r, _, fs in os.walk(d):
        for f in fs:
            p = os.path.join(r, f)
            out[os.path.relpath(p, d)] = open(p, "rb").read()
    return out


def main():
    tmp = tempfile.mkdtemp(prefix="scholarchain-filter-selftest.")
    sub, enr = os.path.join(tmp, "subset"), os.path.join(tmp, "enrich")
    dois = [f"10.99999/s{i}" for i in range(1, 11)]
    orcs = [f"0000-0000-0000-000{i}" for i in range(1, 10)]
    spec = {"n3": (dois[:3], orcs[:2]), "n6": (dois[:6], orcs[:5]), "full": (dois, orcs)}
    for s, (d, o) in spec.items():
        os.makedirs(os.path.join(sub, s))
        open(os.path.join(sub, s, "dois.txt"), "w").write("\n".join(sorted(d)) + "\n")
        open(os.path.join(sub, s, "orcids.txt"), "w").write("\n".join(sorted(o)) + "\n")
    # works: odd doi forms (prefix, upper case) must still match; s10 absent from OpenAlex; one foreign work
    works = []
    for i, d in enumerate(dois[:9], 1):
        form = ("https://doi.org/" + d.upper()) if i % 2 else ("https://doi.org/" + d)
        works.append({"id": f"https://openalex.org/W{i}", "doi": form,
                      "authorships": [{"author": {"id": f"https://openalex.org/A{i}"}},
                                      {"author": {"id": "https://openalex.org/A100"}}]})
    works.append({"id": "https://openalex.org/W99", "doi": "https://doi.org/10.11111/foreign", "authorships": []})
    authors = [{"id": f"https://openalex.org/A{i}"} for i in range(1, 10)] + [{"id": "https://openalex.org/A100"},
                                                                              {"id": "https://openalex.org/A555"}]
    cross = [{"DOI": d.upper()} for d in dois[:8]] + [{"DOI": "10.11111/foreign"}]
    orc = [{"orcid-identifier": {"path": o}} for o in orcs[:8]] + [{"orcid-identifier": {"path": "0000-0000-0000-0099"}}]
    gz(os.path.join(enr, "openalex", "openalex-works.jsonl.gz"), works)
    gz(os.path.join(enr, "openalex", "openalex-authors.jsonl.gz"), authors)
    gz(os.path.join(enr, "crossref", "crossref-works.jsonl.gz"), cross)
    gz(os.path.join(enr, "orcid", "orcid-records.jsonl.gz"), orc)

    out1, out2 = os.path.join(tmp, "out1"), os.path.join(tmp, "out2")
    base = ["--subset-root", sub, "--enrich-dir", enr, "--label", "FIXTURE"]
    rc, txt = run(*base, "--out-dir", out1)
    check("filter: first run succeeds and reports changed", rc == 0 and txt.startswith("changed"), txt)

    def recs(out, src, stem, size):
        p = os.path.join(out, src, f"size={size}", f"{stem}.jsonl.gz")
        return [l for l in gzip.open(p, "rb").read().split(b"\n") if l]

    counts = {s: (len(recs(out1, "openalex", "openalex-works", s)), len(recs(out1, "openalex", "openalex-authors", s)),
                  len(recs(out1, "crossref", "crossref-works", s)), len(recs(out1, "orcid", "orcid-records", s)))
              for s in spec}
    # works: n3 -> 3, n6 -> 6, full -> 9 (s10 not in OpenAlex; foreign dropped)
    # authors: A1..Ak plus A100 shared; A555 never
    # crossref: 3, 6, 8; orcid: 2, 5, 8 (stray 0099 dropped)
    check("filter: per-size counts", counts == {"n3": (3, 4, 3, 2), "n6": (6, 7, 6, 5), "full": (9, 10, 8, 8)}, str(counts))
    nested = all(set(recs(out1, a, b, "n3")) <= set(recs(out1, a, b, "n6")) <= set(recs(out1, a, b, "full"))
                 for a, b in (("openalex", "openalex-works"), ("openalex", "openalex-authors"),
                              ("crossref", "crossref-works"), ("orcid", "orcid-records")))
    check("filter: outputs are nested (n3 <= n6 <= full) for every file", nested)
    check("filter: foreign work, unreferenced author and stray ORCID are dropped",
          b"foreign" not in b"".join(recs(out1, "openalex", "openalex-works", "full"))
          and b"A555" not in b"".join(recs(out1, "openalex", "openalex-authors", "full"))
          and b"0099" not in b"".join(recs(out1, "orcid", "orcid-records", "full")))
    m = json.load(open(os.path.join(out1, "filter-manifest.json")))
    pv = json.load(open(os.path.join(out1, "openalex", "size=n6", "openalex-works.jsonl.gz.provenance.json")))
    check("filter: manifest and provenance carry counts, match rate, source sha and label",
          m["per_size"]["n6"]["files"]["openalex-works"]["match_rate"] == 1.0
          and m["per_size"]["full"]["files"]["openalex-works"]["match_rate"] == 0.9
          and pv["label"] == "FIXTURE" and pv["records_kept"] == 6 and len(pv["source_file_sha256"]) == 64
          and pv["list"] == "dois.txt" and pv["list_count"] == 6, json.dumps(pv))
    f = os.path.join(out1, "crossref", "size=n3", "crossref-works.jsonl.gz")
    want = hashlib.sha256(open(f, "rb").read()).hexdigest()
    check("filter: .sha256 sidecar matches the file", open(f + ".sha256").read().split()[0] == want)
    rc, txt = run(*base, "--out-dir", out1)
    check("filter: rerun is idempotent (unchanged)", rc == 0 and txt.startswith("unchanged"), txt)
    rc, _ = run(*base, "--out-dir", out2)
    check("filter: deterministic (second output dir is byte-identical)", rc == 0 and tree(out1) == tree(out2))
    rc, txt = run(*base, "--out-dir", os.path.join(tmp, "out3"), "--sizes", "n3,full")
    check("filter: --sizes subset works", rc == 0 and "n6" not in txt)

    # refusals
    bad_sub = os.path.join(tmp, "badsub")
    os.makedirs(os.path.join(bad_sub, "n3")), os.makedirs(os.path.join(bad_sub, "full"))
    open(os.path.join(bad_sub, "n3", "dois.txt"), "w").write("10.99999/zz\n")
    open(os.path.join(bad_sub, "full", "dois.txt"), "w").write("10.99999/s1\n")
    rc, txt = run("--subset-root", bad_sub, "--enrich-dir", enr, "--label", "FIXTURE", "--out-dir", os.path.join(tmp, "o4"))
    check("filter: non-nested id lists are refused", rc != 0 and "not nested" in txt, txt)
    p = os.path.join(enr, "crossref", "crossref-works.jsonl.gz.provenance.json")
    prov = json.load(open(p))
    prov["complete"] = False
    json.dump(prov, open(p, "w"))
    rc, txt = run(*base, "--out-dir", os.path.join(tmp, "o5"))
    check("filter: incomplete input is refused", rc != 0 and "complete is not true" in txt, txt)
    rc, _ = run(*base, "--out-dir", os.path.join(tmp, "o6"), "--allow-incomplete")
    check("filter: --allow-incomplete accepts it", rc == 0)
    prov["complete"] = True
    prov["sha256"] = "0" * 64
    json.dump(prov, open(p, "w"))
    rc, txt = run(*base, "--out-dir", os.path.join(tmp, "o7"))
    check("filter: sha256 mismatch with provenance is refused", rc != 0 and "differs" in txt, txt)
    os.remove(p)
    rc, txt = run(*base, "--out-dir", os.path.join(tmp, "o8"))
    check("filter: missing provenance is refused", rc != 0 and "missing provenance" in txt, txt)
    rc, _ = run("--subset-root", sub, "--enrich-dir", enr, "--out-dir", os.path.join(tmp, "o9"))
    check("filter: --label is required", rc != 0)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
