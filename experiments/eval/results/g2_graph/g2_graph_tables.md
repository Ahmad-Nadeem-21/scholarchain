# Group 2: graph correctness, Spark v2 run run:v1:640666acad851b6bff49e24cb06fa7b7 (COMPLETE)

## Referential integrity

| check | rows | violations | rate |
|---|---|---|---|
| coauthor.researcherA -> researchers | 175807 | 0 | 0.0000 |
| coauthor.researcherB -> researchers | 175807 | 0 | 0.0000 |
| authorship_records.researcherId -> researchers | 123316 | 0 | 0.0000 |
| authorship_records.workId -> source_works.workId | 123316 | 0 | 0.0000 |
| authorship_records.workId -> works.canonicalWorkId (INFORMATIONAL: authorship workId is a SOURCE work id, non-canonical ids expected) | 123316 | 80670 | 0.6542 |
| authorship_records.mentionId -> author_mentions | 123316 | 0 | 0.0000 |
| authored.fromId -> researchers | 50815 | 0 | 0.0000 |
| authored.toId -> works.canonicalWorkId | 50815 | 0 | 0.0000 |
| resolves_to.fromId -> author_mentions | 123316 | 0 | 0.0000 |
| resolves_to.toId -> researchers | 123316 | 0 | 0.0000 |
| coauthor_support.edgeId -> coauthor.edgeId | 187640 | 0 | 0.0000 |
| coauthor_support.workId -> works.canonicalWorkId | 187640 | 0 | 0.0000 |
| source_works.canonicalWorkId -> works | 29354 | 0 | 0.0000 |


## Duplicates (ID-level checks only; no cross-source work-duplicate check yet)

| check | value |
|---|---|
| coauthor rows | 175807 |
| coauthor rows violating canonical order (researcherA >= researcherB) | 0 |
| coauthor duplicate edgeId rows | 0 |
| coauthor duplicate (researcherA, researcherB, windowKey) rows | 0 |
| coauthor self-loops (A == B) | 0 |
| coauthor_support duplicate (edgeId, workId) rows | 0 |
| authored duplicate (fromId, toId) rows | 0 |
| authored duplicate edgeId rows | 0 |
| resolves_to duplicate fromId rows | 0 |
| researchers duplicate researcherId | 0 |
| works duplicate canonicalWorkId | 0 |
| author_mentions duplicate mentionId | 0 |
| coauthor rows duplicated on edgeId or on (researcherA, researcherB, windowKey), each row once | 0 |
| duplicate_rate_edge_rows | 0.0000 |


## Orphans

| check | count |
|---|---|
| researchers without any authorship record | 0 |
| researchers without any resolves_to edge | 0 |
| researchers without any AUTHORED edge | 0 |
| researchers in no coauthor edge (any window) | 7999 |
| works without any AUTHORED edge | 0 |
| author mentions without a resolves_to edge | 0 |
| coauthor edge rows without any support row | 0 |
| coauthor_support rows whose edge is missing | 0 |

Rates: researchers without authorship 0.0000; researchers in no coauthor edge 0.2017; works without AUTHORED 0.0000; mentions without resolves_to 0.0000; edge rows without support 0.0000


## Coauthor-edge support

| metric | value |
|---|---|
| edge_rows | 175807 |
| edges_with_ge1_verified_support | 175807 |
| support_rate | 1.0000 |
| edges_all_support_rows_verified | 175807 |
| fully_verified_rate | 1.0000 |
| edges_jointPublicationCount_equals_support_rows | 175807 |
| count_match_rate | 1.0000 |
| support_rows | 187640 |
| support_rows_verified | 187640 |


## Provenance audit (seed 16, 20 edges): traced 20/20, all supporting works carry a DBLP key: 19/20

| edgeId | window | A | B | joint | works | DBLP keys | traced |
|---|---|---|---|---|---|---|---|
| cae:v1:89d0adfc2d8340a9d3544490a7c971e7 | 2015-2023 | Sandro Amofa | Kwame Omono Asamoah | 1 | 1 | journals/iotj/AsamoahXAOLXGDG20 | True |
| cae:v1:b31719e859489403de4b8cdf6f218f3c | 2015-2023 | Ying Wang 0001 | Yongbin Zhou | 1 | 1 | conf/asplos/ZhangOLWZWZOSWX23 | True |
| cae:v1:b78a53d3fc5d198b7b82dc2e73708ab6 | 2019-2023 | Marc-Andre Vef | Jesus Carretero | 1 | 1 | conf/europar/CarreteroBBVBTJM23 | True |
| cae:v1:6ca1c292359d7a6b9be5c9940d131187 | 2015-2023 | Anne-Cécile Orgerie | Martin Quinson | 1 | 1 | conf/cluster/HeinrichCDLCHOQ17 | True |
| cae:v1:9f38b8eb593270f91aa79c6780a350e9 | 2015-2023 | Konstantina Papagiannaki | Giorgos Dimopoulos | 1 | 1 | conf/conext/DimopoulosLBPS15 | True |
| cae:v1:563bca83072480f63a650918fff3752e | 2019-2023 | Yuqing Zhang | Dongdong Huo | 1 | 1 | journals/iotj/ZhouCHCZGLJZZSW21 | True |
| cae:v1:aa4b32845acddb74c0c0d5659627e3d7 | 2019-2023 | Kaixuan Kang | Ding Ding | 1 | 1 | journals/tpds/ZengDKXY22 | True |
| cae:v1:025226ed2ba6c947a170a83cf571b754 | 2019-2023 | Xiqi Gao | Fan Lai | 1 | 1 | conf/wcnc/LaiWHGZ20 | True |
| cae:v1:9c75c988f98e6db7df7a35bb00300191 | 2015-2023 | Kevin Houck | Andrea C. Arpaci-Dusseau | 1 | 1 | conf/usenix/OakesYZHHAA18 | True |
| cae:v1:fb057bfe06b6b315f323ce18b878ff10 | 2015-2023 | Yuhang Chen | Ruomeng Ding | 1 | 1 | journals/pvldb/ChenZMLDLHRLZ23 | True |
| cae:v1:62873ebe85e8af0109bde17658da7f61 | 2015-2023 | Xun Jian | Jianchun Song | 1 | 1 | conf/icde/WangWZ0JCS20 | True |
| cae:v1:5a76f8e9d41fff8062067d10a38a52f2 | 2019-2023 | Satyajit Padhy | Jerry Chou | 1 | 1 | conf/hpdc/PadhyC20 | True |
| cae:v1:f232f58c619a78ec9cbf0012980a6d65 | 2015-2023 | Ho-Yin Chan | Wen Jung Li | 1 | 1 | journals/iotj/ChenLTCLCL22 | True |
| cae:v1:54953425ff745ee5f9b5a126d1e2298c | 2019-2023 | Soshant Bali | Mikel Jimenez Fernandez | 1 | 1 | conf/sigcomm/AhujaDPSGSYNRSZ22 | True |
| cae:v1:03ee9e3cd1558cd6a4caca5dd0c8a7bb | 2015-2023 | Meihui Zhang | Gang Chen 0001 | 1 | 1 | conf/sigmod/RuanDLZCLO21 | True |
| cae:v1:711278cade4a258baf6b3cfc98942795 | 2015-2023 | Longning Qi | Yuan Zhuang | 1 | 1 | journals/iotj/ZhuangYQLCE18 | True |
| cae:v1:72fcd577333a70c7d9e549735d40fcaa | 2015-2023 | Daniel Ruiz | Dirk Brommel | 3 | 3 | conf/sc/RajovicRMRVGBNS16 | True |
| cae:v1:7f845510fc5e02d056649c0d09d7db27 | 2019-2023 | Shanbin Ke | Jilong Xue | 1 | 1 | conf/osdi/ZhuWDKLZXMXC0YZ22 | True |
| cae:v1:fe91ed49d6ca8b22ab2fa37e234c9767 | 2019-2023 | Xibin Zhao | Yu Jiang | 1 | 1 | conf/globecom/JiaJZWZ21 | True |
| cae:v1:35c02ed541f1f3062c5289a5da692a4f | 2015-2023 | Reza Adalat | Rafael Ferreira da Silva | 1 | 1 | journals/fgcs/GlatardRCABDSKK17 | True |


## Known small-graph tests (recorded sbt log)

Totals: {'tests_run': [142], 'suites_completed': [19, 0], 'tests': [142, 0, 0, 0, 0]}

| category | tests |
|---|---|
| components | 2 |
| community (label propagation) | 3 |
| bridge / participation | 2 |
| k-core (coreness) | 4 |
| paths (bidirectional BFS, sampled lengths) | 3 |
