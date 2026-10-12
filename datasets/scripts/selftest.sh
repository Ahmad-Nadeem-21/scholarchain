#!/usr/bin/env bash
# Offline self-test for datasets/scripts. No network access: fetch-sample.sh runs either
# in --dry-run mode, through argument rejections that exit before curl, or against an
# offline curl stub placed first on PATH (section 2b). The stub never opens a connection.
# Owner: dataset-engineer.
set -euo pipefail
# shellcheck source=datasets/scripts/common.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/common.sh"

S="$DATASET_SCRIPTS_DIR"
pass=0 failed=0
ok()  { pass=$((pass + 1)); printf 'PASS %s\n' "$1"; }
bad() { failed=$((failed + 1)); printf 'FAIL %s\n' "$1"; }

# expect_rc NAME EXPECTED_RC PATTERN -- command...
expect_rc() {
  local name="$1" want="$2" pattern="$3"; shift 4
  local out rc
  set +e; out="$("$@" 2>&1)"; rc=$?; set -e
  if [[ $rc -eq $want ]] && { [[ -z "$pattern" ]] || grep -Eq -- "$pattern" <<<"$out"; }; then
    ok "$name"
  else
    bad "$name (rc=$rc want=$want)"; printf '%s\n' "$out" | sed 's/^/    | /'
  fi
}

tmpd="$(mktemp -d "${TMPDIR:-/tmp}/scholarchain-dataset-selftest.XXXXXX")"
trap 'rm -rf -- "$tmpd"' EXIT

# 1. Syntax.
for f in "$S"/*.sh; do
  if bash -n "$f"; then ok "bash -n ${f##*/}"; else bad "bash -n ${f##*/}"; fi
done

# 2. fetch-sample.sh is bounded by default and never touches the network in these cases.
expect_rc "fetch: dblp dry-run defaults to 1 MiB bound" 0 'bound: +first 1048576 bytes' -- \
  bash "$S/fetch-sample.sh" --dataset dblp --dry-run --out-dir "$tmpd/work"
expect_rc "fetch: dry-run writes nothing" 0 '' -- test ! -e "$tmpd/work"
expect_rc "fetch: enrichment dataset without --url is refused" 1 'url is required' -- \
  bash "$S/fetch-sample.sh" --dataset openalex --dry-run
expect_rc "fetch: unknown dataset is refused" 1 'Unknown dataset' -- \
  bash "$S/fetch-sample.sh" --dataset arxiv --dry-run
expect_rc "fetch: above 64 MiB ceiling without --full is refused" 1 'requires --full' -- \
  bash "$S/fetch-sample.sh" --dataset dblp --max-bytes 67108865 --dry-run
expect_rc "fetch: --full with --max-bytes is refused" 1 'mutually exclusive' -- \
  bash "$S/fetch-sample.sh" --dataset dblp --full --max-bytes 10 --dry-run
expect_rc "fetch: --full is reported as unbounded" 0 'bound: +NONE' -- \
  bash "$S/fetch-sample.sh" --dataset dblp --full --dry-run --out-dir "$tmpd/work"
expect_rc "fetch: http:// is refused" 1 'Only https' -- \
  bash "$S/fetch-sample.sh" --dataset dblp --url http://example.invalid/x --dry-run
expect_rc "fetch: output under datasets/samples is refused" 1 'samples are synthetic only' -- \
  bash "$S/fetch-sample.sh" --dataset dblp --dry-run --out-dir "$DATASETS_SAMPLES_DIR"
expect_rc "fetch: '..' escape into samples is refused" 1 "'\\.\\.' components|samples are synthetic only" -- \
  bash "$S/fetch-sample.sh" --dataset dblp --dry-run --out-dir "$tmpd/nonexistent/../x"
expect_rc "fetch: query string is not recorded as source_url" 0 'source_url: +https://example.invalid/f.gz$' -- \
  bash "$S/fetch-sample.sh" --dataset crossref --url 'https://example.invalid/f.gz?sig=SECRET' --dry-run --out-dir "$tmpd/work"
expect_rc "fetch: auth header env value is never printed" 0 'value not shown' -- \
  env SELFTEST_FAKE_KEY=do-not-print bash "$S/fetch-sample.sh" --dataset semantic_scholar \
    --url https://example.invalid/p.gz --auth-header-name x-test --auth-header-env SELFTEST_FAKE_KEY --dry-run --out-dir "$tmpd/work"
out="$(env SELFTEST_FAKE_KEY=do-not-print bash "$S/fetch-sample.sh" --dataset semantic_scholar \
  --url https://example.invalid/p.gz --auth-header-name x-test --auth-header-env SELFTEST_FAKE_KEY --dry-run --out-dir "$tmpd/work" 2>&1)"
if grep -q 'do-not-print' <<<"$out"; then bad "fetch: secret value leaked to output"; else ok "fetch: secret value absent from output"; fi

# 2b. fetch-sample.sh end to end against an offline curl stub (no network).
# The stub models the curl 8.x behaviour fetch-sample.sh relies on, as observed with the
# real curl 8.7.1 against a loopback server during Phase 3 repair-01:
#   - it ignores --range (like a server that ignores Range) and writes
#     SELFTEST_CURL_BYTES bytes, exiting 23 (curl write error) when stdout closes early;
#   - for host redirect.invalid it answers a redirect to other.invalid. With --location
#     and without "--max-redirs 0" it follows and sends the --config headers to the new
#     host (curl does not strip custom headers cross-host). With "--max-redirs 0" it
#     exits 47 without contacting the new host. Without --location it returns the
#     redirect body with exit 0.
# Each simulated request is appended to SELFTEST_CURL_LOG as "host=<h> headers=<cfg>".
stub_bin="$tmpd/stub-bin"
mkdir -p "$stub_bin"
cat >"$stub_bin/curl" <<'STUB'
#!/usr/bin/env bash
set -u
log="${SELFTEST_CURL_LOG:?}"
location=0 maxredirs="" cfg=0 out="" url=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --location) location=1 ;;
    --max-redirs) maxredirs="$2"; shift ;;
    --config) if [[ "$2" == "-" ]]; then cfg=1; fi; shift ;;
    --output) out="$2"; shift ;;
    --proto|--proto-redir|--max-time|--retry|--range) shift ;;
    --) url="$2"; shift ;;
  esac
  shift
done
headers=""
if [[ $cfg -eq 1 ]]; then headers="$(tr '\n' ' ')"; fi
host="${url#https://}"; host="${host%%/*}"
printf 'host=%s headers=%s\n' "$host" "$headers" >>"$log"
if [[ "$host" == "redirect.invalid" ]]; then
  if [[ $location -eq 0 ]]; then printf 'redirect body\n'; exit 0; fi
  if [[ "$maxredirs" == "0" ]]; then printf 'curl: (47) Maximum (0) redirects followed\n' >&2; exit 47; fi
  printf 'host=%s headers=%s\n' "other.invalid" "$headers" >>"$log"
fi
n="${SELFTEST_CURL_BYTES:-1052672}"
if [[ -n "$out" ]]; then head -c "$n" /dev/zero >"$out"; exit 0; fi
head -c "$n" /dev/zero || exit 23
STUB
chmod +x "$stub_bin/curl"
stub_path="$stub_bin:$PATH"

# check_sidecar FILE MAX_BYTES: file size equals MAX_BYTES, and the provenance sidecar and
# .sha256 agree with the file (bounded=true, max_bytes, bytes_written, sha256).
check_sidecar() {
  local f="$1" want="$2" size sha
  [[ -f "$f" && -f "$f.sha256" && -f "$f.provenance.json" ]] || { echo "missing output files for $f"; return 1; }
  size="$(wc -c <"$f" | tr -d '[:space:]')"
  [[ "$size" -eq "$want" ]] || { echo "size $size != cap $want"; return 1; }
  sha="$(sha256_of "$f")"
  [[ "$(awk '{print $1}' "$f.sha256")" == "$sha" ]] || { echo ".sha256 does not match file"; return 1; }
  "$py" - "$f.provenance.json" "$want" "$sha" <<'PY'
import json, sys
p = json.load(open(sys.argv[1], encoding="utf-8"))
want, sha = int(sys.argv[2]), sys.argv[3]
problems = [k for k, ok in (("bounded", p.get("bounded") is True),
                            ("max_bytes", p.get("max_bytes") == want),
                            ("bytes_written", p.get("bytes_written") == want),
                            ("sha256", p.get("sha256") == sha)) if not ok]
if problems:
    print("sidecar mismatch: " + ", ".join(problems) + " in " + json.dumps(p))
    sys.exit(1)
PY
}
py="$(find_python)"

: >"$tmpd/curl.log"
expect_rc "fetch(stub): default run caps an oversize response" 0 'wrote .*\(1048576 bytes' -- \
  env PATH="$stub_path" SELFTEST_CURL_LOG="$tmpd/curl.log" SELFTEST_CURL_BYTES=1052672 \
    bash "$S/fetch-sample.sh" --dataset dblp --url https://bounded.invalid/dblp.xml.gz --out-dir "$tmpd/stubwork"
if msg="$(check_sidecar "$tmpd/stubwork/dblp/dblp.xml.gz.first-1048576-bytes" 1048576)"; then
  ok "fetch(stub): default output is exactly 1048576 bytes and the sidecar records it"
else
  bad "fetch(stub): default cap or sidecar wrong: $msg"
fi
expect_rc "fetch(stub): --max-bytes 1000 caps a 5000-byte response" 0 'wrote .*\(1000 bytes' -- \
  env PATH="$stub_path" SELFTEST_CURL_LOG="$tmpd/curl.log" SELFTEST_CURL_BYTES=5000 \
    bash "$S/fetch-sample.sh" --dataset crossref --url https://bounded.invalid/c.gz --max-bytes 1000 --out-dir "$tmpd/stubwork"
if msg="$(check_sidecar "$tmpd/stubwork/crossref/c.gz.first-1000-bytes" 1000)"; then
  ok "fetch(stub): --max-bytes output is exactly 1000 bytes and the sidecar records it"
else
  bad "fetch(stub): --max-bytes cap or sidecar wrong: $msg"
fi

# Finding 4: an auth header must never follow a redirect to another host.
dummy_key="selftest-dummy-key-not-a-secret-7f3a"
: >"$tmpd/curl.log"
set +e
out="$(env PATH="$stub_path" SELFTEST_CURL_LOG="$tmpd/curl.log" SELFTEST_FAKE_KEY="$dummy_key" \
  bash "$S/fetch-sample.sh" --dataset semantic_scholar --url https://redirect.invalid/p.gz \
  --auth-header-name x-test --auth-header-env SELFTEST_FAKE_KEY --out-dir "$tmpd/stubwork" 2>&1)"
rc=$?
set -e
if [[ $rc -eq 1 ]] && grep -q 'Redirects are refused' <<<"$out"; then
  ok "fetch(stub): redirect with auth header is refused"
else
  bad "fetch(stub): redirect with auth header not refused (rc=$rc)"; printf '%s\n' "$out" | sed 's/^/    | /'
fi
if grep -q "^host=redirect.invalid .*x-test: $dummy_key" "$tmpd/curl.log"; then
  ok "fetch(stub): control - stub log shows the key sent to the origin host"
else
  bad "fetch(stub): control failed - key not seen at origin, so the cross-host check proves nothing"
fi
if grep -q '^host=other.invalid' "$tmpd/curl.log"; then
  bad "fetch(stub): request (and key) sent to redirect host other.invalid"
else
  ok "fetch(stub): no request and no key sent to the redirect host"
fi
if grep -qF "$dummy_key" <<<"$out"; then bad "fetch(stub): key value leaked to output"; else ok "fetch(stub): key value absent from output"; fi
if [[ -e "$tmpd/stubwork/semantic_scholar/p.gz.first-1048576-bytes" ]]; then
  bad "fetch(stub): refused redirect still wrote an output file"
else
  ok "fetch(stub): refused redirect wrote no output file"
fi
: >"$tmpd/curl.log"
expect_rc "fetch(stub): without an auth header, redirects are still followed" 0 'wrote ' -- \
  env PATH="$stub_path" SELFTEST_CURL_LOG="$tmpd/curl.log" SELFTEST_CURL_BYTES=2000 \
    bash "$S/fetch-sample.sh" --dataset crossref --url https://redirect.invalid/r.gz --max-bytes 1000 --out-dir "$tmpd/stubwork"
if grep -q '^host=other.invalid' "$tmpd/curl.log"; then ok "fetch(stub): unauthenticated redirect reached other.invalid"; else bad "fetch(stub): unauthenticated redirect not followed"; fi

# 3. make-sample.sh: complete records, truncation tolerance, idempotency, bounds.
expect_rc "make: dblp 3 records" 0 'records=3 ' -- \
  bash "$S/make-sample.sh" --format dblp-xml --in "$DATASETS_SAMPLES_DIR/dblp/sample.xml" --out "$tmpd/d3.xml" --records 3
sha1="$(sha256_of "$tmpd/d3.xml")"
expect_rc "make: rerun is unchanged (idempotent)" 0 '^unchanged: ' -- \
  bash "$S/make-sample.sh" --format dblp-xml --in "$DATASETS_SAMPLES_DIR/dblp/sample.xml" --out "$tmpd/d3.xml" --records 3
sha2="$(sha256_of "$tmpd/d3.xml")"
if [[ "$sha1" == "$sha2" ]]; then ok "make: identical bytes on rerun"; else bad "make: bytes changed on rerun"; fi
py="$(find_python)"
if "$py" -c 'import sys,xml.etree.ElementTree as E; r=E.parse(sys.argv[1]).getroot(); sys.exit(0 if len(list(r))==3 else 1)' "$tmpd/d3.xml"; then
  ok "make: dblp output parses with 3 records"
else
  bad "make: dblp output does not parse with 3 records"
fi

gzip -c "$DATASETS_SAMPLES_DIR/dblp/sample.xml" >"$tmpd/full.xml.gz"
gz_size="$(wc -c <"$tmpd/full.xml.gz" | tr -d '[:space:]')"
head -c "$((gz_size * 3 / 4))" "$tmpd/full.xml.gz" >"$tmpd/trunc.xml.gz"
expect_rc "make: truncated gzip prefix yields complete records" 0 'truncated_input=true' -- \
  bash "$S/make-sample.sh" --format dblp-xml --in "$tmpd/trunc.xml.gz" --out "$tmpd/dt.xml" --records 100
if "$py" -c 'import sys,xml.etree.ElementTree as E; E.parse(sys.argv[1])' "$tmpd/dt.xml"; then
  ok "make: truncated-input output is well-formed XML"
else
  bad "make: truncated-input output is not well-formed"
fi

# 3b. dblp-xml record boundaries are found by tag, not by line (Phase 4 DEFECT fix).
# Fixtures are synthetic: keys under synthetic/ or homepages/synthetic/, names
# "Synthetic Author ...", hosts under example.invalid. The real DBLP layout
# '</incollection><incollection ...>' is modelled by fixture bnd-same-line.xml.
# dblp_case NAME FILE RECORDS "KEY1 KEY2 ...": exact record count and exact key list.
dblp_case() {
  local name="$1" in="$2" n="$3" keys="$4" out rc got
  set +e
  out="$(bash "$S/make-sample.sh" --format dblp-xml --in "$in" --out "$in.out" --records 100 2>&1)"
  rc=$?
  set -e
  if [[ $rc -ne 0 ]] || ! grep -q "records=$n " <<<"$out"; then
    bad "$name (rc=$rc, want records=$n)"; printf '%s\n' "$out" | sed 's/^/    | /'; return 0
  fi
  if ! got="$("$py" -c 'import sys,xml.etree.ElementTree as E; print(" ".join(str(c.get("key")) for c in E.parse(sys.argv[1]).getroot()))' "$in.out" 2>&1)"; then
    bad "$name: output does not parse: $got"; return 0
  fi
  if [[ "$got" == "$keys" ]]; then ok "$name"; else bad "$name: keys [$got] != [$keys]"; fi
}

cat >"$tmpd/bnd-same-line.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<dblp>
<incollection mdate="2020-01-01" key="synthetic/same/1">
<author>Synthetic Author A</author>
<title>One.</title>
</incollection><incollection mdate="2020-01-01" key="synthetic/same/2">
<author>Synthetic Author B</author>
<title>Two.</title>
</incollection><book mdate="2020-01-01" key="synthetic/same/3">
<title>Three.</title>
</book>
</dblp>
XML
dblp_case "make: dblp record start on the previous record's close-tag line" "$tmpd/bnd-same-line.xml" 3 \
  "synthetic/same/1 synthetic/same/2 synthetic/same/3"

cat >"$tmpd/bnd-three.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<dblp>
<article key="synthetic/three/1"><title>A.</title></article><article key="synthetic/three/2"><title>B.</title></article><www key="synthetic/three/3"><title>C.</title></www>
</dblp>
XML
dblp_case "make: dblp three records on one line" "$tmpd/bnd-three.xml" 3 \
  "synthetic/three/1 synthetic/three/2 synthetic/three/3"

cat >"$tmpd/bnd-person.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<dblp>
<person mdate="2020-01-01" key="homepages/synthetic/p1">
<author>Synthetic Author P</author>
<url>https://example.invalid/p1</url>
</person>
<data mdate="2020-01-01" key="synthetic/data/1"><title>D.</title></data>
</dblp>
XML
dblp_case "make: dblp person and data records (DTD children)" "$tmpd/bnd-person.xml" 2 \
  "homepages/synthetic/p1 synthetic/data/1"

cat >"$tmpd/bnd-comment.xml" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<dblp>
<article key="synthetic/c/1"><title>Kept.</title></article>
<!--
<article key="synthetic/comment/fake">
<title>Must not be extracted.</title>
</article>
-->
<article key="synthetic/c/2" publtype="a>b"><title><![CDATA[
<article key="synthetic/cdata/fake"></article>]]></title></article>
</dblp>
XML
dblp_case "make: dblp record-like text in comment, CDATA, attribute is not a record" "$tmpd/bnd-comment.xml" 2 \
  "synthetic/c/1 synthetic/c/2"

printf '%s\n' '<dblp>' '<article key="synthetic/x/1"><title>A.</title></article>' 'stray text' '</dblp>' >"$tmpd/bad-text.xml"
expect_rc "make: dblp text between records fails loudly" 1 'non-whitespace text between records' -- \
  bash "$S/make-sample.sh" --format dblp-xml --in "$tmpd/bad-text.xml" --out "$tmpd/bad.out" --records 10
printf '%s\n' '<dblp>' '<article key="synthetic/x/1"><title>A.</title></article><unknownrec key="synthetic/x/2"></unknownrec>' '</dblp>' >"$tmpd/bad-elem.xml"
expect_rc "make: dblp unknown top-level element fails loudly" 1 'not a record type declared' -- \
  bash "$S/make-sample.sh" --format dblp-xml --in "$tmpd/bad-elem.xml" --out "$tmpd/bad.out" --records 10
printf '%s\n' '<!DOCTYPE dblp [ <!ENTITY sneak "&#60;article key=&#34;synthetic/e/1&#34;>&#60;/article>"> ]>' '<dblp>&sneak;</dblp>' >"$tmpd/bad-ent.xml"
expect_rc "make: dblp entity value with markup fails loudly" 1 'internal DTD subset literal contains markup' -- \
  bash "$S/make-sample.sh" --format dblp-xml --in "$tmpd/bad-ent.xml" --out "$tmpd/bad.out" --records 10
printf '%s\n' '<dblp>' '<article key="synthetic/x/1" publtype="<article>"><title>A.</title></article>' '</dblp>' >"$tmpd/bad-attr.xml"
expect_rc "make: dblp '<' inside attribute value fails loudly" 1 "inside an attribute value" -- \
  bash "$S/make-sample.sh" --format dblp-xml --in "$tmpd/bad-attr.xml" --out "$tmpd/bad.out" --records 10
expect_rc "make: dblp --records 2 stops after two same-line records" 0 'records=2 truncated_input=false' -- \
  bash "$S/make-sample.sh" --format dblp-xml --in "$tmpd/bnd-three.xml" --out "$tmpd/bnd-three-2.xml" --records 2

head -c 1500 "$DATASETS_SAMPLES_DIR/openalex/works.jsonl" >"$tmpd/trunc.jsonl"
expect_rc "make: jsonl truncated last line is dropped" 0 'records=1 truncated_input=true' -- \
  bash "$S/make-sample.sh" --format jsonl --in "$tmpd/trunc.jsonl" --out "$tmpd/j.jsonl" --records 100
printf '{"a":1}\nnot json\n{"b":2}\n' >"$tmpd/bad.jsonl"
expect_rc "make: invalid JSON mid-file is an error" 1 'invalid JSON' -- \
  bash "$S/make-sample.sh" --format jsonl --in "$tmpd/bad.jsonl" --out "$tmpd/b.jsonl" --records 100
expect_rc "make: more than 10000 records needs --large" 1 'Pass --large' -- \
  bash "$S/make-sample.sh" --format jsonl --in "$tmpd/trunc.jsonl" --out "$tmpd/x.jsonl" --records 10001
expect_rc "make: output under datasets/samples is refused" 1 'samples are synthetic only' -- \
  bash "$S/make-sample.sh" --format jsonl --in "$tmpd/trunc.jsonl" --out "$DATASETS_SAMPLES_DIR/x.jsonl"

# 4. Manifest and sample validation.
expect_rc "validate-datasets.sh passes" 0 '^RESULT: PASS' -- bash "$S/validate-datasets.sh"
expect_rc "validate-datasets.sh --strict fails while placeholders remain" 1 'FAIL STRICT' -- bash "$S/validate-datasets.sh" --strict

# 4b. M8: subset_rule.exclusions. The real manifest must carry the human-decided DBLP
# reference/ exclusion; malformed exclusions in a scratch copy of datasets/ must fail.
"$py" - "$DATASETS_DIR/dataset-manifest.yaml" <<'PY' && ok "manifest: dblp excludes reference/ keys in smoke and integrated_run" || bad "manifest: dblp excludes reference/ keys in smoke and integrated_run"
import sys, yaml
m = yaml.safe_load(open(sys.argv[1], encoding="utf-8"))
ex = m["datasets"]["dblp"]["subset_rule"]["exclusions"]
hit = [e for e in ex if e.get("match") == {"field": "key", "op": "prefix", "value": "reference/"}]
assert len(hit) == 1, hit
assert sorted(hit[0]["applies_to"]) == ["integrated_run", "smoke"], hit[0]["applies_to"]
assert hit[0]["disposition"] == "excluded"
assert m["datasets"]["dblp"]["subset_rule"]["version"] == "dblp-subset-v1"
PY
m8root="$tmpd/m8repo"
mkdir -p "$m8root/datasets"
cp -R "$DATASETS_DIR/schemas" "$DATASETS_DIR/samples" "$DATASETS_DIR/scripts" "$m8root/datasets/"
# m8_write PYTHON-MUTATION: write a scratch manifest copy with dblp.subset_rule (variable
# sr) mutated. m8_case NAME PATTERN PYTHON-MUTATION: expect the validator to fail with PATTERN.
m8_write() {
  "$py" - "$DATASETS_DIR/dataset-manifest.yaml" "$m8root/datasets/dataset-manifest.yaml" "$1" <<'PY'
import sys, yaml
m = yaml.safe_load(open(sys.argv[1], encoding="utf-8"))
sr = m["datasets"]["dblp"]["subset_rule"]
exec(sys.argv[3])
with open(sys.argv[2], "w", encoding="utf-8") as f:
    yaml.safe_dump(m, f, sort_keys=False, allow_unicode=True)
PY
}
m8_case() {
  m8_write "$3"
  expect_rc "validate: M8 $1" 1 "$2" -- \
    "$py" "$S/lib/validate_datasets.py" --datasets-dir "$m8root/datasets"
}
m8_write 'pass'
expect_rc "validate: M8 unmodified scratch copy passes (control)" 0 '^RESULT: PASS' -- \
  "$py" "$S/lib/validate_datasets.py" --datasets-dir "$m8root/datasets"
m8_case "empty exclusions list fails" 'FAIL M8 .*exclusions: must be a non-empty list' 'sr["exclusions"] = []'
m8_case "missing decision fails" 'FAIL M8 .*exclusions\[0\]\.decision: missing' 'del sr["exclusions"][0]["decision"]'
m8_case "unknown match op fails" "FAIL M8 .*match\.op: 'regex'" 'sr["exclusions"][0]["match"]["op"] = "regex"'
m8_case "unknown scope fails" 'FAIL M8 .*applies_to: must be a list' 'sr["exclusions"][0]["applies_to"] = ["full"]'
m8_case "flagged-but-included disposition fails" "FAIL M8 .*disposition: must be 'excluded'" 'sr["exclusions"][0]["disposition"] = "flagged"'
m8_case "duplicate id fails" 'FAIL M8 .*duplicate id' 'sr["exclusions"].append(dict(sr["exclusions"][0]))'

printf '\nselftest: %d passed, %d failed\n' "$pass" "$failed"
[[ $failed -eq 0 ]]
