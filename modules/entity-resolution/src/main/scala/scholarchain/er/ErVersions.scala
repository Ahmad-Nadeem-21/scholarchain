package scholarchain.er

/** Code-level versions of the entity-resolution module.
  *
  * These name algorithms whose definition lives in code (normalizer, feature functions, schemas,
  * prompt). A change to any definition is a new version string here, never an edit in place. The
  * scoring policy (weights, thresholds, bands, reliabilities, rule switches) is NOT here: it is
  * data, versioned by its own `policyVersion` in a policy file (see
  * scholarchain.er.policy.MatchPolicy), and every policy change bumps that version.
  *
  * Two policy generations are executable by this code:
  *   - `er-policy-v1` (frozen pre-label baseline; features `er-features-v1`, normalizer
  *     `er-normalize-v1`, no v2 rule switches). Its file is never edited. It is frozen in OUTCOMES
  *     only (review A5): decision, path, and target per pair are pinned by Phase4SampleSpec. Its
  *     output bytes are not frozen: a v1 run writes the current envelope `er-decision-v2` (with no
  *     `relation`), and its input digest encodes a missing content hash as `content-hash-absent`
  *     (minor 13). No consumer may compare v1 decision bytes across code versions.
  *   - `er-policy-v2` (current; features `er-features-v2`, normalizer `er-normalize-v2`).
  */
object ErVersions:

  /** Scoring policy that the module defaults and the pinned tests use (resource
    * `policy/er-policy-v2.json`). It stays selectable and byte-for-byte unchanged.
    */
  val CurrentPolicy: String = "er-policy-v2"

  /** er-policy-v3 (resource `policy/er-policy-v3.json`): er-policy-v2 plus the rule switch
    * `rules.duplicateSourceRecord` (reason `duplicate-source-record`, Phase 16 M1 fix). Features
    * (`er-features-v2`), normalizer, and thresholds are unchanged. Callers select it with
    * `--policy er-policy-v3` (classpath resource) on every ER CLI; the policy version and the
    * config digest change, so run IDs differ from an er-policy-v2 run over the same inputs.
    */
  val PolicyV3: String = "er-policy-v3"

  /** Frozen pre-label baseline policy (resource `policy/er-policy-v1.json`, never edited). It was
    * calibrated in-sample on the synthetic Phase 4 sample.
    */
  val BaselinePolicy: String = "er-policy-v1"

  /** Text, name, title, and identifier normalization (scholarchain.er.normalize.ErNormalize). v2 =
    * v1 plus: a DataCite arXiv DOI (`10.48550/arXiv.<id>`) is classified as the arXiv identifier
    * `<id>`, not as a DOI.
    */
  val Normalizer: String = "er-normalize-v2"
  val NormalizerV1: String = "er-normalize-v1"

  /** Feature definitions (scholarchain.er.features.Features). v2 = v1 plus: identifiers asserted
    * only by a source author profile are features (`id.asserted.agree`, `id.asserted.disagree`),
    * not authoritative identifiers, and an asserted DBLP value counts only when it resolves to one
    * DBLP person key; `work.linked` also holds for works that agree only on arXiv with a DOI on one
    * side (same work, or a preprint and its version of record); and `affiliation.name_similarity`
    * ignores the policy's generic affiliation words (`featureParams.affiliationStopWords`). The
    * absence rule works per pair of names: a pair of printed names is comparable only when both
    * names keep at least one token after the generic words are removed, the feature is the best
    * token Jaccard over the comparable pairs, and it is absent only when no pair is comparable
    * (review-03 R1; wording corrected in review-04 n1).
    *
    * er-features-v2 was unpublished and never evaluated against labels, so repair-02 and repair-03
    * corrected it in place. Repair-04 (human decision 4) declares it FINAL: after the first gold
    * evaluation, any change to a feature definition is a new feature version (and a new policy
    * version), never another in-place edit.
    *
    * Policy finality (review-05 n2-r04): `er-policy-v2` is likewise FINAL, as approved in
    * review-report-05. Its file is byte-pinned by MatchPolicySpec at sha256
    * 2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e. After the first gold
    * evaluation, any change to it (weights, thresholds, bands, qualifying lists, rules, feature
    * parameters) requires a new policy file `er-policy-v3`, never an edit in place.
    *
    * Known score-only residual (review-04 m1, human decision 2 of repair-04, not fixed): the
    * stop-word list has no ASCII transliterations ("universitaet", "fuer") and no non-Latin forms
    * (for example Cyrillic "университет", "институт"), so such generic words still count as shared
    * tokens in `affiliation.name_similarity`. Since er-policy-v2 repair-04 this feature qualifies
    * neither an accept (`acceptRequiresAnyOf`) nor LLM eligibility (`llmRequiresAnyOf`); only
    * `affiliation.id_overlap` does. The residual can therefore raise a score (weight 1.0) but
    * cannot by itself turn an UNRESOLVED pair into an ACCEPTED one or send it to the model.
    */
  val Features: String = "er-features-v2"
  val FeaturesV1: String = "er-features-v1"

  /** Output envelope written by the resolver (scholarchain.er.model.ErDecision) for every policy
    * generation, including er-policy-v1 runs (review A5: v1 is frozen in outcomes only). v2 adds
    * the optional typed `relation` (VERSION_OF).
    */
  val DecisionEnvelope: String = "er-decision-v2"

  /** Strict JSON schema of an LLM adjudication response (unchanged). */
  val AdjudicationSchema: String = "er-adjudication-v1"

  /** Adjudication prompt template (resource `prompts/er-adjudicate-prompt-v1.txt`, unchanged). */
  val AdjudicationPrompt: String = "er-adjudicate-prompt-v1"

  /** Review queue item format written under `gold/queue/`. v2 splits record-stated identifiers from
    * profile-asserted identifiers.
    */
  val ReviewQueue: String = "er-review-queue-v2"

  /** Domain of the deterministic calibration / hold-out split of queue items. */
  val QueueSplit: String = "er-queue-split-v1"

  /** Name of the human gold-label line format (defined and read only by the eval package). */
  val GoldLabel: String = "er-gold-label-v1"

  /** Evaluation report format. v2: partitions (hold-out, calibration), per-origin breakdown, probes
    * treated as not decided, inverse-probability-weighted recall.
    */
  val EvaluationReport: String = "er-eval-report-v2"

  /** ER blocking-key definitions (recommended Hadoop spec and recall probes). v2 = v1 keys computed
    * with er-normalize-v2 (arXiv DOIs keyed as arXiv).
    */
  val Blocking: String = "er-block-keys-v2"
