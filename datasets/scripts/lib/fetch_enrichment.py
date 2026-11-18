"""Bounded, rate-limited, resumable API fetchers for the three enrichment sources.

Owner: dataset-engineer. Called by datasets/scripts/fetch-enrichment.sh. Network access happens
only when this script is run for real by a human under a gate; the offline self-test
(selftest_fetchers.py) runs it against a loopback server.

Sources (docs read 2026-11-11, see datasets/dataset-manifest.yaml for status of every fact):
  openalex  /works?filter=doi:<url>|<url>... (<=100 values, per_page=100, select=...), then
            /authors?filter=openalex:A1|A2... for the author IDs found in those works.
            Optional key from env OPENALEX_API_KEY, sent as an Authorization bearer header.
  crossref  /works?filter=doi:D1,doi:D2,...&rows=N&select=...&mailto=... with a one-time probe
            that falls back to /works/{doi} when the multi-DOI filter does not return the
            requested works. The polite-pool address comes from env CROSSREF_MAILTO.
  orcid     GET {base}/{iD}/record (Accept: application/json), trimmed to iD, public name and
            employment organisations/dates. Optional env ORCID_ACCESS_TOKEN (bearer).

Output per stage in <out-dir>/<source>/ : parts/<stage>-NNNNNN.jsonl + .meta.json (the resume
unit), then <name>.jsonl.gz (deterministic gzip), <name>.jsonl.gz.sha256,
<name>.jsonl.gz.provenance.json (request parameters WITHOUT keys or addresses, counts, input
list checksum, match counts), <name>.matches.json and, for DOI inputs, <name>.unmatched-dois.txt.
Idempotent: a unit whose meta matches (input hash and parameter hash) is never refetched.
Bounded: --max-requests (soft: checked before each unit), --max-records, --max-cost-usd.
Credentials and mailto values are read from the environment, never written to any file or log.
"""

from __future__ import annotations

import argparse
import concurrent.futures as cf
import gzip
import hashlib
import io
import json
import os
import re
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

SCRIPT_VERSION = "1"
LABELS = ("FIXTURE", "REAL-DATA")
DOI_ENV_NOTE = "DOI lists come from datasets/scripts/subset-dblp.sh build (dois.txt)"

DEFAULT_BASE = {
    "openalex": "https://api.openalex.org",
    "crossref": "https://api.crossref.org",
    "orcid": "https://pub.orcid.org/v3.0",
}
OPENALEX_WORKS_SELECT = ("id,doi,title,display_name,publication_year,type,primary_location,"
                         "authorships,topics")
OPENALEX_AUTHORS_SELECT = ("id,orcid,display_name,display_name_alternatives,works_count,updated_date,"
                           "last_known_institutions")
CROSSREF_SELECT = "DOI,type,title,container-title,issued,author"
CROSSREF_ALWAYS_DROP = ("reference", "abstract")
OPENALEX_COST_PER_LIST_CALL_USD = 0.0001   # docs: List + filter $0.10 per 1,000 calls (help.openalex.org/access/example-costs)
ORCID_ID_RE = re.compile(r"^\d{4}-\d{4}-\d{4}-\d{3}[\dX]$")
OA_AUTHOR_RE = re.compile(r"^A\d+$")


class FetchError(Exception):
    pass


class CapReached(Exception):
    pass


def utc_now() -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def sha256_bytes(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def sha256_file(p: str) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for c in iter(lambda: f.read(1 << 20), b""):
            h.update(c)
    return h.hexdigest()


def jline(o) -> str:
    return json.dumps(o, ensure_ascii=False, separators=(",", ":"))


def atomic_write(path: str, data: bytes) -> bool:
    """Writes only when the content changes. Returns True when the file was (re)written."""
    if os.path.exists(path):
        with open(path, "rb") as f:
            if f.read() == data:
                return False
    tmp = f"{path}.tmp.{os.getpid()}"
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, path)
    return True


def redact(url: str) -> str:
    """URL without its query string (mailto and api_key never appear in messages)."""
    return url.split("?", 1)[0]


def check_base_url(url: str) -> str:
    u = urllib.parse.urlparse(url)
    if u.scheme == "https" or (u.scheme == "http" and u.hostname in ("127.0.0.1", "localhost")):
        return url.rstrip("/")
    raise SystemExit("--base-url must be https:// (http:// is accepted for 127.0.0.1/localhost only, for tests)")


# ------------------------------------------------------------------------------ http

class Limiter:
    """Global minimum interval between request starts (thread-safe)."""

    def __init__(self, rps: float):
        self.interval = 1.0 / rps
        self.lock = threading.Lock()
        self.next = time.monotonic()

    def wait(self) -> None:
        with self.lock:
            now = time.monotonic()
            t = max(self.next, now)
            self.next = t + self.interval
        if t > now:
            time.sleep(t - now)


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):  # a redirect would forward auth headers to another host
        return None


class State:
    def __init__(self, a, headers: dict[str, str]):
        self.a = a
        self.headers = headers
        self.limiter = Limiter(a.rps)
        self.opener = urllib.request.build_opener(_NoRedirect)
        self.lock = threading.Lock()
        self.requests = 0
        self.records = 0
        self.cost = 0.0
        self.stop_reason = ""
        self.resumed_units = 0
        self.fetched_units = 0

    def capped(self) -> str:
        with self.lock:
            if self.a.max_requests and self.requests >= self.a.max_requests:
                return f"max-requests {self.a.max_requests} reached"
            if self.a.max_records and self.records >= self.a.max_records:
                return f"max-records {self.a.max_records} reached"
            if self.a.max_cost_usd is not None and self.cost >= self.a.max_cost_usd:
                return f"max-cost-usd {self.a.max_cost_usd} reached"
        return ""

    def add(self, requests=0, records=0, cost=0.0) -> None:
        with self.lock:
            self.requests += requests
            self.records += records
            self.cost += cost

    def get(self, url: str, accept_statuses=(200,)) -> tuple[int, object, dict]:
        """GET with retries. Returns (status, parsed JSON or None, response headers).
        429 and 5xx are retried (Retry-After honoured, capped 120 s); statuses in
        accept_statuses are returned; anything else raises FetchError."""
        last = ""
        for attempt in range(self.a.retries + 1):
            self.limiter.wait()
            self.add(requests=1)
            req = urllib.request.Request(url, headers=self.headers, method="GET")
            try:
                with self.opener.open(req, timeout=self.a.timeout) as r:
                    body = r.read()
                    status, hdrs = r.status, dict(r.headers.items())
            except urllib.error.HTTPError as e:
                status, hdrs, body = e.code, dict(e.headers.items()) if e.headers else {}, e.read() or b""
            except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as e:
                status, hdrs, body = 0, {}, str(e).encode()
            if status in accept_statuses:
                if status == 200:
                    try:
                        return status, json.loads(body.decode("utf-8")), hdrs
                    except (UnicodeDecodeError, json.JSONDecodeError) as e:
                        raise FetchError(f"{redact(url)}: HTTP 200 but the body is not JSON ({e})")
                hdrs["X-Body-Snippet"] = body[:2000].decode("utf-8", "replace")  # untrusted text, for callers that parse it
                return status, None, hdrs
            retryable = status == 0 or status == 429 or status >= 500
            last = f"HTTP {status}" if status else "network error"
            if not retryable or attempt == self.a.retries:
                snippet = body[:160].decode("utf-8", "replace").replace("\n", " ")
                raise FetchError(f"{redact(url)}: {last}: {snippet}")
            ra = hdrs.get("Retry-After") or hdrs.get("retry-after")
            try:
                delay = min(float(ra), 120.0) if ra is not None else min(self.a.backoff_base * (2 ** attempt), 60.0)
            except ValueError:
                delay = min(self.a.backoff_base * (2 ** attempt), 60.0)
            time.sleep(delay)
        raise FetchError(f"{redact(url)}: {last}")  # pragma: no cover


# ------------------------------------------------------------------------------ store

class Store:
    def __init__(self, root: str, stage: str, params: dict):
        self.dir = os.path.join(root, "parts")
        os.makedirs(self.dir, exist_ok=True)
        self.stage = stage
        self.params_sha = sha256_bytes(json.dumps(params, sort_keys=True).encode())

    def paths(self, i: int) -> tuple[str, str]:
        base = os.path.join(self.dir, f"{self.stage}-{i:06d}")
        return base + ".jsonl", base + ".meta.json"

    def load(self, i: int, unit_sha: str, restart: bool):
        part, meta = self.paths(i)
        if restart or not (os.path.isfile(part) and os.path.isfile(meta)):
            return None
        with open(meta, encoding="utf-8") as f:
            m = json.load(f)
        if m.get("unit_sha256") != unit_sha or m.get("params_sha256") != self.params_sha:
            raise SystemExit(f"{meta}: parts on disk were made with different input or parameters "
                             "(use --restart to discard them, or another --out-dir)")
        return m

    def save(self, i: int, lines: list[str], meta: dict) -> None:
        part, mp = self.paths(i)
        data = ("\n".join(lines) + "\n").encode("utf-8") if lines else b""
        atomic_write(part, data)
        meta = dict(meta, stage=self.stage, index=i, params_sha256=self.params_sha)
        atomic_write(mp, (json.dumps(meta, indent=1, sort_keys=True) + "\n").encode("utf-8"))

    def all_metas(self, n_units: int) -> list[tuple[int, dict]]:
        out = []
        for i in range(n_units):
            part, mp = self.paths(i)
            if os.path.isfile(part) and os.path.isfile(mp):
                with open(mp, encoding="utf-8") as f:
                    out.append((i, json.load(f)))
        return out


def run_units(st: State, store: Store, units: list[list[str]], work, workers: int) -> tuple[int, int]:
    """Runs `work(unit_ids) -> (lines, meta)` for every unit not already on disk, up to the caps.
    Returns (units_done, units_total)."""
    restart = st.a.restart

    def one(i: int) -> None:
        unit = units[i]
        unit_sha = sha256_bytes("\n".join(unit).encode("utf-8"))
        m = store.load(i, unit_sha, restart)
        if m is not None:
            st.add(records=m["returned"])
            with st.lock:
                st.resumed_units += 1
            return
        lines, meta = work(unit)
        meta = dict(meta, unit_sha256=unit_sha, requested=len(unit), returned=len(lines),
                    retrieved_at_utc=utc_now())
        store.save(i, lines, meta)
        st.add(records=len(lines), cost=meta.get("cost_usd", 0.0))
        with st.lock:
            st.fetched_units += 1

    next_i = 0
    pending: set = set()
    stop = False
    with cf.ThreadPoolExecutor(max_workers=max(1, workers)) as pool:
        while True:
            while not stop and len(pending) < max(1, workers) and next_i < len(units):
                why = st.capped()
                # units already on disk cost nothing; only stop before real fetches
                unit_sha = sha256_bytes("\n".join(units[next_i]).encode("utf-8"))
                on_disk = store.load(next_i, unit_sha, restart) is not None
                if why and not on_disk:
                    st.stop_reason = why
                    stop = True
                    break
                pending.add(pool.submit(one, next_i))
                next_i += 1
            if not pending:
                break
            done, pending = cf.wait(pending, return_when=cf.FIRST_COMPLETED)
            for f in done:
                f.result()
    return len(store.all_metas(len(units))), len(units)


def assemble(root: str, name: str, store: Store, n_units: int, dedup_key, label: str, st: State,
             info: dict, input_list: dict) -> dict:
    """Concatenates the parts in unit order into <name>.jsonl.gz and writes sidecars."""
    metas = store.all_metas(n_units)
    seen: set[str] = set()
    dup = 0
    body = bytearray()
    n = 0
    found: set[str] = set()
    status_counts: dict[str, int] = {}
    outcomes: dict[str, int] = {}
    redirects: dict[str, str] = {}
    reqs = 0
    cost = 0.0
    firsts = []
    lasts = []
    for i, m in metas:
        part, _ = store.paths(i)
        with open(part, encoding="utf-8") as f:
            for line in f:
                line = line.rstrip("\n")
                if not line:
                    continue
                k = dedup_key(json.loads(line))
                if k in seen:
                    dup += 1
                    continue
                seen.add(k)
                body += line.encode("utf-8") + b"\n"
                n += 1
        found.update(m.get("found", []))
        for o, c in (m.get("outcomes") or {}).items():
            outcomes[o] = outcomes.get(o, 0) + c
        redirects.update(m.get("redirect_targets") or {})
        for s, c in m.get("status_counts", {}).items():
            status_counts[s] = status_counts.get(s, 0) + c
        reqs += m.get("requests", 0)
        cost += m.get("cost_usd", 0.0)
        lasts.append(m["retrieved_at_utc"])
        firsts.append(m["retrieved_at_utc"])
    path = os.path.join(root, f"{name}.jsonl.gz")
    buf = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=buf, mtime=0, compresslevel=6) as g:
        g.write(bytes(body))
    data = buf.getvalue()
    changed = atomic_write(path, data)
    sha = sha256_bytes(data)
    requested_total = sum(m["requested"] for _, m in metas)
    complete = len(metas) == n_units and not st.stop_reason
    prov = {
        "dataset": info["dataset"], "stage": store.stage, "file": os.path.basename(path), "label": label,
        "endpoint": info["endpoint"], "request_parameters": info["parameters"],
        "retrieved_at_utc": max(lasts) if lasts else None,
        "retrieved_at_utc_first": min(firsts) if firsts else None,
        "records": n, "duplicates_dropped": dup, "units_done": len(metas), "units_total": n_units,
        "complete": complete, "stop_reason": st.stop_reason or None,
        "requests_in_parts": reqs, "cost_usd_reported": round(cost, 6) if info.get("tracks_cost") else None,
        "http_status_counts_non_200": status_counts,
        "caps": {"max_requests": st.a.max_requests, "max_records": st.a.max_records,
                 "max_cost_usd": st.a.max_cost_usd},
        "rate": {"requests_per_second": st.a.rps, "workers": st.a.workers},
        "credentials": info["credentials"],
        "input_list": input_list, "ids_requested_in_done_units": requested_total,
        "ids_found": len(found), "ids_not_found": requested_total - len(found),
        "sha256": sha, "bytes": len(data),
        **({"outcome_counts": dict(sorted(outcomes.items())),
            "redirect_targets_metadata_only": dict(sorted(redirects.items()))} if outcomes or redirects else {}),
        "script": "datasets/scripts/fetch-enrichment.sh", "script_version": SCRIPT_VERSION,
    }
    atomic_write(path + ".sha256", f"{sha}  {os.path.basename(path)}\n".encode())
    atomic_write(path + ".provenance.json", (json.dumps(prov, indent=2, sort_keys=True) + "\n").encode())
    matches = {k: prov[k] for k in ("records", "ids_requested_in_done_units", "ids_found", "ids_not_found",
                                    "units_done", "units_total", "complete", "http_status_counts_non_200",
                                    "duplicates_dropped")}
    matches["label"] = label
    matches["extra"] = info.get("extra_counts", {})
    atomic_write(os.path.join(root, f"{name}.matches.json"),
                 (json.dumps(matches, indent=2, sort_keys=True) + "\n").encode())
    if info.get("list_unmatched"):
        req_all = []
        for i, m in metas:
            req_all.extend(m.get("requested_ids", []))
        unmatched = sorted(set(req_all) - found)
        atomic_write(os.path.join(root, f"{name}.unmatched-dois.txt"),
                     ("\n".join(unmatched) + "\n").encode() if unmatched else b"")
    prov["_changed"] = changed
    return prov


# ------------------------------------------------------------------------------ inputs

def read_list(path: str, pattern=None) -> tuple[list[str], str]:
    with open(path, "rb") as f:
        raw = f.read()
    items = [l.strip() for l in raw.decode("utf-8").split("\n") if l.strip()]
    if pattern is not None:
        bad = [i for i in items if not pattern.match(i)]
        if bad:
            raise SystemExit(f"{path}: {len(bad)} malformed entries, first: {bad[0]!r}")
    return sorted(set(items)), sha256_bytes(raw)


def batches_by_len(items: list[str], size: int, cost_fn, max_chars: int) -> list[list[str]]:
    out: list[list[str]] = []
    cur: list[str] = []
    chars = 0
    for it in items:
        c = cost_fn(it)
        if cur and (len(cur) >= size or chars + c > max_chars):
            out.append(cur)
            cur, chars = [], 0
        cur.append(it)
        chars += c
    if cur:
        out.append(cur)
    return out


def doi_q(doi: str) -> str:
    return urllib.parse.quote(doi, safe="/:()._-~")


# ------------------------------------------------------------------------------ openalex

def oa_headers() -> tuple[dict, bool]:
    h = {"User-Agent": "scholarchain-dataset-fetch/1", "Accept": "application/json"}
    key = os.environ.get("OPENALEX_API_KEY", "")
    if key:
        if re.search(r"[\s\"\\]", key):
            raise SystemExit("OPENALEX_API_KEY contains characters that cannot be sent safely")
        h["Authorization"] = f"Bearer {key}"
    return h, bool(key)


def oa_short(i: str) -> str:
    return re.sub(r"(?i)^https://openalex\.org/", "", (i or "").strip()).upper()


def oa_get_pages(st: State, base_url: str) -> tuple[list[dict], float]:
    """GET base_url (page 1), then &page=N while meta.count says more results exist (at most 5
    pages; with <=100 requested IDs and per_page=100 one page is the normal case)."""
    results: list[dict] = []
    cost = 0.0
    page = 1
    while True:
        _, j, _ = st.get(base_url if page == 1 else f"{base_url}&page={page}")
        meta = j.get("meta", {}) if isinstance(j, dict) else {}
        cost += float(meta.get("cost_usd") or 0.0)
        rs = j.get("results", []) if isinstance(j, dict) else []
        results.extend(r for r in rs if isinstance(r, dict))
        count = int(meta.get("count") or 0)
        if not rs or len(results) >= count or page >= 5:
            return results, cost
        page += 1


def oa_works_stage(st: State, root: str, dois: list[str], list_sha: str, a) -> dict:
    select = a.select or OPENALEX_WORKS_SELECT
    params = {"endpoint": "/works", "filter": "doi:https://doi.org/<DOI>|...", "per_page": 100,
              "select": select, "batch_size": a.batch_size, "corpus": "default"}
    store = Store(root, "works", params)
    special = [d for d in dois if re.search(r"[,|\s]", d)]
    plain = [d for d in dois if d not in set(special)]
    units = batches_by_len(plain, a.batch_size, lambda d: len(doi_q(d)) + 25, 6000)
    units += [[d] for d in special]   # DOIs holding a comma/pipe/space go one by one (singleton route)

    def work(unit: list[str]):
        reqs0 = st.requests
        if len(unit) == 1 and re.search(r"[,|\s]", unit[0]):
            url = (f"{a.base_url}/works/https://doi.org/{doi_q(unit[0])}?select={urllib.parse.quote(select, safe=',')}")
            status, j, _ = st.get(url, accept_statuses=(200, 404))
            results = [j] if status == 200 and isinstance(j, dict) else []
            cost = 0.0
        else:
            flt = "|".join("https://doi.org/" + doi_q(d) for d in unit)
            base = (f"{a.base_url}/works?filter=doi:{flt}&per_page=100&select="
                    f"{urllib.parse.quote(select, safe=',')}")
            results, cost = oa_get_pages(st, base)
        want = set(unit)
        lines, found = [], []
        for r in results:
            if not r.get("id"):
                continue
            lines.append(jline(r))
            d = re.sub(r"(?i)^https?://(dx\.)?doi\.org/", "", r.get("doi") or "").lower()
            if d in want:
                found.append(d)
        return lines, {"found": sorted(set(found)), "requested_ids": unit, "requests": st.requests - reqs0,
                       "cost_usd": cost}

    done, total = run_units(st, store, units, work, a.workers)
    info = {"dataset": "openalex", "endpoint": f"{a.base_url}/works", "parameters": params,
            "tracks_cost": True, "list_unmatched": True,
            "credentials": {"api_key_used": "Authorization" in st.headers, "mailto_used": False}}
    return assemble(root, "openalex-works", store, len(units), lambda r: r["id"], a.label, st, info,
                    {"file": "dois.txt", "count": len(dois), "sha256": list_sha})


def oa_authors_stage(st: State, root: str, a) -> dict:
    wpath = os.path.join(root, "openalex-works.jsonl.gz")
    if not os.path.isfile(wpath):
        raise SystemExit(f"{wpath} not found: run the works stage first")
    ids: set[str] = set()
    with gzip.open(wpath, "rt", encoding="utf-8") as f:
        for line in f:
            w = json.loads(line)
            for au in w.get("authorships") or []:
                aid = oa_short(((au or {}).get("author") or {}).get("id"))
                if OA_AUTHOR_RE.match(aid):
                    ids.add(aid)
    author_ids = sorted(ids, key=lambda s: int(s[1:]))
    cap = a.max_authors
    truncated_ids = len(author_ids) > cap
    author_ids = author_ids[:cap]
    list_sha = sha256_bytes("\n".join(author_ids).encode())
    select = a.author_select or OPENALEX_AUTHORS_SELECT
    params = {"endpoint": "/authors", "filter": f"{a.author_filter}:A...|...", "per_page": 100,
              "select": select, "batch_size": a.batch_size, "max_authors": cap}
    store = Store(root, "authors", params)
    units = batches_by_len(author_ids, a.batch_size, lambda s: len(s) + 1, 6000)

    def work(unit: list[str]):
        reqs0 = st.requests
        base = (f"{a.base_url}/authors?filter={a.author_filter}:{'|'.join(unit)}&per_page=100&select="
                f"{urllib.parse.quote(select, safe=',')}")
        results, cost = oa_get_pages(st, base)
        lines, found = [], []
        for r in results:
            if r.get("id"):
                lines.append(jline(r))
                found.append(oa_short(r["id"]))
        return lines, {"found": sorted(set(found) & set(unit)), "requested_ids": unit,
                       "requests": st.requests - reqs0, "cost_usd": cost}

    run_units(st, store, units, work, a.workers)
    info = {"dataset": "openalex", "endpoint": f"{a.base_url}/authors", "parameters": params,
            "tracks_cost": True, "list_unmatched": False,
            "extra_counts": {"author_ids_in_works": len(ids), "author_ids_requested": len(author_ids),
                             "author_ids_truncated_by_max_authors": truncated_ids},
            "credentials": {"api_key_used": "Authorization" in st.headers, "mailto_used": False}}
    return assemble(root, "openalex-authors", store, len(units), lambda r: oa_short(r["id"]), a.label, st,
                    info, {"file": "(author ids derived from openalex-works.jsonl.gz)",
                           "count": len(author_ids), "sha256": list_sha})


# ------------------------------------------------------------------------------ crossref

def trim_crossref(item: dict, select: set[str]) -> dict | None:
    if not isinstance(item, dict) or not item.get("DOI"):
        return None
    out = {k: v for k, v in item.items() if k in select and k not in CROSSREF_ALWAYS_DROP}
    issued = out.get("issued")
    if isinstance(issued, dict):
        dp = issued.get("date-parts")
        first = dp[0][0] if isinstance(dp, list) and dp and isinstance(dp[0], list) and dp[0] else None
        if not isinstance(first, int) or isinstance(first, bool):
            out.pop("issued")   # [[null]] would be a MALFORMED_FIELD reject in the Hadoop normalizer
    return out


def crossref_stage(st: State, root: str, dois: list[str], list_sha: str, a) -> dict:
    select = a.select or CROSSREF_SELECT
    select_set = {s.strip() for s in select.split(",") if s.strip()}
    params = {"endpoint": "/works", "filter": "doi:D1,doi:D2,...", "rows": a.batch_size, "select": select,
              "mode_requested": a.mode, "batch_size": a.batch_size, "dropped_client_side": list(CROSSREF_ALWAYS_DROP),
              "issued_null_year_dropped": True}
    store = Store(root, "works", params)
    mode_path = os.path.join(root, "mode.json")
    mode = a.mode
    if mode == "auto" and os.path.isfile(mode_path):
        mode = json.load(open(mode_path, encoding="utf-8"))["mode"]
    special = [d for d in dois if re.search(r"[,\s]", d)]
    plain = [d for d in dois if d not in set(special)]
    units = batches_by_len(plain, a.batch_size, lambda d: len(doi_q(d)) + 8, 6000) + [[d] for d in special]
    mail = "mailto=" + urllib.parse.quote(os.environ["CROSSREF_MAILTO"]) if os.environ.get("CROSSREF_MAILTO") else ""
    q_extra = ("&" + mail) if mail else ""
    sel_q = urllib.parse.quote(select, safe=",")

    def single(d: str):
        url = f"{a.base_url}/works/{doi_q(d)}" + (("?" + mail) if mail else "")
        status, j, _ = st.get(url, accept_statuses=(200, 404))
        if status == 200 and isinstance(j, dict) and isinstance(j.get("message"), dict):
            return j["message"]
        return None

    def batch(unit: list[str]):
        flt = ",".join("doi:" + doi_q(d) for d in unit)
        url = f"{a.base_url}/works?filter={flt}&rows={len(unit)}&select={sel_q}{q_extra}"
        _, j, _ = st.get(url)
        return (j.get("message", {}).get("items", []) if isinstance(j, dict) else []) or []

    def decide_mode(unit: list[str]) -> str:
        items = batch(unit)
        if items or len(unit) < 2:
            return "batch"
        for d in unit[:3]:
            if single(d) is not None:
                return "single"   # the singleton exists but the multi-DOI filter returned nothing
        return "batch"

    if mode == "auto" and units:
        mode = decide_mode(units[0])
        atomic_write(mode_path, (json.dumps({"mode": mode}) + "\n").encode())

    def work(unit: list[str]):
        reqs0 = st.requests
        use_single = mode == "single" or (len(unit) == 1 and bool(re.search(r"[,\s]", unit[0])))
        items = [single(d) for d in unit] if use_single else batch(unit)
        want = set(unit)
        lines, found = [], []
        for it in items:
            t = trim_crossref(it, select_set) if it is not None else None
            if t is None:
                continue
            lines.append(jline(t))
            d = str(t["DOI"]).lower()
            if d in want:
                found.append(d)
        return lines, {"found": sorted(set(found)), "requested_ids": unit, "requests": st.requests - reqs0}

    run_units(st, store, units, work, a.workers)
    info = {"dataset": "crossref", "endpoint": f"{a.base_url}/works", "parameters": dict(params, mode_used=mode),
            "tracks_cost": False, "list_unmatched": True,
            "credentials": {"api_key_used": False, "mailto_used": bool(mail)}}
    return assemble(root, "crossref-works", store, len(units), lambda r: str(r["DOI"]).lower(), a.label, st, info,
                    {"file": "dois.txt", "count": len(dois), "sha256": list_sha})


# ------------------------------------------------------------------------------ orcid

def _val(o, *path):
    for p in path:
        if not isinstance(o, dict):
            return None
        o = o.get(p)
    return o


def trim_orcid(rec: dict) -> dict | None:
    """Keeps only the orcid-identifier, the public name and employment organisation names/dates
    (the fields SourceNormalizers.OrcidRecords reads and the manifest privacy rule allows).
    Records without a public name are dropped (the researcher has not made a name public)."""
    path = _val(rec, "orcid-identifier", "path")
    given = _val(rec, "person", "name", "given-names", "value")
    family = _val(rec, "person", "name", "family-name", "value")
    if not path or not ((given or "").strip() or (family or "").strip()):
        return None
    name = {}
    if given:
        name["given-names"] = {"value": given}
    if family:
        name["family-name"] = {"value": family}
    groups = []
    for g in _val(rec, "activities-summary", "employments", "affiliation-group") or []:
        sums = []
        for s in (g or {}).get("summaries") or []:
            es = (s or {}).get("employment-summary") or {}
            org = _val(es, "organization", "name")
            if not org:
                continue
            e = {"organization": {"name": org}}
            for dk in ("start-date", "end-date"):
                if isinstance(es.get(dk), dict):
                    e[dk] = es[dk]
            sums.append({"employment-summary": e})
        if sums:
            groups.append({"summaries": sums})
    out = {"orcid-identifier": {"path": path, "uri": _val(rec, "orcid-identifier", "uri")},
           "person": {"name": name}}
    if groups:
        out["activities-summary"] = {"employments": {"affiliation-group": groups}}
    return out


ORCID_FILL_SCHEME = "orcid-fill-hash-v1"


def orcid_fill_rank(orcid_id: str) -> int:
    """Fixed fill order key (D-07, option C): first 8 bytes (big endian) of
    sha256('orcid-fill-hash-v1' 0x1f <iD as in orcids.txt, upper-case, with hyphens>)."""
    d = hashlib.sha256(f"{ORCID_FILL_SCHEME}{orcid_id}".encode("utf-8")).digest()
    return int.from_bytes(d[:8], "big")


def select_orcids(all_ids: list[str], priority_ids: list[str] | None, cap: int) -> tuple[list[str], dict]:
    """Option C. Without a priority list: the first `cap` iDs in sorted order (the old rule, option A).
    With one: every priority iD that is in all_ids (sorted) first, then the remaining iDs in
    ascending (orcid_fill_rank, iD) order, until `cap` iDs. Pure function of its inputs: no
    randomness, no clock, independent of file order. Returns (ordered selection, info)."""
    if priority_ids is None:
        sel = list(all_ids[:cap])
        return sel, {"rule": "first-n-sorted", "cap": cap, "selected": len(sel)}
    in_all = set(all_ids)
    prio = sorted(i for i in set(priority_ids) if i in in_all)
    missing = len(set(priority_ids)) - len(prio)
    pset = set(prio)
    if len(prio) >= cap:
        sel = prio[:cap]
        fill: list[str] = []
    else:
        rest = sorted((i for i in all_ids if i not in pset), key=lambda i: (orcid_fill_rank(i), i))
        fill = rest[: cap - len(prio)]
        sel = prio + fill
    return sel, {"rule": "priority-then-hash-fill", "fill_hash": ORCID_FILL_SCHEME,
                 "fill_key": "sha256(fill_hash + 0x1f + iD)[0:8] big-endian integer, ascending, ties by iD",
                 "cap": cap, "priority_count": len(prio), "priority_not_in_list": missing,
                 "fill_count": len(fill), "selected": len(sel), "available": len(all_ids)}


def orcid_checksum_ok(i: str) -> bool:
    """ISO 7064 11,2 check character of an ORCID iD (hyphens ignored, X = 10)."""
    d = i.replace("-", "")
    if len(d) != 16:
        return False
    t = 0
    for ch in d[:15]:
        if not ch.isdigit():
            return False
        t = (t + int(ch)) * 2
    r = (12 - t % 11) % 11
    return d[15] == ("X" if r == 10 else str(r))


_ORCID_IN_TEXT = re.compile(r"\d{4}-\d{4}-\d{4}-\d{3}[\dX]")


def redirect_target(hdrs: dict) -> str:
    """The merged-into iD named by a 301 (Location header, else body). Untrusted text: only a
    syntactically valid iD with a correct check character is returned, else 'INVALID'. Metadata only."""
    for src in (hdrs.get("Location") or hdrs.get("location") or "", hdrs.get("X-Body-Snippet") or ""):
        m = _ORCID_IN_TEXT.search(src)
        if m:
            return m.group(0) if orcid_checksum_ok(m.group(0)) else "INVALID"
    return "INVALID"


def orcid_stage(st: State, root: str, ids: list[str], list_sha: str, a, selection: dict | None = None) -> dict:
    params = {"endpoint": "/{iD}/record", "accept": "application/json", "unit_size": a.batch_size,
              "retained": "orcid-identifier, person.name, activities-summary.employments (org name, dates)"}
    store = Store(root, "records", params)
    units = [ids[i:i + a.batch_size] for i in range(0, len(ids), a.batch_size)]

    def work(unit: list[str]):
        reqs0 = st.requests
        lines, found = [], []
        statuses: dict[str, int] = {}
        outcomes: dict[str, int] = {}
        redirects: dict[str, str] = {}
        no_name = 0
        codes = {301: "DEPRECATED", 404: "NOT_FOUND", 409: "LOCKED"}
        for i in unit:
            # 301 is never followed (_NoRedirect); it is a per-iD outcome, like 404 and 409.
            status, j, hd = st.get(f"{a.base_url}/{i}/record", accept_statuses=(200, 301, 404, 409))
            if status != 200:
                statuses[str(status)] = statuses.get(str(status), 0) + 1
                outcomes[codes[status]] = outcomes.get(codes[status], 0) + 1
                if status == 301:
                    redirects[i] = redirect_target(hd)
                continue
            t = trim_orcid(j) if isinstance(j, dict) else None
            if t is None:
                no_name += 1
                continue
            lines.append(jline(t))
            found.append(i)
        if no_name:
            statuses["200_no_public_name_dropped"] = no_name
            outcomes["NO_PUBLIC_NAME"] = no_name
        meta = {"found": found, "requested_ids": [], "status_counts": statuses, "outcomes": outcomes,
                "requests": st.requests - reqs0}
        if redirects:
            meta["redirect_targets"] = redirects
        return lines, meta

    run_units(st, store, units, work, a.workers)
    info = {"dataset": "orcid", "endpoint": f"{a.base_url}/{{iD}}/record", "parameters": params,
            "tracks_cost": False, "list_unmatched": False,
            "credentials": {"api_key_used": "Authorization" in st.headers, "mailto_used": False}}
    return assemble(root, "orcid-records", store, len(units), lambda r: r["orcid-identifier"]["path"], a.label, st,
                    info, dict({"file": "orcids.txt", "count": len(ids), "sha256": list_sha},
                               **({"selection": selection} if selection else {})))


# ------------------------------------------------------------------------------ cli

def plan_text(a, n_ids: int, units: int, per_unit_requests: float, what: str) -> str:
    reqs = int(units * per_unit_requests)
    secs = reqs / a.rps
    cost = f"  estimated list-call cost at USD {OPENALEX_COST_PER_LIST_CALL_USD}/call: USD {reqs * OPENALEX_COST_PER_LIST_CALL_USD:.2f}" \
        if a.source == "openalex" else ""
    return (f"plan {what}: {n_ids} ids, {units} units, about {reqs} requests, "
            f"at {a.rps}/s at least {secs / 60:.1f} min (network latency adds to this){cost}")


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("source", choices=["openalex", "crossref", "orcid"])
    ap.add_argument("--subset-dir", required=True, help="directory with dois.txt (openalex, crossref) or orcids.txt (orcid)")
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--label", required=True, choices=LABELS)
    ap.add_argument("--stage", choices=["works", "authors", "all"], default="all", help="openalex only")
    ap.add_argument("--base-url", default=None)
    ap.add_argument("--max-records", type=int, default=None)
    ap.add_argument("--orcid-priority-list", default=None,
                    help="orcid only: orcids.txt whose iDs are fetched first (option C: the 10k subset's list); "
                         "the rest of the --max-records cap is filled in fixed hash order")
    ap.add_argument("--max-requests", type=int, default=None)
    ap.add_argument("--max-cost-usd", type=float, default=None, help="openalex: stop at this reported cost")
    ap.add_argument("--max-authors", type=int, default=300000, help="openalex authors stage cap")
    ap.add_argument("--rps", type=float, default=None)
    ap.add_argument("--workers", type=int, default=None)
    ap.add_argument("--batch-size", type=int, default=None)
    ap.add_argument("--select", default=None)
    ap.add_argument("--author-select", default=None)
    ap.add_argument("--author-filter", default="openalex")
    ap.add_argument("--mode", choices=["auto", "batch", "single"], default="auto", help="crossref only")
    ap.add_argument("--anonymous", action="store_true", help="crossref: public pool without CROSSREF_MAILTO (slower)")
    ap.add_argument("--retries", type=int, default=5)
    ap.add_argument("--backoff-base", type=float, default=1.0)
    ap.add_argument("--timeout", type=float, default=60.0)
    ap.add_argument("--restart", action="store_true", help="discard parts made with other input/parameters")
    ap.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()

    d = {"openalex": dict(rps=8.0, workers=3, batch=100, max_records=150000, max_requests=3000),
         "crossref": dict(rps=8.0, workers=3, batch=50, max_records=150000, max_requests=12000),
         "orcid": dict(rps=10.0, workers=4, batch=25, max_records=20000, max_requests=20000)}[a.source]
    if os.environ.get("OPENALEX_API_KEY") and a.source == "openalex" and a.rps is None:
        d["rps"] = 20.0
    a.rps = a.rps or d["rps"]
    a.workers = a.workers or d["workers"]
    a.batch_size = a.batch_size or d["batch"]
    a.max_records = a.max_records or d["max_records"]
    a.max_requests = a.max_requests or d["max_requests"]
    if a.rps <= 0 or a.workers <= 0 or a.batch_size <= 0:
        raise SystemExit("--rps, --workers and --batch-size must be positive")
    if a.source == "openalex" and a.batch_size > 100:
        raise SystemExit("--batch-size must be <= 100 for openalex (documented OR limit)")
    if a.source == "orcid" and a.rps > 12:
        raise SystemExit("--rps above 12 is refused for orcid (work order limit)")
    if a.source == "crossref":
        if a.workers > 3:
            raise SystemExit("--workers above 3 is refused for crossref (polite pool concurrency limit 3)")
        if not os.environ.get("CROSSREF_MAILTO"):
            if not a.anonymous:
                raise SystemExit("CROSSREF_MAILTO is not set. Set it to a contact address (polite pool), or pass "
                                 "--anonymous for the public pool (5 requests/s, 1 concurrent).")
            a.rps, a.workers = min(a.rps, 4.0), 1
        if a.rps > 10:
            raise SystemExit("--rps above 10 is refused for crossref (polite pool limit)")
    a.base_url = check_base_url(a.base_url or DEFAULT_BASE[a.source])

    root = os.path.abspath(os.path.join(a.out_dir, a.source))
    list_name = "orcids.txt" if a.source == "orcid" else "dois.txt"
    list_path = os.path.join(a.subset_dir, list_name)
    if not os.path.isfile(list_path):
        raise SystemExit(f"{list_path}: not found (run subset-dblp.sh build first)")
    items, list_sha = read_list(list_path, ORCID_ID_RE if a.source == "orcid" else re.compile(r"^10\.\S+/\S+$"))
    selection = None
    if a.source == "orcid":
        prio = None
        if a.orcid_priority_list:
            if not os.path.isfile(a.orcid_priority_list):
                raise SystemExit(f"--orcid-priority-list: not found: {a.orcid_priority_list}")
            prio, prio_sha = read_list(a.orcid_priority_list, ORCID_ID_RE)
        items, selection = select_orcids(items, prio, a.max_records)
        if prio is not None:
            selection["priority_list_sha256"] = prio_sha
        selection["selected_ids_sha256"] = sha256_bytes("\n".join(items).encode("utf-8"))
    elif a.orcid_priority_list:
        raise SystemExit("--orcid-priority-list applies to the orcid source only")

    if a.source == "openalex":
        headers, _ = oa_headers()
    elif a.source == "crossref":
        headers = {"User-Agent": "scholarchain-dataset-fetch/1" + (" (mailto:" + os.environ["CROSSREF_MAILTO"] + ")"
                                                                   if os.environ.get("CROSSREF_MAILTO") else ""),
                   "Accept": "application/json"}
    else:
        headers = {"User-Agent": "scholarchain-dataset-fetch/1", "Accept": "application/json"}
        tok = os.environ.get("ORCID_ACCESS_TOKEN", "")
        if tok:
            if re.search(r"[\s\"\\]", tok):
                raise SystemExit("ORCID_ACCESS_TOKEN contains characters that cannot be sent safely")
            headers["Authorization"] = f"Bearer {tok}"

    print(f"[fetch_enrichment] source={a.source} label={a.label} ids={len(items)} list={list_name} "
          f"sha256={list_sha[:16]}... base={redact(a.base_url)} rps={a.rps} workers={a.workers} "
          f"max_requests={a.max_requests} max_records={a.max_records}", file=sys.stderr)
    nunits = -(-len(items) // a.batch_size)
    if a.dry_run:
        per = 1.0 if a.source != "orcid" else float(a.batch_size)
        print(plan_text(a, len(items), nunits, per, "works" if a.source != "orcid" else "records"))
        if a.source == "openalex":
            print("plan authors: author IDs are known only after the works stage; about 1.5 authors per work "
                  "is typical, so expect roughly 1.5x the works requests (UNVERIFIED estimate)")
        if selection:
            print("selection: " + json.dumps(selection, sort_keys=True))
        print("dry run: no network access, nothing written")
        return 0

    os.makedirs(root, exist_ok=True)
    st = State(a, headers)
    results = []
    try:
        if a.source == "openalex":
            if a.stage in ("works", "all"):
                results.append(oa_works_stage(st, root, items, list_sha, a))
            if a.stage in ("authors", "all") and not st.stop_reason:
                results.append(oa_authors_stage(st, root, a))
        elif a.source == "crossref":
            results.append(crossref_stage(st, root, items, list_sha, a))
        else:
            results.append(orcid_stage(st, root, items, list_sha, a, selection))
    except FetchError as e:
        print(f"[fetch_enrichment] ERROR: {e}\nresume by rerunning the same command (finished units are kept)",
              file=sys.stderr)
        return 3
    for p in results:
        print(f"{p['file']}: records={p['records']} found={p['ids_found']} not_found={p['ids_not_found']} "
              f"units={p['units_done']}/{p['units_total']} complete={p['complete']} "
              f"{'written' if p['_changed'] else 'unchanged'} sha256={p['sha256']}")
    for p in results:
        if p.get("outcome_counts"):
            print(f"{p['file']}: outcomes " + " ".join(f"{k}={v}" for k, v in p["outcome_counts"].items())
                  + f"; found={p['ids_found']} not_found={p['ids_not_found']}")
    print(f"requests this run: {st.requests}  units fetched: {st.fetched_units}  units resumed from disk: "
          f"{st.resumed_units}  stop: {st.stop_reason or 'none'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
