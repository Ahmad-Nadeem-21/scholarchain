#!/usr/bin/env python3
"""GOLD-SET-V2 (real-data) labeling-sheet builder.

Implements the entity-resolution-engineer P16-E1 sampling rules exactly. Deterministic: no clocks,
no randomness, no environment input. Running it twice gives byte-identical outputs.

It never reads gold labels. It only reads: the ER decisions file, the ER input works, profiles and
candidates, and the pair IDs (queueItemId) of the GOLD-SET-V1 review queue files.

Usage (from anywhere):
    python experiments/gold-set-v2/scripts/build_sheet.py
"""
import argparse
import csv
import glob
import hashlib
import json
import os
import sys

SEED = "gold-set-v2|run:v1:03aa19cf03437758a0da587d01b59ee5|er-policy-v2|20261125"
EXPECTED_DECISIONS_SHA256 = "456e2d233eff18180f3fb2ab257a22af3e364bb27f4f657d3fd18b59c9f9f5c1"
EXPECTED_DECISIONS_BYTES = 861557580
BLOCKING_KEY_LIMIT = 1000
MAX_AUTHORS_SHOWN = 150
DIVERSITY_MIN_POP = 100
MAX_PAIRS_PER_BLOCKING_KEY = 2

PATH_ALIAS = {"EXACT_ID": "EXACT_ID", "DETERMINISTIC": "DETERMINISTIC_BIBLIOGRAPHIC", "PROBABILISTIC": "PROBABILISTIC"}


def S(sid, kind, path, outcome, lo, hi, alloc, census=False, sources=None, note=None):
    """Stratum. Band is [lo, hi) with lower edge included; hi=None means [lo, 1] (1 included).
    lo=None means any score."""
    return {"id": sid, "kind": kind, "path": PATH_ALIAS[path], "outcome": outcome, "lo": lo, "hi": hi,
            "alloc": alloc, "census": census, "sources": sources, "note": note}


# Order is the order given in the P16-E1 rules (also the manifest order).
STRATA = [
    S("R-E-A-1", "R", "EXACT_ID", "ACCEPTED", .5, .7, 6),
    S("R-E-A-2", "R", "EXACT_ID", "ACCEPTED", .7, .9, 6),
    S("R-E-A-3", "R", "EXACT_ID", "ACCEPTED", .9, None, 6),
    S("R-E-J-0", "R", "EXACT_ID", "REJECTED", 0.0, .5, 4, census=True),
    S("R-E-J-1", "R", "EXACT_ID", "REJECTED", .5, .7, 8),
    S("R-E-J-2", "R", "EXACT_ID", "REJECTED", .7, .9, 8),
    S("R-E-C-1", "R", "EXACT_ID", "CONFLICT", .5, .9, 8),
    S("R-E-C-2", "R", "EXACT_ID", "CONFLICT", .9, None, 8),
    S("R-D-A-1", "R", "DETERMINISTIC", "ACCEPTED", .5, .9, 8),
    S("R-D-A-2", "R", "DETERMINISTIC", "ACCEPTED", .9, .95, 6),
    S("R-D-A-3", "R", "DETERMINISTIC", "ACCEPTED", .95, None, 6),
    S("R-D-C", "R", "DETERMINISTIC", "CONFLICT", None, None, 8),
    S("R-D-J", "R", "DETERMINISTIC", "REJECTED", None, None, 3, census=True),
    S("R-D-U", "R", "DETERMINISTIC", "UNRESOLVED", None, None, 5),
    S("R-P-A-1", "R", "PROBABILISTIC", "ACCEPTED", .9, .95, 12),
    S("R-P-A-2", "R", "PROBABILISTIC", "ACCEPTED", .95, None, 8),
    S("R-P-C", "R", "PROBABILISTIC", "CONFLICT", .9, None, 8),
    S("R-P-U-1", "R", "PROBABILISTIC", "UNRESOLVED", .85, .9, 16),
    S("R-P-U-2", "R", "PROBABILISTIC", "UNRESOLVED", .7, .85, 8),
    S("R-P-U-3", "R", "PROBABILISTIC", "UNRESOLVED", .5, .7, 4),
    S("R-P-U-0", "R", "PROBABILISTIC", "UNRESOLVED", .2, .5, 2, census=True),
    S("R-P-U-4", "R", "PROBABILISTIC", "UNRESOLVED", .9, None, 6, census=True),
    S("R-P-J", "R", "PROBABILISTIC", "REJECTED", 0.0, .2, 6),
    S("W-E-A-0", "W", "EXACT_ID", "ACCEPTED", .2, .5, 4, census=True),
    S("W-E-A-1", "W", "EXACT_ID", "ACCEPTED", .5, .8, 10, note="band edges [.5,.8) differ from the generic band list (as specified)"),
    S("W-E-A-2", "W", "EXACT_ID", "ACCEPTED", .8, .9, 10, note="band edges [.8,.9) differ from the generic band list (as specified)"),
    S("W-E-A-3", "W", "EXACT_ID", "ACCEPTED", .9, .95, 10),
    S("W-E-A-4a", "W", "EXACT_ID", "ACCEPTED", .95, None, 6, sources=("crossref", "dblp")),
    S("W-E-A-4b", "W", "EXACT_ID", "ACCEPTED", .95, None, 6, sources=("dblp", "openalex")),
    S("W-E-A-4c", "W", "EXACT_ID", "ACCEPTED", .95, None, 6, sources=("crossref", "openalex")),
    S("W-E-C", "W", "EXACT_ID", "CONFLICT", None, None, 8),
]
KIND_NAME = {"R": "RESEARCHER", "W": "WORK"}
SOURCES = ("crossref", "dblp", "openalex")


# ---------------------------------------------------------------- sampling core (pure functions)

def sha_hex(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def rank_hash(pair_id, seed=SEED):
    return sha_hex(seed + "|" + pair_id)


def sheet_order_hash(pair_id, seed=SEED):
    return sha_hex("sheet-order|" + seed + "|" + pair_id)


def band_ok(s, score):
    lo, hi = s["lo"], s["hi"]
    if lo is None:
        return True
    if score < lo:
        return False
    return True if hi is None else score < hi


def in_stratum(s, rec):
    if rec["kind"] != s["kind"] or rec["path"] != s["path"] or rec["outcome"] != s["outcome"]:
        return False
    if not band_ok(s, rec["score"]):
        return False
    if s["sources"] is not None and frozenset((rec["lsrc"], rec["rsrc"])) != frozenset(s["sources"]):
        return False
    return True


def band_text(s):
    if s["lo"] is None:
        return "any"
    return "[%g,1]" % s["lo"] if s["hi"] is None else "[%g,%g)" % (s["lo"], s["hi"])


def select(eligible, strata=STRATA, seed=SEED, diversity_min_pop=DIVERSITY_MIN_POP):
    """eligible: list of rec dicts (pairId, kind, path, outcome, score, lsrc, rsrc, lid, rid, bkey).
    Returns {stratum_id: info}. Strata are processed smallest population first (ties: spec order)."""
    pops = {s["id"]: [] for s in strata}
    overlaps = 0
    for rec in eligible:
        hit = [s for s in strata if in_stratum(s, rec)]
        if len(hit) > 1:
            overlaps += 1
        if hit:
            pops[hit[0]["id"]].append(rec)
    if overlaps:
        raise SystemExit("strata overlap on %d pairs; refusing to continue" % overlaps)
    order = sorted(range(len(strata)), key=lambda i: (len(pops[strata[i]["id"]]), i))
    used_mentions, bkey_count = set(), {}
    out = {}
    for i in order:
        s = strata[i]
        pop = sorted(pops[s["id"]], key=lambda r: (rank_hash(r["pairId"], seed), r["pairId"]))
        n = len(pop)
        if s["kind"] == "R":
            diversity = n >= diversity_min_pop and n > s["alloc"]
            cap = MAX_PAIRS_PER_BLOCKING_KEY
        else:
            diversity = n > s["alloc"]  # a stratum that is a full census needs no thinning
            cap = 2 if s["id"] == "W-E-C" else 1
        drawn, skipped_mention, skipped_key = [], 0, 0
        for rec in pop:
            if len(drawn) >= s["alloc"]:
                break
            if diversity:
                if s["kind"] == "R" and (rec["lid"] in used_mentions or rec["rid"] in used_mentions):
                    skipped_mention += 1
                    continue
                if bkey_count.get(rec["bkey"], 0) >= cap:
                    skipped_key += 1
                    continue
            drawn.append(rec)
            bkey_count[rec["bkey"]] = bkey_count.get(rec["bkey"], 0) + 1
            if s["kind"] == "R":
                used_mentions.add(rec["lid"])
                used_mentions.add(rec["rid"])
        for idx, rec in enumerate(drawn):
            rec["_stratum"] = s["id"]
            rec["_index"] = idx
            rec["_partition"] = "HOLDOUT" if idx % 2 == 0 else "CALIBRATION"
        out[s["id"]] = {"population": n, "diversity_applied": diversity, "drawn": drawn,
                        "skipped_mention_repeat": skipped_mention, "skipped_blocking_key_cap": skipped_key,
                        "processing_rank": order.index(i) + 1}
    return out


# ---------------------------------------------------------------- IO helpers

def part_files(root):
    found = []
    for dp, _dn, fn in os.walk(root):
        for f in fn:
            if f.startswith(".") or f.startswith("_") or f.endswith(".crc"):
                continue
            found.append(os.path.join(dp, f))
    return sorted(found)


def iter_jsonl(path):
    with open(path, "r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if line:
                yield json.loads(line)


def read_decisions(path, expect_sha, expect_bytes=None):
    """Stream the decisions file once: hash the bytes while parsing. Returns (recs, stats, sha, size)."""
    h = hashlib.sha256()
    size = 0
    recs, seen, dups = [], set(), 0
    with open(path, "rb") as fh:
        for raw in fh:
            h.update(raw)
            size += len(raw)
            raw = raw.strip()
            if not raw:
                continue
            d = json.loads(raw.decode("utf-8"))
            pid = d["pairId"]
            if pid in seen:
                dups += 1
                continue
            seen.add(pid)
            dec = d["decision"]
            kind = "R" if d["entityKind"] == "RESEARCHER" else "W"
            recs.append({
                "pairId": pid, "kind": kind, "path": d["matchPath"], "outcome": dec["decision"],
                "score": d["score"], "cand0": d["candidateIds"][0], "candidateIds": d["candidateIds"],
                "lid": d["pair"]["leftId"], "rid": d["pair"]["rightId"],
                "lwork": d["left"]["workId"], "rwork": d["right"]["workId"],
                "lsrc": d["left"]["sourceDataset"], "rsrc": d["right"]["sourceDataset"],
                "decisionId": dec["provenance"]["contentHash"],
                "reasonCodes": dec.get("reasonCodes", []),
            })
    sha = h.hexdigest()
    if expect_sha and sha != expect_sha:
        raise SystemExit("decisions sha256 mismatch: got %s expected %s" % (sha, expect_sha))
    if expect_bytes is not None and size != expect_bytes:
        raise SystemExit("decisions size mismatch: got %d expected %d" % (size, expect_bytes))
    return recs, {"duplicate_pairIds_dropped": dups}, sha, size


def load_candidates(cand_root):
    """candidateId -> (type, blockingKey); and per (type, blockingKey) candidate counts."""
    cmap, counts = {}, {}
    for p in part_files(cand_root):
        for c in iter_jsonl(p):
            cid = c["candidateId"]
            if cid in cmap:
                continue
            key = (c["candidateType"], c["blockingKey"])
            cmap[cid] = key
            counts[key] = counts.get(key, 0) + 1
    return cmap, counts


def load_works_index(works_root):
    """workId -> empty_title(bool). Duplicates across files keep the first and are counted."""
    idx, dups = {}, 0
    for p in part_files(works_root):
        for w in iter_jsonl(p):
            wid = w["workId"]
            if wid in idx:
                dups += 1
                continue
            idx[wid] = not (w.get("title") or "").strip()
    return idx, dups


def load_works_subset(works_root, needed):
    out = {}
    for p in part_files(works_root):
        for w in iter_jsonl(p):
            wid = w["workId"]
            if wid in needed and wid not in out:
                out[wid] = w
    return out


def load_profiles(profiles_root):
    idx = {}
    for p in part_files(profiles_root):
        for pr in iter_jsonl(p):
            idx.setdefault((pr["namespace"], pr["sourceAuthorId"]), pr)
    return idx


def load_v1_queue_ids(queue_dir):
    ids = set()
    for name in ("er-review-queue-v1.jsonl", "er-review-queue-v2.jsonl"):  # queue files only; never labels
        p = os.path.join(queue_dir, name)
        if os.path.exists(p):
            for q in iter_jsonl(p):
                ids.add(q["queueItemId"])
    return ids


# ---------------------------------------------------------------- eligibility

def apply_exclusions(recs, cmap, counts, works_empty, v1_ids, key_limit=BLOCKING_KEY_LIMIT):
    """Sets rec['bkey'] and returns (eligible, exclusion_counts). Counts are per reason (a pair may have several)."""
    ex = {"researcher_blocking_key_ge_%d" % key_limit: 0, "empty_title": 0, "in_gold_set_v1_queue": 0,
          "missing_work_record": 0, "missing_candidate": 0, "excluded_union": 0}
    big_keys = {k for k, n in counts.items() if k[0] == "MENTION_MENTION" and n >= key_limit}
    eligible = []
    for r in recs:
        c = cmap.get(r["cand0"])
        reasons = []
        if c is None:
            ex["missing_candidate"] += 1
            reasons.append("missing_candidate")
            r["bkey"] = None
        else:
            r["bkey"] = c[1]
            if r["kind"] == "R" and c in big_keys:
                ex["researcher_blocking_key_ge_%d" % key_limit] += 1
                reasons.append("big")
        lw, rw = works_empty.get(r["lwork"]), works_empty.get(r["rwork"])
        if lw is None or rw is None:
            ex["missing_work_record"] += 1
            reasons.append("missing_work")
        elif lw or rw:
            ex["empty_title"] += 1
            reasons.append("empty_title")
        if r["pairId"] in v1_ids:
            ex["in_gold_set_v1_queue"] += 1
            reasons.append("v1")
        if reasons:
            ex["excluded_union"] += 1
        else:
            eligible.append(r)
    return eligible, ex, len(big_keys)


# ---------------------------------------------------------------- sheet rows

def clean(v):
    if v is None:
        return ""
    return " ".join(str(v).replace("\r", " ").replace("\n", " ").replace("\t", " ").split())


def find_mention(work, mention_id):
    for a in work.get("authors", []):
        if a.get("mentionId") == mention_id:
            return a
    return None


def authors_text(work, target_id):
    auth = work.get("authors", [])
    shown = auth[:MAX_AUTHORS_SHOWN]
    appended = 0
    if target_id and not any(a.get("mentionId") == target_id for a in shown):
        t = find_mention(work, target_id)
        if t is not None:
            shown = shown + [t]
            appended = 1
    parts = []
    for a in shown:
        nm = clean(a.get("rawName"))
        parts.append("%s. [[%s]]" % (a.get("position"), nm) if a.get("mentionId") == target_id and target_id else "%s. %s" % (a.get("position"), nm))
    more = len(auth) - (len(shown) - appended) - appended
    text = " | ".join(parts)
    if more > 0:
        text += " | (+%d more authors not shown)" % more
    return text


def profile_text(m, profiles):
    out, seen = [], set()
    for ident in (m.get("orcid"), m.get("sourceAuthorId")):
        if not ident:
            continue
        for ns in sorted({k[0] for k in profiles}):
            pr = profiles.get((ns, ident))
            if pr is None or pr["profileKey"] in seen:
                continue
            seen.add(pr["profileKey"])
            bits = [pr["profileKey"], "name=" + clean(pr.get("displayName"))]
            if pr.get("nameVariants"):
                bits.append("variants=" + "; ".join(clean(x) for x in pr["nameVariants"]))
            if pr.get("affiliationNames"):
                bits.append("affiliations=" + "; ".join(clean(x) for x in pr["affiliationNames"]))
            if pr.get("externalIds"):
                bits.append("externalIds=" + clean(json.dumps(pr["externalIds"], sort_keys=True, ensure_ascii=False)))
            out.append(" / ".join(bits))
    return " || ".join(out)


SIDE_FIELDS = ["sourceDataset", "snapshot", "sourceRecordId", "recordType", "workId", "title", "year", "venue", "doi",
               "arxivId", "ee_links", "author_count", "authors", "mentionId", "rawName", "normalizedName", "position",
               "sourceAuthorId", "orcid", "affiliations", "profiles"]
COLUMNS = (["sheet_row", "pairId", "kind"] + ["L_" + f for f in SIDE_FIELDS] + ["R_" + f for f in SIDE_FIELDS]
           + ["shared_coauthor_count", "shared_coauthors", "label", "labeler", "labeled_at", "note"])
FORBIDDEN_COLUMN_WORDS = ("score", "outcome", "path", "stratum", "partition", "reason", "decision", "confidence", "census")


def side_fields(rec, side, works, profiles):
    mid = rec["lid"] if side == "L" else rec["rid"]
    wid = rec["lwork"] if side == "L" else rec["rwork"]
    w = works[wid]
    prov = w.get("provenance", {})
    target = mid if rec["kind"] == "R" else None
    f = {"sourceDataset": prov.get("sourceDataset") or w.get("source"), "snapshot": prov.get("snapshot"),
         "sourceRecordId": w.get("sourceRecordId"), "recordType": w.get("recordType"), "workId": w["workId"],
         "title": w.get("title"), "year": w.get("year"), "venue": w.get("venueName"), "doi": w.get("doi"),
         "arxivId": w.get("arxivId"), "ee_links": " | ".join(clean(x) for x in (w.get("eeLinks") or [])),
         "author_count": len(w.get("authors", [])), "authors": authors_text(w, target)}
    if rec["kind"] == "R":
        m = find_mention(w, mid) or {}
        mp = m.get("provenance", {})
        f.update({"mentionId": mid, "rawName": m.get("rawName"), "normalizedName": m.get("normalizedName"),
                  "position": m.get("position"), "sourceAuthorId": m.get("sourceAuthorId"), "orcid": m.get("orcid"),
                  "affiliations": "; ".join(clean(x) for x in (m.get("affiliationNames") or [])),
                  "profiles": profile_text(m, profiles) if m else ""})
        f["sourceDataset"] = mp.get("sourceDataset") or f["sourceDataset"]
        f["snapshot"] = mp.get("snapshot") or f["snapshot"]
        f["sourceRecordId"] = mp.get("sourceRecordId") or f["sourceRecordId"]
    return {(side + "_" + k): clean(v) for k, v in f.items()}


def shared_coauthors(rec, works):
    def names(wid, mid):
        d = {}
        for a in works[wid].get("authors", []):
            if rec["kind"] == "R" and a.get("mentionId") == mid:
                continue
            d.setdefault(a.get("normalizedName"), clean(a.get("rawName")))
        return d
    a, b = names(rec["lwork"], rec["lid"]), names(rec["rwork"], rec["rid"])
    common = sorted(k for k in a if k and k in b)
    return len(common), "; ".join(a[k] for k in common)


def build_rows(selected, works, profiles, seed=SEED):
    ordered = sorted(selected, key=lambda r: (sheet_order_hash(r["pairId"], seed), r["pairId"]))
    rows = []
    for i, rec in enumerate(ordered, 1):
        row = {"sheet_row": str(i), "pairId": rec["pairId"], "kind": KIND_NAME[rec["kind"]]}
        row.update(side_fields(rec, "L", works, profiles))
        row.update(side_fields(rec, "R", works, profiles))
        n, names = shared_coauthors(rec, works)
        row["shared_coauthor_count"] = str(n)
        row["shared_coauthors"] = names
        for c in ("label", "labeler", "labeled_at", "note"):
            row[c] = ""
        rec["_sheet_row"] = i
        rows.append({c: row.get(c, "") for c in COLUMNS})
    return rows


# ---------------------------------------------------------------- writers

def write_text(path, text):
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(text)


def yaml_emit(obj, indent=0):
    pad = "  " * indent
    lines = []
    if isinstance(obj, dict):
        for k, v in obj.items():
            if isinstance(v, (dict, list)) and v:
                lines.append("%s%s:" % (pad, k))
                lines.extend(yaml_emit(v, indent + 1))
            else:
                lines.append("%s%s: %s" % (pad, k, json.dumps(v, ensure_ascii=False)))
    elif isinstance(obj, list):
        for v in obj:
            if isinstance(v, dict):
                sub = yaml_emit(v, indent + 1)
                first = sub[0].lstrip()
                lines.append("%s- %s" % (pad, first))
                lines.extend(sub[1:])
            elif isinstance(v, list):
                lines.append("%s- %s" % (pad, json.dumps(v, ensure_ascii=False)))
            else:
                lines.append("%s- %s" % (pad, json.dumps(v, ensure_ascii=False)))
    return lines


def write_outputs(out_dir, rows, selected, result, strata, meta, seed=SEED):
    os.makedirs(out_dir, exist_ok=True)
    # sheet (UTF-8 with BOM so Excel opens it correctly)
    sheet = os.path.join(out_dir, "GOLD-SET-V2-sheet.csv")
    with open(sheet, "w", encoding="utf-8-sig", newline="") as fh:
        w = csv.DictWriter(fh, fieldnames=COLUMNS, lineterminator="\n", quoting=csv.QUOTE_MINIMAL)
        w.writeheader()
        w.writerows(rows)
    write_text(os.path.join(out_dir, "GOLD-SET-V2-sheet.json"), json.dumps(rows, ensure_ascii=False, indent=1) + "\n")
    # hidden key
    key_lines = []
    for rec in sorted(selected, key=lambda r: r["_sheet_row"]):
        key_lines.append(json.dumps({
            "sheet_row": rec["_sheet_row"], "pairId": rec["pairId"], "entityKind": KIND_NAME[rec["kind"]],
            "stratum": rec["_stratum"], "stratumIndex": rec["_index"], "partition": rec["_partition"],
            "outcome": rec["outcome"], "score": rec["score"], "matchPath": rec["path"],
            "decisionId": rec["decisionId"], "reasonCodes": rec["reasonCodes"], "candidateIds": rec["candidateIds"],
            "leftId": rec["lid"], "rightId": rec["rid"], "leftWorkId": rec["lwork"], "rightWorkId": rec["rwork"],
            "blockingKey": rec["bkey"], "rankHash": rank_hash(rec["pairId"], seed)}, ensure_ascii=False, sort_keys=True))
    write_text(os.path.join(out_dir, "GOLD-SET-V2-key.jsonl"), "\n".join(key_lines) + "\n")
    # manifest
    table = []
    for s in strata:
        r = result[s["id"]]
        d = r["drawn"]
        table.append({
            "id": s["id"], "kind": KIND_NAME[s["kind"]], "matchPath": s["path"], "outcome": s["outcome"],
            "scoreBand": band_text(s) + ("" if s["sources"] is None else " sources=%s+%s" % s["sources"]),
            "census_stratum": s["census"], "allocation": s["alloc"], "population": r["population"],
            "drawn": len(d), "short_of_allocation": max(0, s["alloc"] - len(d)),
            "holdout": sum(1 for x in d if x["_partition"] == "HOLDOUT"),
            "calibration": sum(1 for x in d if x["_partition"] == "CALIBRATION"),
            "diversity_rules_applied": r["diversity_applied"],
            "skipped_mention_repeat": r["skipped_mention_repeat"],
            "skipped_blocking_key_or_doi_cap": r["skipped_blocking_key_cap"],
            "processing_rank_smallest_first": r["processing_rank"],
            "note": s["note"]})
    kinds = {"RESEARCHER": sum(1 for x in selected if x["kind"] == "R"), "WORK": sum(1 for x in selected if x["kind"] == "W")}
    parts = {"HOLDOUT": sum(1 for x in selected if x["_partition"] == "HOLDOUT"),
             "CALIBRATION": sum(1 for x in selected if x["_partition"] == "CALIBRATION")}
    manifest = {
        "version": "GOLD-SET-V2", "kind": "real-data",
        "source": {"run": "run:v1:03aa19cf03437758a0da587d01b59ee5", "policy": "er-policy-v2",
                   "decisions_file": ".ops/rehearsal/er-out/decisions.jsonl", "decisions_sha256": meta["sha"],
                   "decisions_bytes": meta["size"], "decisions_total": meta["total"],
                   "hadoop_run": "run:v1:8153fe37ecf99b60c14f1cc326ab1ab4",
                   "side_by_side_sources": ["er-in/works (union of dblp, crossref, openalex)", "er-in/profiles", "er-in/candidates (blockingKey join)"]},
        "seed": seed, "rank_rule": "sha256(seed + '|' + pairId) ascending; ties by pairId",
        "sheet_order_rule": "sha256('sheet-order|' + seed + '|' + pairId) ascending",
        "stratum_processing": "smallest eligible population first (ties: order of the strata table)",
        "diversity_interpretation": {
            "researcher": "strata with eligible population >=100 and population > allocation: no mention ID (left or right) may "
                          "repeat anywhere in the sample (mentions drawn by earlier strata, including exempt small ones, count), "
                          "and at most 2 pairs per blockingKey over the whole sample",
            "work": "at most 1 pair per DOI group (blockingKey of the work-doi candidate) over the whole sample, 2 in W-E-C; "
                    "not applied to a stratum whose population does not exceed its allocation (full census)",
            "no_backfill": "a stratum that cannot reach its allocation is reported short; no other stratum is enlarged"},
        "path_names": {"DETERMINISTIC": "DETERMINISTIC_BIBLIOGRAPHIC in the decisions file"},
        "band_rule": "half-open [lo,hi), lower edge included; the top band [lo,1] includes 1.0. "
                     "W-E-A-1 [.5,.8) and W-E-A-2 [.8,.9) are as specified and differ from the generic band list.",
        "decisionId_note": "the decisions file has no decisionId field; decisionId in the key is decision.provenance.contentHash",
        "exclusions": meta["exclusions"],
        "universe": {"decisions": meta["total"], "eligible_after_exclusions": meta["eligible"],
                     "blocking_keys_with_ge_1000_candidates": meta["big_keys"],
                     "gold_set_v1_queue_pairIds_loaded": meta["v1_ids"]},
        "strata": table,
        "totals": {"sampled_pairs": len(selected), "distinct_pairIds": len({x["pairId"] for x in selected}),
                   "by_kind": kinds, "by_partition": parts,
                   "target": 220, "target_by_kind": {"RESEARCHER": 160, "WORK": 60}},
        "split": {"rule": "within each stratum in hash order, even index -> HOLDOUT, odd index -> CALIBRATION; odd remainders go to HOLDOUT; fixed before any labels exist",
                  "counts": parts},
        "sheet": {"file": "GOLD-SET-V2-sheet.csv", "json_twin": "GOLD-SET-V2-sheet.json", "rows": len(rows),
                  "blind": "no outcome, score, match path, stratum, partition, or reason codes",
                  "authors_shown_cap": "up to %d authors per record; the labeled mention is always shown and marked [[ ]]; author_count is the true total" % MAX_AUTHORS_SHOWN,
                  "encoding": "UTF-8 with BOM, LF line endings"},
        "key": {"file": "GOLD-SET-V2-key.jsonl", "hidden_from_labeler": True},
        "label_mapping": {"SAME": "MATCH", "DIFFERENT": "NON_MATCH", "UNSURE": "AMBIGUOUS"},
        "gold_set_v1": {"statement": "GOLD-SET-V1 (synthetic, 168 pairs, frozen at experiments/eval/raw/g1_er/GOLD-SET-V1.json) stays as the "
                                      "policy-logic check. GOLD-SET-V2 is real-data and does not replace it.",
                        "queue_excluded_from_v2": "pairIds of er-review-queue-v1.jsonl and er-review-queue-v2.jsonl"},
        "labels": {"owner": "human", "labels_read_by_this_job": False,
                   "suggested_location": "modules/entity-resolution/gold/labels/ (human-owned) under a v2 naming scheme, e.g. "
                                          "gold-set-v2-labels-<initials>-<batch>.jsonl, or keep the completed CSV as "
                                          "GOLD-SET-V2-sheet.labeled.csv in experiments/gold-set-v2/; the human decides",
                   "note": "SHA256SUMS covers the blank sheet; copy the sheet before filling it in so the original stays verifiable"},
    }
    write_text(os.path.join(out_dir, "manifest.yaml"), "# GOLD-SET-V2 manifest (generated by scripts/build_sheet.py; deterministic)\n" + "\n".join(yaml_emit(manifest)) + "\n")


def write_sums(out_dir, names):
    lines = []
    for n in names:
        p = os.path.join(out_dir, n)
        if os.path.exists(p):
            with open(p, "rb") as fh:
                lines.append("%s  %s" % (hashlib.sha256(fh.read()).hexdigest(), n))
    write_text(os.path.join(out_dir, "SHA256SUMS"), "\n".join(lines) + "\n")


SUM_FILES = ["GOLD-SET-V2-sheet.csv", "GOLD-SET-V2-sheet.json", "GOLD-SET-V2-key.jsonl", "manifest.yaml",
             "LABELING-GUIDE.md", "scripts/build_sheet.py", "tests/test_sampler.py"]


# ---------------------------------------------------------------- driver

def run(decisions, er_in, queue_dir, out_dir, strata=STRATA, seed=SEED, expect_sha=EXPECTED_DECISIONS_SHA256,
        expect_bytes=EXPECTED_DECISIONS_BYTES, key_limit=BLOCKING_KEY_LIMIT, sums=True, log=print):
    log("reading decisions (streaming, hashing)")
    recs, dstats, sha, size = read_decisions(decisions, expect_sha, expect_bytes)
    log("decisions: %d pairs, sha256 %s, %d bytes" % (len(recs), sha, size))
    cmap, counts = load_candidates(os.path.join(er_in, "candidates"))
    works_root = os.path.join(er_in, "works")
    works_empty, wdups = load_works_index(works_root)
    v1_ids = load_v1_queue_ids(queue_dir)
    eligible, ex, big = apply_exclusions(recs, cmap, counts, works_empty, v1_ids, key_limit)
    ex["duplicate_pairIds_dropped"] = dstats["duplicate_pairIds_dropped"]
    ex["duplicate_workIds_in_works_input"] = wdups
    log("eligible: %d of %d; exclusions %s" % (len(eligible), len(recs), ex))
    result = select(eligible, strata, seed)
    selected = [r for s in strata for r in result[s["id"]]["drawn"]]
    needed = set()
    for r in selected:
        needed.add(r["lwork"])
        needed.add(r["rwork"])
    works = load_works_subset(works_root, needed)
    missing = needed - set(works)
    if missing:
        raise SystemExit("works missing for sampled pairs: %s" % sorted(missing)[:5])
    profiles = load_profiles(os.path.join(er_in, "profiles"))
    rows = build_rows(selected, works, profiles, seed)
    meta = {"sha": sha, "size": size, "total": len(recs), "eligible": len(eligible), "exclusions": ex,
            "big_keys": big, "v1_ids": len(v1_ids)}
    write_outputs(out_dir, rows, selected, result, strata, meta, seed)
    if sums:
        write_sums(out_dir, SUM_FILES)
    return result, selected, rows


def main(argv=None):
    here = os.path.dirname(os.path.abspath(__file__))
    out_default = os.path.dirname(here)
    root = os.path.dirname(os.path.dirname(out_default))
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--repo-root", default=root)
    ap.add_argument("--out-dir", default=out_default)
    a = ap.parse_args(argv)
    ops = os.path.join(a.repo_root, ".ops", "rehearsal")
    result, selected, rows = run(os.path.join(ops, "er-out", "decisions.jsonl"), os.path.join(ops, "er-in"),
                                 os.path.join(a.repo_root, "modules", "entity-resolution", "gold", "queue"), a.out_dir)
    for s in STRATA:
        r = result[s["id"]]
        print("%-9s pop=%-7d alloc=%-3d drawn=%-3d" % (s["id"], r["population"], s["alloc"], len(r["drawn"])))
    print("sampled=%d distinct=%d" % (len(selected), len({x["pairId"] for x in selected})))
    return 0


if __name__ == "__main__":
    sys.exit(main())
