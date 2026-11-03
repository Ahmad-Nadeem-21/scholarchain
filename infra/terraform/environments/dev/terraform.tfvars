# Environment-specific values for dev. No secret, no account ID, no e-mail address.
# Supplied at plan time and kept out of source control (see scripts/plan.sh, a later step):
#   image_tag, budget_alert_emails, allowed_account_id,
#   deploy_trusted_principal_arns, extra_environment (graph windows, policy versions, thresholds).

region    = "us-east-1"
run_scope = "bounded"
owner     = "scholarchain-course"

# Declared scale maxima (docs/agents.md escalation rule 6: raising any of them is a human gate).
neptune_max_ncu  = 4
api_max_tasks    = 2
worker_max_tasks = 2

# Minimums stay 0 until the first image is pushed; the deploy step raises them through a reviewed plan.
api_min_tasks    = 0
worker_min_tasks = 0
