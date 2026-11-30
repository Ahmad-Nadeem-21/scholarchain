# Group 2: graph correctness, Spark v3 (er-policy-v3) run run:v1:e4dbc0e76bf8faffed2a4588476375e5 (COMPLETE)

## Referential integrity

| check | rows | violations | rate |
|---|---|---|---|
| coauthor.researcherA -> researchers | 175705 | 0 | 0.0000 |
| coauthor.researcherB -> researchers | 175705 | 0 | 0.0000 |
| authorship_records.researcherId -> researchers | 123316 | 0 | 0.0000 |
| authorship_records.workId -> source_works.workId | 123316 | 0 | 0.0000 |
| authorship_records.workId -> works.canonicalWorkId (INFORMATIONAL: authorship workId is a SOURCE work id, non-canonical ids expected) | 123316 | 80715 | 0.6545 |
| authorship_records.mentionId -> author_mentions | 123316 | 0 | 0.0000 |
| authored.fromId -> researchers | 50789 | 0 | 0.0000 |
| authored.toId -> works.canonicalWorkId | 50789 | 0 | 0.0000 |
| resolves_to.fromId -> author_mentions | 123316 | 0 | 0.0000 |
| resolves_to.toId -> researchers | 123316 | 0 | 0.0000 |
| coauthor_support.edgeId -> coauthor.edgeId | 187442 | 0 | 0.0000 |
| coauthor_support.workId -> works.canonicalWorkId | 187442 | 0 | 0.0000 |
| source_works.canonicalWorkId -> works | 29354 | 0 | 0.0000 |


## Duplicates (ID-level checks only; no cross-source work-duplicate check yet)

| check | value |
|---|---|
| coauthor rows | 175705 |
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
| researchers in no coauthor edge (any window) | 8018 |
| works without any AUTHORED edge | 0 |
| author mentions without a resolves_to edge | 0 |
| coauthor edge rows without any support row | 0 |
| coauthor_support rows whose edge is missing | 0 |

Rates: researchers without authorship 0.0000; researchers in no coauthor edge 0.2022; works without AUTHORED 0.0000; mentions without resolves_to 0.0000; edge rows without support 0.0000


## Coauthor-edge support

| metric | value |
|---|---|
| edge_rows | 175705 |
| edges_with_ge1_verified_support | 175705 |
| support_rate | 1.0000 |
| edges_all_support_rows_verified | 175705 |
| fully_verified_rate | 1.0000 |
| edges_jointPublicationCount_equals_support_rows | 175705 |
| count_match_rate | 1.0000 |
| support_rows | 187442 |
| support_rows_verified | 187442 |


## Provenance audit (seed 16, 20 edges): traced 20/20, all supporting works carry a DBLP key: 20/20

| edgeId | window | A | B | joint | works | DBLP keys | traced |
|---|---|---|---|---|---|---|---|
| cae:v1:89e59f978e78418697e4114becc2bfc2 | 2015-2023 | Yao Liu | Min Chen | 1 | 1 | journals/pvldb/AgiwalLMRSZZCCD21 | True |
| cae:v1:b333da603c1c25ab3258b2cd8bb09df8 | 2019-2023 | Meng-Lin Ku | Fenghua Huang | 1 | 1 | journals/iotj/YuKWHJ23 | True |
| cae:v1:b7a4b95a7c193db8dc75a933ac913f95 | 2015-2023 | Jikun Kang | Ju Wang 0003 | 1 | 1 | conf/icc/KangWWHLD23 | True |
| cae:v1:6cb1e95b520d152ba64bb5458300f0ef | 2019-2023 | Luoyi Fu | Feilong Tang | 1 | 1 | journals/tkde/FengFJZWTC22 | True |
| cae:v1:9f4cf53914b03fa8c4a948da4f518f21 | 2015-2018 | Kee Chaing Chua | Aissan Dalvandi | 1 | 1 | journals/cn/DalvandiGC15 | True |
| cae:v1:5647fed34f254a413e63663f1fd8773b | 2019-2023 | Yiqun Liu 0001 | Min Zhang 0006 | 1 | 1 | journals/tkde/LiMCZLMY23 | True |
| cae:v1:aa679b5c6cc231c73c581e2e2ef1d873 | 2015-2023 | Kaifeng Han | Kaibin Huang | 1 | 1 | conf/globecom/HanHCW17 | True |
| cae:v1:025226ed2ba6c947a170a83cf571b754 | 2019-2023 | Xiqi Gao | Fan Lai | 1 | 1 | conf/wcnc/LaiWHGZ20 | True |
| cae:v1:9c8c93e459beee49ab2c5058a28c589e | 2015-2018 | Xuebin Chi | Dongsheng Xu | 1 | 1 | conf/sc/ZhangZWJDCXCLL16 | True |
| cae:v1:fb2907a750e39e84dab48a58bdc447d9 | 2015-2018 | Tyler Wible | Jeffrey Ditty | 1 | 1 | journals/tcc/LloydPDAWDR17 | True |
| cae:v1:6295de4168c4c678d59605ef4d3bc597 | 2015-2023 | George S. Theodoropoulos | Rosario Catelli | 1 | 1 | conf/bigdataconf/DoulkeridisSKMKTTKKBJDSZGHTCOKT23 | True |
| cae:v1:5a83d14e7e875362aa02c77b2774cc8a | 2015-2018 | Otto Wust | Ruben Tous | 1 | 1 | conf/bigdataconf/TousWGPETMA16 | True |
| cae:v1:f2577fcc504bfd25728724f37c558c0e | 2019-2023 | Wei Bai | Kai Chen | 2 | 2 | journals/tcc/HuBCTZW21; journals/ton/ZengBCCHZC22 | True |
| cae:v1:54a45249017da3bd5fb6dab19a823587 | 2015-2023 | Chunyi Peng 0001 | George Varghese | 1 | 1 | conf/mobicom/YuanLLLPV18 | True |
| cae:v1:03ee9e3cd1558cd6a4caca5dd0c8a7bb | 2015-2023 | Meihui Zhang | Gang Chen 0001 | 1 | 1 | conf/sigmod/RuanDLZCLO21 | True |
| cae:v1:7124267d5a742616743c2c06f071320c | 2019-2023 | Abdelhamid Alleg | Raouf Boutaba | 1 | 1 | journals/jsac/AllegAMB20 | True |
| cae:v1:730d6ce7fb03151a2ece0249457cae5f | 2015-2023 | Yumeng Li | Sinan Wang | 1 | 1 | conf/icde/LuoLGTWLZLLP23 | True |
| cae:v1:7f92568ae1991b3a9397be05fe1846da | 2015-2023 | Saad Mneimneh | Prithwish Basu | 1 | 1 | conf/infocom/AssarpourFLNBBM15 | True |
| cae:v1:feb633e366922bb65372fa6e424e6b2d | 2015-2023 | Yanyan Shen | Caleb Chen Cao | 1 | 1 | conf/cikm/ChenLSQLC22 | True |
| cae:v1:35c75b400ddd3c72c00d46b4c388bb7c | 2015-2023 | Xiaojie Fang | Ning Zhang | 1 | 1 | journals/twc/FangZZCSS17 | True |


## Known small-graph tests (recorded sbt log)

Totals: {'tests_run': [142], 'suites_completed': [19, 0], 'tests': [142, 0, 0, 0, 0]}

| category | tests |
|---|---|
| components | 2 |
| community (label propagation) | 3 |
| bridge / participation | 2 |
| k-core (coreness) | 4 |
| paths (bidirectional BFS, sampled lengths) | 3 |
