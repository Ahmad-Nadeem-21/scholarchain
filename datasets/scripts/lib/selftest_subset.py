"""Offline self-test of subset_dblp.py (FIXTURE only). Run by datasets/scripts/selftest.sh.

Builds a synthetic DBLP-like dump (keys under conf/synth*, journals/synthj, journals/corr,
reference/; example.invalid hosts; DOI prefix 10.99999; ORCID 0000-0000-*), then checks:
rule filtering (type, years, include, exclude incl. journals/corr and reference/, segment
boundary), count mode, nested exact sizes (10 < 30 < 60 < full) that are subsets of each other,
selection by hash and not file order, determinism and idempotence (identical bytes, "unchanged"),
different seed -> different selection, prolog and record bytes kept, sidecars, gzip output
parses, truncated input, shipped candidate slice files load, and the CLI rejects a missing label.
Prints PASS/FAIL lines; exit 1 on any failure.
"""

from __future__ import annotations

import gzip
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
TOOL = os.path.join(HERE, "subset_dblp.py")
SUBSETS_DIR = os.path.join(os.path.dirname(os.path.dirname(HERE)), "subsets")
sys.path.insert(0, HERE)

failed = 0


def check(name: str, cond: bool, detail: str = "") -> None:
    global failed
    if cond:
        print(f"PASS {name}")
    else:
        failed += 1
        print(f"FAIL {name} {detail}")


def run(*args: str):
    p = subprocess.run([sys.executable, TOOL, *args], capture_output=True, text=True, encoding="utf-8")
    return p.returncode, p.stdout, p.stderr


PROLOG = ('<?xml version="1.0" encoding="ISO-8859-1"?>\n<!DOCTYPE dblp SYSTEM "dblp.dtd">\n'
          '<!-- synthetic fixture -->\n')


def record(tag: str, key: str, year, doi=None, orcid=None, extra="") -> str:
    ee = f"<ee>https://doi.org/{doi}</ee>" if doi else "<ee>https://example.invalid/x</ee>"
    au = (f'<author orcid="{orcid}">Synthetic Author {key}</author>' if orcid
          else f"<author>Synthetic Author {key}</author>")
    yr = f"<year>{year}</year>" if year is not None else ""
    return (f'<{tag} mdate="2020-01-01" key="{key}">{au}<title>T {key} &amp; &#233;.</title>{yr}{ee}{extra}</{tag}>')


def build_fixture(path: str) -> dict:
    recs = []
    expect_in = []
    n = 0
    for year in range(2012, 2025):
        for i in range(12):
            n += 1
            # conf/synthdb: inproceedings, selected when 2015..2023
            k = f"conf/synthdb/S{year}x{i}"
            orcid = f"0000-0000-0000-{n:03d}"[:19] if i % 5 == 0 else None
            recs.append(record("inproceedings", k, year, doi=f"10.99999/Synth.{year}.{i}" if i % 2 == 0 else None,
                               orcid=("0000-0000-0000-000X" if orcid else None)))
            if 2015 <= year <= 2023:
                expect_in.append(k)
            # journals/synthj: article, selected when 2015..2023
            k = f"journals/synthj/J{year}x{i}"
            recs.append(record("article", k, year))
            if 2015 <= year <= 2023:
                expect_in.append(k)
        # excluded / outside classes, every year
        recs.append(record("article", f"journals/corr/abs-{year}-0001", year))
        recs.append(record("incollection", f"reference/Syn/R{year}", year))
        recs.append(record("inproceedings", f"conf/synthdbx/Z{year}", year))   # prefix boundary
        recs.append(record("inproceedings", f"conf/other/O{year}", year))
        recs.append(record("proceedings", f"conf/synthdb/P{year}", year))      # wrong type
    recs.append(record("article", "conf/synthdb/NoYear", None))                # no year
    recs.append('<www mdate="2020-01-01" key="homepages/synth/p1"><author>Synthetic P</author></www>')
    body = PROLOG + "<dblp>\n"
    # several records per line on purpose
    for i in range(0, len(recs), 3):
        body += "".join(recs[i:i + 3]) + "\n"
    body += "</dblp>\n"
    with open(path, "w", encoding="latin-1", newline="\n") as f:
        f.write(body)
    return {"recs": recs, "expect_in": sorted(expect_in)}


RULE = """kind: candidate-slice
rule_id: synth-slice
status: candidate
years: {from: 2015, to: 2023}
types: [article, inproceedings]
include_key_prefixes: [conf/synthdb, journals/synthj]
exclude_key_prefixes: [journals/corr, reference]
record_limit: 90
seed: selftest-seed
"""
RULE_OTHER = RULE.replace("synth-slice", "synth-other").replace("conf/synthdb, journals/synthj", "conf/other")
RULE_ALL = """kind: candidate-slice
rule_id: synth-all
years: {from: 2022, to: 2023}
types: [article, inproceedings]
include_key_prefixes: []
exclude_key_prefixes: [journals/corr, reference]
record_limit: 20
seed: selftest-seed
"""


def read_lines(p: str) -> list[str]:
    with open(p, encoding="utf-8") as f:
        return [l for l in f.read().split("\n") if l]


def main() -> int:
    tmp = tempfile.mkdtemp(prefix="scholarchain-subset-selftest.")
    dump = os.path.join(tmp, "fixture.xml")
    fx = build_fixture(dump)
    gz_dump = os.path.join(tmp, "fixture.xml.gz")
    with open(dump, "rb") as f, gzip.open(gz_dump, "wb") as g:
        g.write(f.read())
    rule = os.path.join(tmp, "synth-slice.yaml")
    other = os.path.join(tmp, "synth-other.yaml")
    allr = os.path.join(tmp, "synth-all.yaml")
    for p, t in ((rule, RULE), (other, RULE_OTHER), (allr, RULE_ALL)):
        with open(p, "w", encoding="utf-8") as f:
            f.write(t)

    # count mode
    cj = os.path.join(tmp, "counts.json")
    rc, out, err = run("count", "--in", gz_dump, "--slices", rule, other, allr, "--out", cj,
                       "--label", "FIXTURE", "--target-min", "100", "--target-max", "300")
    check("count: exit 0", rc == 0, err)
    c = json.load(open(cj, encoding="utf-8"))
    s = c["slices"]["synth-slice"]
    check("count: label is FIXTURE", c["label"] == "FIXTURE")
    check("count: slice size = expected in-range selected works", s["works"] == len(fx["expect_in"]),
          f"{s['works']} != {len(fx['expect_in'])}")
    check("count: years limited to 2015..2023", sorted(s["by_year"]) == [str(y) for y in range(2015, 2024)])
    check("count: by_type has only article and inproceedings", sorted(s["by_type"]) == ["article", "inproceedings"])
    check("count: journals/corr, reference/, conf/synthdbx and proceedings are not counted",
          "journals/corr" not in s["by_venue_prefix"] and "reference/Syn" not in s["by_venue_prefix"]
          and "conf/synthdbx" not in s["by_venue_prefix"])
    check("count: DOI coverage counted", s["doi"]["works_with_doi"] == 6 * 9 and s["doi"]["share"] is not None,
          str(s["doi"]))
    check("count: ORCID coverage counted", s["orcid"]["works_with_orcid_attribute"] == 3 * 9, str(s["orcid"]))
    check("count: in_target_range computed", s["in_target_range"] is True and s["works_after_record_limit"] == 90,
          str(s["works_after_record_limit"]))
    check("count: prefix totals cover any year and type (proceedings counted)",
          c["include_prefix_totals_any_year_any_type"]["conf/synthdb"] == 13 * 12 + 13 + 1,
          str(c["include_prefix_totals_any_year_any_type"]))
    check("count: all-venue slice has no include prefixes and 2022-2023 only",
          sorted(c["slices"]["synth-all"]["by_year"]) == ["2022", "2023"])
    check("count: sidecars written", os.path.isfile(cj + ".sha256") and os.path.isfile(cj + ".provenance.json"))

    # build mode
    out_dir = os.path.join(tmp, "out")
    args = ["build", "--in", dump, "--rule", rule, "--out-dir", out_dir, "--label", "FIXTURE",
            "--sizes", "10,30,60,500"]
    rc, out1, err = run(*args)
    check("build: exit 0", rc == 0, err)
    full = read_lines(os.path.join(out_dir, "full", "keys.txt"))
    k10 = read_lines(os.path.join(out_dir, "n10", "keys.txt"))
    k30 = read_lines(os.path.join(out_dir, "n30", "keys.txt"))
    k60 = read_lines(os.path.join(out_dir, "n60", "keys.txt"))
    check("build: exact nested sizes 10/30/60/full(record_limit 90)", [len(k10), len(k30), len(k60), len(full)] == [10, 30, 60, 90],
          str([len(k10), len(k30), len(k60), len(full)]))
    check("build: size above the slice is skipped, not duplicated", not os.path.exists(os.path.join(out_dir, "n500")))
    check("build: 10 subset of 30 subset of 60 subset of full",
          set(k10) <= set(k30) <= set(k60) <= set(full))
    check("build: every selected key is in the expected slice", set(full) <= set(fx["expect_in"]))
    check("build: no corr/reference/boundary/proceedings key", not any(
        k.startswith(("journals/corr", "reference", "conf/synthdbx", "conf/other")) or "/P20" in k for k in full))
    # selection is by hash, not file order: the 90 selected are not simply the first 90 in file order
    first90 = [k for k in [r.split('key="')[1].split('"')[0] for r in fx["recs"]] if k in set(fx["expect_in"])][:90]
    check("build: selection is not the first N in file order", set(full) != set(first90))
    years = {}
    for k in k30:
        y = int(k.split("/")[-1][1:5]) if k.startswith(("conf/synthdb/S", "journals/synthj/J")) else 0
        years[y] = years.get(y, 0) + 1
    check("build: n30 spans multiple years", len(years) >= 5, str(years))

    # xml output: prolog and record bytes kept, well-formed
    with gzip.open(os.path.join(out_dir, "n30", "dblp-subset.xml.gz"), "rb") as g:
        xml30 = g.read()
    check("build: prolog (XML declaration, DOCTYPE) kept byte for byte", xml30.startswith(PROLOG.encode("latin-1") + b"<dblp>\n"))
    original = {r.split('key="')[1].split('"')[0]: r.encode("latin-1") for r in fx["recs"]}
    check("build: record bytes unchanged", all(original[k] in xml30 for k in k30))
    try:
        root = ET.fromstring(xml30)
        check("build: output parses and has 30 records", len(list(root)) == 30, str(len(list(root))))
    except ET.ParseError as e:
        check("build: output parses", False, str(e))
    # file order preserved inside a subset
    order_in_file = [k for k in original if k in set(k30)]
    check("build: records stay in input file order", order_in_file == k30)

    # lists and sidecars
    dois = read_lines(os.path.join(out_dir, "n30", "dois.txt"))
    check("build: dois.txt sorted, unique, lower-case, synthetic prefix",
          dois == sorted(set(dois)) and all(d == d.lower() and d.startswith("10.99999/") for d in dois), str(dois[:3]))
    orcids = read_lines(os.path.join(out_dir, "full", "orcids.txt"))
    check("build: orcids.txt holds bare upper-case iDs", orcids == ["0000-0000-0000-000X"], str(orcids))
    for f in ("dblp-subset.xml.gz", "keys.txt", "dois.txt", "orcids.txt", "counts.json"):
        p = os.path.join(out_dir, "n30", f)
        sha_line = open(p + ".sha256", encoding="utf-8").read().split()
        prov = json.load(open(p + ".provenance.json", encoding="utf-8"))
        ok = (sha_line[0] == hashlib.sha256(open(p, "rb").read()).hexdigest() and sha_line[1] == f
              and prov["sha256"] == sha_line[0] and prov["label"] == "FIXTURE" and prov["seed"] == "selftest-seed"
              and prov["rule_id"] == "synth-slice" and prov["input"] == "fixture.xml")
        check(f"build: sidecars for {f}", ok)
    counts30 = json.load(open(os.path.join(out_dir, "n30", "counts.json"), encoding="utf-8"))
    check("build: counts.json matches subset", counts30["works"] == 30 and counts30["label"] == "FIXTURE")

    # determinism / idempotence
    before = {os.path.relpath(os.path.join(d, f), out_dir): hashlib.sha256(open(os.path.join(d, f), "rb").read()).hexdigest()
              for d, _, fs in os.walk(out_dir) for f in fs}
    rc, out2, err = run(*args)
    after = {os.path.relpath(os.path.join(d, f), out_dir): hashlib.sha256(open(os.path.join(d, f), "rb").read()).hexdigest()
             for d, _, fs in os.walk(out_dir) for f in fs}
    check("build: rerun leaves every output byte-identical", rc == 0 and before == after)
    check("build: rerun reports unchanged", "unchanged" in out2 and "written" not in out2.replace("unchanged", ""), out2)
    check("build: no spool or temp file left", not any(f.startswith(".") for _, _, fs in os.walk(out_dir) for f in fs)
          and not os.path.exists(os.path.join(out_dir, ".spool.part")))
    # D-07 item 7: uncompressed subset files
    def tree(root):
        return {os.path.relpath(os.path.join(d, f), root): hashlib.sha256(open(os.path.join(d, f), "rb").read()).hexdigest()
                for d, _, fs in os.walk(root) for f in fs}

    sizes_present = ["n10", "n30", "n60", "full"]
    xml_ok = True
    for name in sizes_present:
        gzp = os.path.join(out_dir, name, "dblp-subset.xml.gz")
        xmlp = os.path.join(out_dir, name, "dblp-subset.xml")
        xml_ok &= os.path.isfile(xmlp) and gzip.decompress(open(gzp, "rb").read()) == open(xmlp, "rb").read()
    check("build: dblp-subset.xml exists per size and equals the decompressed .xml.gz byte for byte", xml_ok)
    xml_full = open(os.path.join(out_dir, "n30", "dblp-subset.xml"), "rb").read()
    check("build: uncompressed file keeps the prolog and parses with 30 records",
          xml_full.startswith(PROLOG.encode("latin-1") + b"<dblp>\n") and len(list(ET.fromstring(xml_full))) == 30)
    bm = json.load(open(os.path.join(out_dir, "build-manifest.json"), encoding="utf-8"))
    ent = {e["name"]: e for e in bm["subsets"]}
    ok_bm = True
    for name in sizes_present:
        xmlp = os.path.join(out_dir, name, "dblp-subset.xml")
        gzp = os.path.join(out_dir, name, "dblp-subset.xml.gz")
        e = ent[name]
        ok_bm &= (e["xml_sha256"] == hashlib.sha256(open(xmlp, "rb").read()).hexdigest()
                  and e["xml_bytes"] == os.path.getsize(xmlp)
                  and e["xml_gz_sha256"] == hashlib.sha256(open(gzp, "rb").read()).hexdigest()
                  and e["xml_gz_bytes"] == os.path.getsize(gzp))
        sha_line = open(xmlp + ".sha256", encoding="utf-8").read().split()
        prov = json.load(open(xmlp + ".provenance.json", encoding="utf-8"))
        ok_bm &= (sha_line == [e["xml_sha256"], "dblp-subset.xml"] and prov["sha256"] == e["xml_sha256"]
                  and prov["bytes"] == e["xml_bytes"] and prov["xml_gz_sha256"] == e["xml_gz_sha256"]
                  and prov["xml_gz_bytes"] == e["xml_gz_bytes"] and prov["label"] == "FIXTURE")
    check("build: build-manifest and sidecars record sha256 and bytes of both .xml and .xml.gz", ok_bm)
    check("build: no uncompressed file or temp left from a failed decompress",
          not any(f.endswith(".xml.part") for _, _, fs in os.walk(out_dir) for f in fs))
    # materialize rebuilds the same files from an older build that has no xml (copy, strip, rerun)
    out_mat = os.path.join(tmp, "out-mat")
    shutil.copytree(out_dir, out_mat)
    for d, _, fs in os.walk(out_mat):
        for f in fs:
            if f.startswith("dblp-subset.xml") and not f.startswith("dblp-subset.xml.gz"):
                os.remove(os.path.join(d, f))
    bmp = os.path.join(out_mat, "build-manifest.json")
    m_old = json.load(open(bmp, encoding="utf-8"))
    m_old.pop("uncompressed_xml")
    for e in m_old["subsets"]:
        for k in ("xml_gz_bytes", "xml_sha256", "xml_bytes"):
            e.pop(k)
    open(bmp, "w", encoding="utf-8", newline="\n").write(json.dumps(m_old, indent=2, ensure_ascii=False) + "\n")
    rc, o_m, err = run("materialize", "--dir", out_mat)
    check("materialize: exit 0 and writes the xml files", rc == 0 and "written" in o_m, err + o_m)
    check("materialize: result is byte-identical to a fresh build (every file, sidecars and manifest)",
          tree(out_mat) == tree(out_dir))
    rc, o_m2, err = run("materialize", "--dir", out_mat)
    check("materialize: rerun reports unchanged and changes nothing", rc == 0 and "written" not in o_m2.replace("unchanged", "")
          and tree(out_mat) == tree(out_dir), o_m2)
    # gz input gives the same selection
    out_gz = os.path.join(tmp, "out-gz")
    rc, _, err = run("build", "--in", gz_dump, "--rule", rule, "--out-dir", out_gz, "--label", "FIXTURE",
                     "--sizes", "10,30,60")
    check("build: gzip input gives identical keys", rc == 0 and read_lines(os.path.join(out_gz, "n30", "keys.txt")) == k30, err)
    check("build: gzip input gives a byte-identical dblp-subset.xml",
          open(os.path.join(out_gz, "n30", "dblp-subset.xml"), "rb").read() == xml_full)
    # seed changes selection
    out_seed = os.path.join(tmp, "out-seed")
    rc, _, err = run("build", "--in", dump, "--rule", rule, "--out-dir", out_seed, "--label", "FIXTURE",
                     "--sizes", "10,30,60", "--seed", "another-seed")
    k30s = read_lines(os.path.join(out_seed, "n30", "keys.txt"))
    check("build: a different seed gives a different selection, recorded in provenance",
          rc == 0 and set(k30s) != set(k30) and json.load(open(os.path.join(out_seed, "n30", "keys.txt.provenance.json")))["seed"] == "another-seed", err)
    # the all-venues rule needs a limit or the explicit flag
    rc, _, err = run("build", "--in", dump, "--rule", allr, "--out-dir", os.path.join(tmp, "out-all"),
                     "--label", "FIXTURE", "--sizes", "5,10")
    kall = read_lines(os.path.join(tmp, "out-all", "full", "keys.txt"))
    check("build: all-venue rule with record_limit 20 -> full=20, only 2022-2023, no corr/reference",
          rc == 0 and len(kall) == 20 and all(("2022" in k or "2023" in k) for k in kall)
          and not any(k.startswith(("journals/corr", "reference")) for k in kall), err + str(kall[:3]))
    rc, _, err = run("build", "--in", dump, "--rule", allr, "--out-dir", os.path.join(tmp, "out-all2"),
                     "--label", "FIXTURE", "--record-limit", "7", "--sizes", "3")
    check("build: --record-limit override caps full", rc == 0 and len(read_lines(os.path.join(tmp, "out-all2", "full", "keys.txt"))) == 7, err)

    # truncated gzip input still yields complete records and flags truncation
    raw = open(gz_dump, "rb").read()
    trunc = os.path.join(tmp, "trunc.xml.gz")
    open(trunc, "wb").write(raw[: len(raw) * 2 // 3])
    rc, _, err = run("count", "--in", trunc, "--slices", rule, "--out", os.path.join(tmp, "ct.json"), "--label", "FIXTURE")
    ct = json.load(open(os.path.join(tmp, "ct.json"), encoding="utf-8"))
    check("count: truncated input is flagged and counts fewer works", rc == 0 and ct["input_truncated"] is True
          and 0 < ct["slices"]["synth-slice"]["works"] < s["works"], err)

    # CLI guards
    rc, _, err = run("count", "--in", dump, "--slices", rule, "--out", os.path.join(tmp, "x.json"))
    check("cli: missing --label is refused (M5)", rc != 0 and "--label" in err)
    bad_rule = os.path.join(tmp, "bad.yaml")
    open(bad_rule, "w").write(RULE.replace("[article, inproceedings]", "[bogus]"))
    rc, _, err = run("count", "--in", dump, "--slices", bad_rule, "--out", os.path.join(tmp, "x.json"), "--label", "FIXTURE")
    check("cli: type outside the DTD record set is refused", rc != 0 and "types must be" in err)
    unb = os.path.join(tmp, "unb.yaml")
    open(unb, "w").write(RULE_ALL.replace("record_limit: 20", "record_limit: null"))
    rc, _, err = run("build", "--in", dump, "--rule", unb, "--out-dir", os.path.join(tmp, "o3"), "--label", "FIXTURE")
    check("cli: a rule selecting every key with no record_limit is refused", rc != 0 and "allow-unbounded" in err)

    # shipped candidate slices
    import subset_dblp  # noqa: E402
    shipped = sorted(f for f in os.listdir(SUBSETS_DIR) if f.endswith(".yaml"))
    ok_all = len(shipped) >= 3
    for f in shipped:
        r = subset_dblp.Rule(os.path.join(SUBSETS_DIR, f))
        ok_all &= (("journals/corr" in r.exclude_set) and ("reference" in r.exclude_set)
                   and r.record_limit is not None and r.status in ("candidate", "frozen-dblp-subset-v1"))
        ok_all &= len(set(r.include)) == len(r.include)
    check(f"shipped slices ({len(shipped)} files) load, exclude journals/corr and reference/, have a limit", ok_all)

    print(f"\nselftest_subset: {failed} failed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
