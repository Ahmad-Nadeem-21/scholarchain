"""Offline self-test of fetch_enrichment.py (FIXTURE only). Run by datasets/scripts/selftest.sh.

Starts a loopback HTTP server (127.0.0.1, random port) that imitates the OpenAlex, Crossref and
ORCID response shapes with synthetic records (DOI prefix 10.99999, ORCID 0000-0000-*, hosts
example.invalid). No other network access. Checks bounded + resumable + idempotent behaviour,
batching, 429 retry, redirect refusal, credential/mailto hygiene (dummy values must appear in
requests but in no output file), sidecars, match counts, Crossref multi-DOI probe fallback,
ORCID trimming (privacy), and the rate/limit guards.
"""

from __future__ import annotations

import gzip
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
TOOL = os.path.join(HERE, "fetch_enrichment.py")
DUMMY_KEY = "selftest-dummy-openalex-key-7f3a"
DUMMY_MAIL = "selftest-contact@example.invalid"
DUMMY_TOKEN = "selftest-dummy-orcid-token-91bc"

DOIS = [f"10.99999/syn.{i}" for i in range(1, 8)]          # d1..d7
OA_HAVE = DOIS[:5]                                        # d6, d7 unmatched in OpenAlex
CR_HAVE = [DOIS[0], DOIS[1], DOIS[3], DOIS[5]]
ORCIDS = ["0000-0000-0000-0001", "0000-0000-0000-0002", "0000-0000-0000-0003", "0000-0000-0000-0004"]

LOG: list[dict] = []
STATE = {"crossref_multi": "or", "fail429_once": True}
LOCK = threading.Lock()


def oa_work(i: int, doi: str) -> dict:
    return {"id": f"https://openalex.org/W{1000 + i}", "doi": f"https://doi.org/{doi}", "title": f"Synthetic work {i}",
            "display_name": f"Synthetic work {i}", "publication_year": 2020, "type": "article",
            "primary_location": {"source": {"id": "https://openalex.org/S1", "display_name": "Synthetic Venue"}},
            "authorships": [{"author": {"id": f"https://openalex.org/A{i}", "display_name": f"Synthetic Author {i}",
                                         "orcid": None},
                             "raw_author_name": f"Synthetic Author {i}", "institutions": []},
                            {"author": {"id": "https://openalex.org/A6", "display_name": "Synthetic Author 6",
                                         "orcid": None}, "raw_author_name": "Synthetic Author 6", "institutions": []}],
            "topics": [], "cited_by_count": 5}


def cr_item(doi: str) -> dict:
    it = {"DOI": doi.upper(), "type": "journal-article", "title": ["Synthetic CR " + doi],
          "container-title": ["Synthetic Journal"], "issued": {"date-parts": [[2020, 5]]},
          "author": [{"given": "Syn", "family": "Author", "ORCID": "http://orcid.org/0000-0000-0000-0001",
                      "affiliation": [{"name": "Synthetic University"}]}],
          "reference": [{"key": "r1"}], "abstract": "<p>copyrighted</p>", "publisher": "Synthetic Press"}
    if doi == DOIS[0]:
        it["issued"] = {"date-parts": [[None]]}
    return it


ORCID_FULL = {
    "orcid-identifier": {"uri": "https://orcid.org/0000-0000-0000-0001", "path": "0000-0000-0000-0001", "host": "orcid.org"},
    "preferences": {"locale": "en"},
    "person": {"name": {"given-names": {"value": "Syn"}, "family-name": {"value": "Author"},
                        "credit-name": {"value": "S. Author"}},
               "emails": {"email": [{"email": "private@example.invalid"}]},
               "addresses": {"address": [{"country": {"value": "XX"}}]},
               "biography": {"content": "private biography text"}},
    "activities-summary": {
        "employments": {"affiliation-group": [{"summaries": [{"employment-summary": {
            "organization": {"name": "Synthetic University", "address": {"city": "Nowhere"}},
            "department-name": "Dept of Privacy", "role-title": "Secret role",
            "start-date": {"year": {"value": "2018"}}, "end-date": None, "put-code": 1}}]}]},
        "educations": {"affiliation-group": [{"summaries": [{"education-summary": {"organization": {"name": "Edu U"}}}]}]},
        "works": {"group": [{"work-summary": [{"title": {"title": {"value": "Private work title"}}}]}]}},
}


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):  # silence
        pass

    def reply(self, code, obj=None, headers=None):
        body = json.dumps(obj).encode() if obj is not None else b""
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        with LOCK:
            LOG.append({"path": u.path, "query": u.query, "auth": self.headers.get("Authorization"),
                        "ua": self.headers.get("User-Agent"), "accept": self.headers.get("Accept")})
            first_429 = STATE["fail429_once"] and u.path.startswith("/oa/works")
            if first_429:
                STATE["fail429_once"] = False
        p = u.path
        if p.startswith("/redir"):
            self.reply(302, headers={"Location": "http://127.0.0.1:9/elsewhere"})
        elif p == "/oa/works":
            if first_429:
                return self.reply(429, {"error": "slow down"}, {"Retry-After": "0"})
            vals = q["filter"][0].split("doi:", 1)[1].split("|")
            wanted = [v.replace("https://doi.org/", "") for v in vals]
            res = [oa_work(DOIS.index(d) + 1, d) for d in wanted if d in OA_HAVE]
            self.reply(200, {"meta": {"count": len(res), "page": 1, "per_page": 100, "cost_usd": 0.0001}, "results": res})
        elif p == "/oa/authors":
            f = q["filter"][0]
            assert f.startswith("openalex:"), f
            ids = f.split(":", 1)[1].split("|")
            res = [{"id": f"https://openalex.org/{a}", "orcid": None, "display_name": f"Synthetic Author {a}",
                    "works_count": 3, "last_known_institutions": []} for a in ids if a != "A6"]
            self.reply(200, {"meta": {"count": len(res), "cost_usd": 0.0001}, "results": res})
        elif p == "/cr/works":
            vals = [v.split("doi:", 1)[1] for v in q["filter"][0].split(",")]
            if len(vals) > 1 and STATE["crossref_multi"] == "and":
                return self.reply(200, {"status": "ok", "message": {"total-results": 0, "items": []}})
            items = [cr_item(v) for v in vals if v in CR_HAVE]
            self.reply(200, {"status": "ok", "message": {"total-results": len(items), "items": items}})
        elif p.startswith("/cr/works/"):
            d = urllib.parse.unquote(p[len("/cr/works/"):])
            if d in CR_HAVE:
                self.reply(200, {"status": "ok", "message": cr_item(d)})
            else:
                self.reply(404, {"status": "failed"})
        elif p.startswith("/orcid/") and p.endswith("/record"):
            i = p.split("/")[2]
            if i == ORCIDS[0]:
                self.reply(200, ORCID_FULL)
            elif i == ORCIDS[1]:
                self.reply(404, {"error": "not found"})
            elif i == ORCIDS[2]:
                self.reply(409, {"error": "locked"})
            else:
                self.reply(200, {"orcid-identifier": {"path": i, "uri": "https://orcid.org/" + i},
                                 "person": {"name": None}})
        else:
            self.reply(404, {"error": "unknown path " + p})


def run(args, env_extra=None, timeout=120):
    env = {k: v for k, v in os.environ.items() if k not in ("OPENALEX_API_KEY", "CROSSREF_MAILTO", "ORCID_ACCESS_TOKEN")}
    env.update(env_extra or {})
    p = subprocess.run([sys.executable, TOOL, *args], capture_output=True, text=True, encoding="utf-8", env=env,
                       timeout=timeout)
    return p.returncode, p.stdout, p.stderr


failed = 0


def check(name, cond, detail=""):
    global failed
    if cond:
        print(f"PASS {name}")
    else:
        failed += 1
        print(f"FAIL {name} {detail}")


def tree_hash(root):
    return {os.path.relpath(os.path.join(d, f), root): hashlib.sha256(open(os.path.join(d, f), "rb").read()).hexdigest()
            for d, _, fs in os.walk(root) for f in fs}


def gz_lines(p):
    with gzip.open(p, "rt", encoding="utf-8") as f:
        return [json.loads(l) for l in f if l.strip()]


def n_requests(prefix):
    with LOCK:
        return sum(1 for r in LOG if r["path"].startswith(prefix))


def main() -> int:
    srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{port}"
    tmp = tempfile.mkdtemp(prefix="scholarchain-fetch-selftest.")
    sub = os.path.join(tmp, "subset")
    os.makedirs(sub)
    open(os.path.join(sub, "dois.txt"), "w").write("\n".join(DOIS) + "\n")
    open(os.path.join(sub, "orcids.txt"), "w").write("\n".join(ORCIDS) + "\n")
    out = os.path.join(tmp, "out")
    common = ["--subset-dir", sub, "--out-dir", out, "--label", "FIXTURE", "--backoff-base", "0.01"]
    oa = ["openalex", *common, "--rps", "200", "--base-url", base + "/oa", "--batch-size", "2", "--workers", "1"]
    env_oa = {"OPENALEX_API_KEY": DUMMY_KEY}

    # guards
    rc, _, err = run(["openalex", *common, "--base-url", "http://example.invalid", "--batch-size", "2"])
    check("guard: plain http to a non-loopback host is refused", rc != 0 and "https" in err)
    rc, _, err = run(["openalex", *common, "--base-url", base + "/oa", "--batch-size", "101"])
    check("guard: openalex batch size above 100 is refused", rc != 0 and "<= 100" in err)
    rc, _, err = run(["crossref", *common, "--base-url", base + "/cr"])
    check("guard: crossref without CROSSREF_MAILTO and without --anonymous is refused", rc != 0 and "CROSSREF_MAILTO" in err)
    rc, _, err = run(["orcid", "--subset-dir", sub, "--out-dir", out, "--label", "FIXTURE", "--rps", "13",
                      "--base-url", base + "/orcid"])
    check("guard: orcid rps above 12 is refused", rc != 0 and "12" in err)
    rc, _, err = run(["openalex", "--subset-dir", sub, "--out-dir", out, "--base-url", base + "/oa"])
    check("guard: missing --label is refused (M5)", rc != 0 and "--label" in err)
    before = len(LOG)
    rc, o, _ = run([*oa, "--dry-run"], env_oa)
    check("dry-run: prints a plan, makes no request, writes nothing", rc == 0 and "plan works" in o and len(LOG) == before
          and not os.path.exists(out))
    rc, _, err = run(["openalex", *common, "--base-url", base + "/redir", "--batch-size", "2", "--workers", "1"], env_oa)
    check("redirect: refused (auth header must not follow it), exit 3", rc == 3 and "HTTP 302" in err, err)

    # openalex: bounded run, then resume
    rc, o, err = run([*oa, "--max-requests", "1"], env_oa)
    parts = [f for f in os.listdir(os.path.join(out, "openalex", "parts")) if f.endswith(".jsonl")]
    check("openalex: --max-requests stops after the first unit (soft cap)", rc == 0 and len(parts) == 1, o + err)
    prov = json.load(open(os.path.join(out, "openalex", "openalex-works.jsonl.gz.provenance.json")))
    check("openalex: partial output is flagged incomplete with a stop reason",
          prov["complete"] is False and "max-requests" in (prov["stop_reason"] or ""))
    first_batch_requests = sum(1 for r in LOG if r["path"] == "/oa/works" and "syn.1" in urllib.parse.unquote(r["query"]))
    check("openalex: 429 was retried (first batch requested twice)", first_batch_requests == 2, str(first_batch_requests))
    rc, o, err = run(oa, env_oa)
    check("openalex: resume completes works and authors", rc == 0 and "units resumed from disk: 1" in o, o + err)
    again = sum(1 for r in LOG if r["path"] == "/oa/works" and "syn.1" in urllib.parse.unquote(r["query"]))
    check("openalex: resume did not refetch the finished unit", again == first_batch_requests, str(again))
    works = gz_lines(os.path.join(out, "openalex", "openalex-works.jsonl.gz"))
    authors = gz_lines(os.path.join(out, "openalex", "openalex-authors.jsonl.gz"))
    check("openalex: 5 of 7 DOIs matched, 5 work records", len(works) == 5, str(len(works)))
    check("openalex: authors fetched for the IDs found in works (A1-A5; A6 unknown to the server)", len(authors) == 5,
          str(len(authors)))
    pw = json.load(open(os.path.join(out, "openalex", "openalex-works.jsonl.gz.provenance.json")))
    check("openalex: provenance counts, label, completeness",
          pw["ids_found"] == 5 and pw["ids_not_found"] == 2 and pw["complete"] is True and pw["label"] == "FIXTURE"
          and pw["input_list"]["count"] == 7 and pw["records"] == 5, json.dumps(pw)[:300])
    unm = open(os.path.join(out, "openalex", "openalex-works.unmatched-dois.txt")).read().split()
    check("openalex: unmatched DOI list is d6, d7", unm == [DOIS[5], DOIS[6]], str(unm))
    pa = json.load(open(os.path.join(out, "openalex", "openalex-authors.jsonl.gz.provenance.json")))
    check("openalex: authors provenance records the derived ID list", pa["input_list"]["count"] == 6, str(pa["input_list"]))
    sha = open(os.path.join(out, "openalex", "openalex-works.jsonl.gz.sha256")).read().split()
    check("openalex: .sha256 sidecar matches the file", sha[0] == hashlib.sha256(
        open(os.path.join(out, "openalex", "openalex-works.jsonl.gz"), "rb").read()).hexdigest()
          and sha[1] == "openalex-works.jsonl.gz")
    auth_seen = {r["auth"] for r in LOG if r["path"].startswith("/oa/")}
    check("openalex: key sent as bearer header and never in a URL", f"Bearer {DUMMY_KEY}" in auth_seen
          and not any(DUMMY_KEY in r["query"] or DUMMY_KEY in r["path"] for r in LOG))
    snap = tree_hash(os.path.join(out, "openalex"))
    n0 = len(LOG)
    rc, o, err = run(oa, env_oa)
    check("openalex: complete rerun makes zero requests and leaves every file byte-identical",
          rc == 0 and len(LOG) == n0 and tree_hash(os.path.join(out, "openalex")) == snap and "unchanged" in o, o + err)

    # crossref: probe falls back to single
    cr = ["crossref", *common, "--rps", "10", "--base-url", base + "/cr", "--batch-size", "3", "--workers", "1"]
    env_cr = {"CROSSREF_MAILTO": DUMMY_MAIL}
    STATE["crossref_multi"] = "and"
    rc, o, err = run(cr, env_cr)
    check("crossref: runs", rc == 0, o + err)
    mode = json.load(open(os.path.join(out, "crossref", "mode.json")))["mode"]
    check("crossref: probe detected that the multi-DOI filter does not work and switched to /works/{doi}", mode == "single", mode)
    items = gz_lines(os.path.join(out, "crossref", "crossref-works.jsonl.gz"))
    check("crossref: the 4 DOIs Crossref knows are matched among the 7 requested", sorted(i["DOI"].lower() for i in items)
          == sorted([DOIS[0], DOIS[1], DOIS[3], DOIS[5]]), str([i["DOI"] for i in items]))
    check("crossref: reference[] and abstract dropped, unselected fields dropped",
          all("reference" not in i and "abstract" not in i and "publisher" not in i for i in items))
    d1 = [i for i in items if i["DOI"].lower() == DOIS[0]][0]
    check("crossref: issued with a null year is dropped (would be MALFORMED_FIELD in Hadoop)", "issued" not in d1)
    check("crossref: other issued dates kept", all("issued" in i for i in items if i["DOI"].lower() != DOIS[0]))
    mails = [r for r in LOG if r["path"].startswith("/cr/")]
    check("crossref: mailto sent as a query parameter and in the User-Agent", any(
        urllib.parse.quote(DUMMY_MAIL) in r["query"] for r in mails) and any(DUMMY_MAIL in (r["ua"] or "") for r in mails))
    pc = json.load(open(os.path.join(out, "crossref", "crossref-works.jsonl.gz.provenance.json")))
    check("crossref: provenance counts and mailto_used flag only", pc["ids_found"] == 4 and pc["ids_not_found"] == 3
          and pc["credentials"] == {"api_key_used": False, "mailto_used": True}, json.dumps(pc)[:300])
    STATE["crossref_multi"] = "or"
    out2 = os.path.join(tmp, "out2")
    rc, o, err = run(["crossref", "--subset-dir", sub, "--out-dir", out2, "--label", "FIXTURE", "--rps", "10",
                      "--backoff-base", "0.01", "--base-url", base + "/cr", "--batch-size", "3", "--workers", "1"], env_cr)
    check("crossref: a working multi-DOI filter keeps batch mode",
          rc == 0 and json.load(open(os.path.join(out2, "crossref", "mode.json")))["mode"] == "batch", o + err)
    check("crossref: batch mode result equals single mode result",
          gz_lines(os.path.join(out2, "crossref", "crossref-works.jsonl.gz")) == items)

    # orcid
    oc = ["orcid", *common, "--rps", "12", "--base-url", base + "/orcid", "--batch-size", "2", "--workers", "2"]
    rc, o, err = run(oc, {"ORCID_ACCESS_TOKEN": DUMMY_TOKEN})
    check("orcid: runs", rc == 0, o + err)
    recs = gz_lines(os.path.join(out, "orcid", "orcid-records.jsonl.gz"))
    check("orcid: only the record with a public name is kept (404, 409 and no-name dropped)", len(recs) == 1
          and recs[0]["orcid-identifier"]["path"] == ORCIDS[0], str(recs))
    blob = json.dumps(recs)
    check("orcid: trimmed to iD, name and employment organisation/dates (no email, address, biography, "
          "education, works, department, role, credit name)",
          not any(w in blob for w in ("private", "Private", "Edu U", "Dept of", "Secret", "S. Author", "Nowhere", "XX"))
          and "Synthetic University" in blob and '"2018"' in blob and "credit-name" not in blob, blob)
    po = json.load(open(os.path.join(out, "orcid", "orcid-records.jsonl.gz.provenance.json")))
    check("orcid: status counts recorded (404, 409, no public name)",
          po["http_status_counts_non_200"] == {"404": 1, "409": 1, "200_no_public_name_dropped": 1}
          and po["ids_found"] == 1 and po["ids_not_found"] == 3, json.dumps(po)[:300])
    check("orcid: iD in the request path, Accept: application/json", all(
        r["accept"] == "application/json" for r in LOG if r["path"].startswith("/orcid/")))

    # hygiene: no dummy secret anywhere in any output file
    leaked = []
    for root in (out, out2):
        for d, _, fs in os.walk(root):
            for f in fs:
                p = os.path.join(d, f)
                raw = open(p, "rb").read()
                if f.endswith(".gz"):
                    raw += gzip.decompress(raw)
                for s in (DUMMY_KEY, DUMMY_MAIL, DUMMY_TOKEN):
                    if s.encode() in raw:
                        leaked.append((f, s))
    check("hygiene: no key, token or mailto value in any output file", not leaked, str(leaked))

    # changed parameters refuse to reuse parts
    rc, _, err = run([*oa[:-4], "--batch-size", "3", "--workers", "1"], env_oa)
    check("resume: parts made with other parameters are refused", rc != 0 and "different input or parameters" in err, err)
    srv.shutdown()
    print(f"\nselftest_fetchers: {failed} failed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
