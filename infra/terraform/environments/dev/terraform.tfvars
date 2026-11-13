# Environment-specific values for dev. No secret, no account ID, no e-mail address.
# Supplied at plan time and kept out of source control (see scripts/plan.sh, a later step):
#   image_tag, budget_alert_emails, allowed_account_id,
#   deploy_trusted_principal_arns, extra_environment (graph windows, policy versions, thresholds).

region    = "us-east-1"
run_scope = "bounded"
owner     = "scholarchain-course"

# Declared scale maxima (docs/agents.md escalation rule 6: raising any of them is a human gate).
neptune_max_ncu  = 2.5 # Phase 15 D-01 item 1: dev max 2.5 NCU (min stays 1)
api_max_tasks    = 2
worker_max_tasks = 2

# EMR (Phase 15 D-01 items 5 and 6): ONE release-label variable. emr-spark-8.0.0 = Spark 4.0.2 /
# Scala 2.13 (EMR8-SPECIFIC pieces switch on with it); the human's label check is pending. Fallback:
# emr_release_label = "emr-7.10.0" switches every 8.x piece off (but 7.10 cannot run the Spark 4 jar).
emr_release_label       = "emr-spark-8.0.0"
emr_core_instance_count = 2

# Minimums stay 0 until the first image is pushed; the deploy step raises them through a reviewed plan.
api_min_tasks    = 0
worker_min_tasks = 0
