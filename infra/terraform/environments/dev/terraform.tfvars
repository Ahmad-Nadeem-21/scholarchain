# Environment-specific values for dev. No secret, no account ID, no e-mail address.
# Supplied at plan time and kept out of source control (see scripts/plan.sh, a later step):
#   image_tag, budget_alert_emails, allowed_account_id,
#   deploy_trusted_principal_arns, extra_environment (graph windows, policy versions, thresholds).

region    = "us-east-1"
run_scope = "bounded"
owner     = "scholarchain-course"

# Served graph windows (core graph.windows). PROPOSED for the 2015-2023 slice, for the human to confirm: two consecutive
# windows for temporal comparison plus the full span (overlap is allowed; "since 2015" resolves to the window that starts
# in 2015 and must itself be served). The pipeline's Spark job must get the same string (--param GRAPH_WINDOWS).
graph_windows = "2015-2018,2019-2023,2015-2023"

# Declared scale maxima (docs/agents.md escalation rule 6: raising any of them is a human gate).
neptune_max_ncu  = 2.5 # Phase 15 D-01 item 1: dev max 2.5 NCU (min stays 1)
api_max_tasks    = 4   # Phase 15 D-01 item 10 (was 2); the embedder service has its own declared maximum of 4 in the stack
worker_max_tasks = 2

# EMR (Phase 15 D-03 item 11): TWO clusters in one pipeline execution, one after the other.
#   H = emr-7.14.0 (Hadoop 3.4.2): Hadoop MapReduce stages, then the ER wrapper step.
#   S = emr-spark-8.0.0 (Spark 4.0.2, no Hadoop application): SparkAnalytics. The 8.x-only pieces
#   (EMR8-SPECIFIC) apply to cluster S only. Each cluster: 1 primary + 2 core m5.xlarge, at most 5
#   instances / 20 vCPUs at any moment (they never run together).
emr_hadoop_release_label       = "emr-7.14.0"
emr_spark_release_label        = "emr-spark-8.0.0"
emr_hadoop_core_instance_count = 2
emr_spark_core_instance_count  = 2

# Phase 15 D-07 items 8 and 14: the embedding queue redrive count and the embedder's --max-receive-count are
# ONE value (5), and each embedder task is held to 13 Bedrock requests per minute (4 tasks x 13 = 52 of the
# fixed 60 RPM Titan V2 quota). The embedder maximum of 4 tasks is declared in the stack (embedder_max_tasks).
embedding_max_receive_count      = 5
embedder_max_requests_per_minute = 13

# Phase 15 D-08 item 1 (Neptune between sessions): keep_final_snapshot and neptune_snapshot_identifier stay at
# their defaults (false, null) here. The S1 plan passes --set-var keep_final_snapshot=true; the S2 plan passes
# --set-var neptune_snapshot_identifier=<the snapshot S1's teardown kept> (see infra/terraform/README.md).

# Minimums stay 0 until the first image is pushed; the deploy step raises them through a reviewed plan.
api_min_tasks    = 0
worker_min_tasks = 0

# Phase 15 D-03: the embedding-worker service has no entry point of its own (worker_command is null)
# and the embedder service drains the queue, so the worker must never scale out on the backlog.
worker_backlog_scaling_enabled = false
