# Group 2: graph correctness, v2 vs v3 (REAL-DATA LOCAL n10000)
v2 run run:v1:640666acad851b6bff49e24cb06fa7b7 (frozen, unchanged); v3 run run:v1:e4dbc0e76bf8faffed2a4588476375e5 (er-policy-v3, new). The v3 graph was read-only from Parquet; 778 files, indexed with sha256 in `raw/v3-run-file-index.tsv` (identical to the M1 index of the same run: True). The v3 M1 figures equal the frozen M1 check (True).
| check | v2 | v3 | v3 - v2 | source |
|---|---|---|---|---|
| rows: author_mentions | 123316 | 123316 | 0 | table_row_counts |
| rows: authored | 50815 | 50789 | -26 | table_row_counts |
| rows: authorship | 123316 | 123316 | 0 | table_row_counts |
| rows: coauthor | 175807 | 175705 | -102 | table_row_counts |
| rows: disagree | 103423 | 103423 | 0 | table_row_counts |
| rows: paths_results | 0 | 0 | 0 | table_row_counts |
| rows: researchers | 39655 | 39655 | 0 | table_row_counts |
| rows: resolves_to | 123316 | 123316 | 0 | table_row_counts |
| rows: source_works | 29354 | 29354 | 0 | table_row_counts |
| rows: support | 187640 | 187442 | -198 | table_row_counts |
| rows: works | 10104 | 10095 | -9 | table_row_counts |
| integrity violations: authored.fromId -> researchers | 0 | 0 | 0 | referential_integrity |
| integrity violations: authored.toId -> works.canonicalWorkId | 0 | 0 | 0 | referential_integrity |
| integrity violations: authorship_records.mentionId -> author_mentions | 0 | 0 | 0 | referential_integrity |
| integrity violations: authorship_records.researcherId -> researchers | 0 | 0 | 0 | referential_integrity |
| integrity violations: authorship_records.workId -> source_works.workId | 0 | 0 | 0 | referential_integrity |
| INFORMATIONAL integrity violations: authorship_records.workId -> works.canonicalWorkId | 80670 | 80715 | 45 | referential_integrity |
| integrity violations: coauthor.researcherA -> researchers | 0 | 0 | 0 | referential_integrity |
| integrity violations: coauthor.researcherB -> researchers | 0 | 0 | 0 | referential_integrity |
| integrity violations: coauthor_support.edgeId -> coauthor.edgeId | 0 | 0 | 0 | referential_integrity |
| integrity violations: coauthor_support.workId -> works.canonicalWorkId | 0 | 0 | 0 | referential_integrity |
| integrity violations: resolves_to.fromId -> author_mentions | 0 | 0 | 0 | referential_integrity |
| integrity violations: resolves_to.toId -> researchers | 0 | 0 | 0 | referential_integrity |
| integrity violations: source_works.canonicalWorkId -> works | 0 | 0 | 0 | referential_integrity |
| duplicates: author_mentions duplicate mentionId | 0 | 0 | 0 | duplicates |
| duplicates: authored duplicate (fromId, toId) rows | 0 | 0 | 0 | duplicates |
| duplicates: authored duplicate edgeId rows | 0 | 0 | 0 | duplicates |
| duplicates: coauthor duplicate (researcherA, researcherB, windowKey) rows | 0 | 0 | 0 | duplicates |
| duplicates: coauthor duplicate edgeId rows | 0 | 0 | 0 | duplicates |
| duplicates: coauthor rows | 175807 | 175705 | -102 | duplicates |
| duplicates: coauthor rows duplicated on edgeId or on (researcherA, researcherB, windowKey), each row once | 0 | 0 | 0 | duplicates |
| duplicates: coauthor rows violating canonical order (researcherA >= researcherB) | 0 | 0 | 0 | duplicates |
| duplicates: coauthor self-loops (A == B) | 0 | 0 | 0 | duplicates |
| duplicates: coauthor_support duplicate (edgeId, workId) rows | 0 | 0 | 0 | duplicates |
| duplicates: researchers duplicate researcherId | 0 | 0 | 0 | duplicates |
| duplicates: resolves_to duplicate fromId rows | 0 | 0 | 0 | duplicates |
| duplicates: works duplicate canonicalWorkId | 0 | 0 | 0 | duplicates |
| duplicates: duplicate_rate_edge_rows | 0.0000 | 0.0000 | 0.0000 | duplicates |
| orphans: author mentions without a resolves_to edge | 0 | 0 | 0 | orphans |
| orphans: coauthor edge rows without any support row | 0 | 0 | 0 | orphans |
| orphans: coauthor_support rows whose edge is missing | 0 | 0 | 0 | orphans |
| orphans: researchers in no coauthor edge (any window) | 7999 | 8018 | 19 | orphans |
| orphans: researchers without any AUTHORED edge | 0 | 0 | 0 | orphans |
| orphans: researchers without any authorship record | 0 | 0 | 0 | orphans |
| orphans: researchers without any resolves_to edge | 0 | 0 | 0 | orphans |
| orphans: works without any AUTHORED edge | 0 | 0 | 0 | orphans |
| support: edge_rows | 175807 | 175705 | -102 | coauthor_edge_support |
| support: edges_with_ge1_verified_support | 175807 | 175705 | -102 | coauthor_edge_support |
| support: support_rate | 1.0000 | 1.0000 | 0.0000 | coauthor_edge_support |
| support: edges_all_support_rows_verified | 175807 | 175705 | -102 | coauthor_edge_support |
| support: fully_verified_rate | 1.0000 | 1.0000 | 0.0000 | coauthor_edge_support |
| support: edges_jointPublicationCount_equals_support_rows | 175807 | 175705 | -102 | coauthor_edge_support |
| support: count_match_rate | 1.0000 | 1.0000 | 0.0000 | coauthor_edge_support |
| support: support_rows | 187640 | 187442 | -198 | coauthor_edge_support |
| support: support_rows_verified | 187640 | 187442 | -198 | coauthor_edge_support |
| provenance audit: traced of 20 | 20 | 20 | 0 | provenance_audit (seed 16, sorted edgeId sample) |
| provenance audit: all supporting works carry a DBLP key, of 20 | 19 | 20 | 1 | provenance_audit |
| M1: canonical_works | 10104 | 10095 | -9 | m1/v2-frozen vs g2_graph_v3 m1_duplicate_doi |
| M1: duplicate_doi_clusters | 5 | 2 | -3 | m1/v2-frozen vs g2_graph_v3 m1_duplicate_doi |
| M1: works_in_clusters | 20 | 8 | -12 | m1/v2-frozen vs g2_graph_v3 m1_duplicate_doi |
| M1: excess_works | 15 | 6 | -9 | m1/v2-frozen vs g2_graph_v3 m1_duplicate_doi |
| M1 2015-2018: edge_rows | 29389 | 29389 | 0 | m1/v2-frozen vs g2_graph_v3 |
| M1 2015-2018: support_rows | 32710 | 32710 | 0 | m1/v2-frozen vs g2_graph_v3 |
| M1 2015-2018: inflated_rows | 561 | 561 | 0 | m1/v2-frozen vs g2_graph_v3 |
| M1 2015-2018: excess_support_rows | 1122 | 1122 | 0 | m1/v2-frozen vs g2_graph_v3 |
| M1 2015-2018: excess_support_share | 0.0343 | 0.0343 | 0.0000 | m1/v2-frozen vs g2_graph_v3 |
| M1 2015-2023: edge_rows | 87373 | 87322 | -51 | m1/v2-frozen vs g2_graph_v3 |
| M1 2015-2023: support_rows | 93820 | 93721 | -99 | m1/v2-frozen vs g2_graph_v3 |
| M1 2015-2023: inflated_rows | 591 | 567 | -24 | m1/v2-frozen vs g2_graph_v3 |
| M1 2015-2023: excess_support_rows | 1182 | 1134 | -48 | m1/v2-frozen vs g2_graph_v3 |
| M1 2015-2023: excess_support_share | 0.0126 | 0.0121 | -0.0005 | m1/v2-frozen vs g2_graph_v3 |
| M1 2019-2023: edge_rows | 59045 | 58994 | -51 | m1/v2-frozen vs g2_graph_v3 |
| M1 2019-2023: support_rows | 61110 | 61011 | -99 | m1/v2-frozen vs g2_graph_v3 |
| M1 2019-2023: inflated_rows | 30 | 6 | -24 | m1/v2-frozen vs g2_graph_v3 |
| M1 2019-2023: excess_support_rows | 60 | 12 | -48 | m1/v2-frozen vs g2_graph_v3 |
| M1 2019-2023: excess_support_share | 0.0010 | 0.0002 | -0.0008 | m1/v2-frozen vs g2_graph_v3 |
| M1 ALL: edge_rows | 175807 | 175705 | -102 | m1/v2-frozen vs g2_graph_v3 |
| M1 ALL: support_rows | 187640 | 187442 | -198 | m1/v2-frozen vs g2_graph_v3 |
| M1 ALL: inflated_rows | 1182 | 1134 | -48 | m1/v2-frozen vs g2_graph_v3 |
| M1 ALL: excess_support_rows | 2364 | 2268 | -96 | m1/v2-frozen vs g2_graph_v3 |
| M1 ALL: excess_support_share | 0.0126 | 0.0121 | -0.0005 | m1/v2-frozen vs g2_graph_v3 |
| identityStatus: CONFLICT_CANDIDATE | 6737 | 6737 | 0 | identity_cases |
| identityStatus: LINKED | 23226 | 23226 | 0 | identity_cases |
| identityStatus: LINKED_WITH_INTERNAL_DISAGREEMENT | 4931 | 4931 | 0 | identity_cases |
| identityStatus: NO_CANDIDATE | 4666 | 4666 | 0 | identity_cases |
| identityStatus: REJECTED_ONLY | 2 | 2 | 0 | identity_cases |
| identityStatus: UNRESOLVED_CANDIDATE | 93 | 93 | 0 | identity_cases |

Demo path Ian T. Foster to Yasaman Ghadar (BFS on stored edges, window 2015-2023): v2 length 2, v3 length 2 via Ian T. Foster > Vitali A. Morozov > Yasaman Ghadar; same in all windows: True.

Provenance audit: 20 of 20 traced in v2 and v3; the v3 sample shares 2 edges with the v2 sample (new edge-ID set, same seeded procedure).

Known small-graph tests: FROM THE LAST RECORDED RUN, NOT RERUN. experiments/eval/raw/g2_graph/gate-spark.log: [142, 0, 0, 0, 0] (succeeded, failed, canceled, ignored, pending), 14 KnownGraphSpec tests. The v3 run changed no Spark code.
