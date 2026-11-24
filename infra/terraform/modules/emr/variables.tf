variable "name_prefix" {
  description = "scholarchain-<env>-<scope>."
  type        = string
}

variable "environment" {
  description = "Approved environment (dev or staging)."
  type        = string
}

variable "run_scope" {
  description = "Run scope (bounded or full)."
  type        = string
}

variable "region" {
  description = "AWS Region."
  type        = string
}

variable "kms_key_arn" {
  description = "Environment KMS key ARN."
  type        = string
}

variable "raw_bucket_arn" {
  description = "Raw bucket ARN."
  type        = string
}

variable "curated_bucket_arn" {
  description = "Curated bucket ARN."
  type        = string
}

variable "artifact_bucket_arn" {
  description = "Artifact bucket ARN."
  type        = string
}

variable "artifact_bucket_name" {
  description = "Artifact bucket name (bootstrap script, job code, EMR logs)."
  type        = string
}

variable "permissions_boundary_arn" {
  description = "ARN of the environment's stack permissions-boundary policy (bootstrap output permissions_boundary_arn). Set on every role of this module."
  type        = string
}

variable "hadoop_release_label" {
  description = "Release label of cluster H (Hadoop MapReduce stages and the entity-resolution wrapper step), pinned: emr-7.x.y only. emr-7.14.0 ships Hadoop 3.4.2 and Spark 3.5.8 (human's read-only check, Phase 15 D-03). The emr-spark-8.x labels ship NO Hadoop application and are refused here."
  type        = string
  default     = "emr-7.14.0"

  validation {
    condition     = can(regex("^emr-7\\.[0-9]+\\.[0-9]+$", var.hadoop_release_label))
    error_message = "hadoop_release_label must be emr-7.x.y (for example emr-7.14.0): cluster H runs the Hadoop stages, and emr-spark-8.x has no Hadoop application."
  }
}

variable "spark_release_label" {
  description = "EMR8-SPECIFIC. Release label of cluster S (SparkAnalytics only), pinned: emr-spark-8.x.y only. emr-spark-8.0.0 ships Spark 4.0.2 (Scala 2.13), Livy, Jupyter Enterprise Gateway and the CloudWatch agent, and NO Hadoop application (human's read-only check, Phase 15 D-03). Every 8.x-only piece (security configuration without the EMRFS block, Applications=[Spark], the multipart-upload grants, the EMR service endpoint in modules/network) applies to cluster S only."
  type        = string
  default     = "emr-spark-8.0.0"

  validation {
    condition     = can(regex("^emr-spark-8\\.[0-9]+\\.[0-9]+$", var.spark_release_label))
    error_message = "spark_release_label must be emr-spark-8.x.y (for example emr-spark-8.0.0): cluster S runs the Spark 4 job jar."
  }
}

variable "hadoop_java_home" {
  description = "Optional JAVA_HOME for cluster H (for example /usr/lib/jvm/jre-21), applied as the hadoop-env/export classification so the MapReduce JVMs use it. Empty (default) = the EMR 7.14 default Java (17 unless configured otherwise). Set it only if the Hadoop and ER jars target a newer JVM than 17 (build-engineer's Phase 15 D-03 item 11c finding); the path is UNVERIFIED until the canary. The ER step (files/er-step.sh, 15-INC-03 fix) never runs a bare PATH `java`: it resolves one explicit binary in this order, \"$JAVA_HOME/bin/java\" first, then /usr/lib/jvm/jre-17, then the Corretto 17 fallbacks (/usr/lib/jvm/java-17-amazon-corretto.x86_64, .aarch64, and the generic link), accepting a candidate only when `java -version` reports major 17 or newer (the ER assembly is class file 61), and it fails fast with exit 2 before any copy when none qualifies. /usr/lib/jvm/jre-17 is confirmed on the primary node (run dev-c88028a22be4-20261123T052749Z, S1 er-step-log controller: `_=/usr/lib/jvm/jre-17/bin/java`). Whether the hadoop-env JAVA_HOME export set by this variable reaches the command-runner step environment is not verified (the classification configures the Hadoop daemons and MapReduce JVMs; no repository or documentation evidence shows it in the step's JAVA_HOME), so do not rely on it for the ER step."
  type        = string
  default     = ""

  validation {
    condition     = var.hadoop_java_home == "" || can(regex("^/usr/lib/jvm/[A-Za-z0-9._-]{1,64}$", var.hadoop_java_home))
    error_message = "hadoop_java_home must be empty or a path of the form /usr/lib/jvm/<name> (letters, digits, dot, underscore, hyphen)."
  }
}

variable "instance_type" {
  description = "Instance type of the primary and core nodes."
  type        = string
  default     = "m5.xlarge"
}

variable "hadoop_core_instance_count" {
  description = "Initial core node count of cluster H."
  type        = number
  default     = 2

  validation {
    condition     = var.hadoop_core_instance_count >= 1 && var.hadoop_core_instance_count <= 2
    error_message = "hadoop_core_instance_count must be 1 or 2."
  }
}

variable "spark_core_instance_count" {
  description = "Initial core node count of cluster S."
  type        = number
  default     = 2

  validation {
    condition     = var.spark_core_instance_count >= 1 && var.spark_core_instance_count <= 2
    error_message = "spark_core_instance_count must be 1 or 2."
  }
}

variable "max_total_instances" {
  description = "Hard ceiling on all EMR instances of EACH cluster (primary + core; the clusters run one after the other, never together). 5 is the approved ceiling (docs/agents.md escalation rule 6); raising it is a human gate. Default 5: with the 64 vCPU On-Demand Standard quota (phase-13 D-02 item 15) 5 x 4 vCPUs = 20 vCPUs fits. Quota fallback (a 16 vCPU quota): max_total_instances = 4 and max_vcpus = 16."
  type        = number
  default     = 5

  validation {
    condition     = var.max_total_instances >= 2 && var.max_total_instances <= 5
    error_message = "max_total_instances must be between 2 and 5 (a larger value needs a reviewed change to this ceiling and human approval)."
  }
}

variable "max_vcpus" {
  description = "Ceiling on the vCPUs of the whole cluster at its largest: max_total_instances x the vCPUs of instance_type. Default 20 (5 x 4-vCPU m5.xlarge) under the approved 64 vCPU On-Demand Standard quota (phase-13 D-02 item 15). Fallback for a 16 vCPU quota: 16 with max_total_instances 4."
  type        = number
  default     = 20

  validation {
    condition     = var.max_vcpus >= 4 && var.max_vcpus <= 64
    error_message = "max_vcpus must be between 4 and 64 (the approved On-Demand Standard vCPU quota is 64)."
  }
}

variable "idle_timeout_seconds" {
  description = "Auto-termination idle timeout of the cluster (safety net if the state machine fails before it terminates the cluster)."
  type        = number
  default     = 1800

  validation {
    condition     = var.idle_timeout_seconds >= 60 && var.idle_timeout_seconds <= 7200
    error_message = "idle_timeout_seconds must be between 60 and 7200."
  }
}

variable "allow_adjudication_bedrock" {
  description = "Grant the EMR instance profile the adjudication Bedrock statements for the Nova 2 Lite profile (contract 7.4, only if entity-resolution adjudication runs on EMR). Off by default."
  type        = bool
  default     = false
}

variable "adjudication_inference_profile_id" {
  description = "Adjudication inference profile (same as synthesis: Amazon Nova 2 Lite, phase-13 D-02 item 2). Config-only switch-back to Haiku: us.anthropic.claude-haiku-5-5 plus adjudication_foundation_model_id anthropic.claude-haiku-5-5."
  type        = string
  default     = "us.amazon.nova-2-lite-v1:0"
}

variable "adjudication_foundation_model_id" {
  description = "Foundation model behind the profile (Nova 2 Lite: amazon.nova-2-lite-v1:0)."
  type        = string
  default     = "amazon.nova-2-lite-v1:0"
}

variable "adjudication_destination_regions" {
  description = "Destination Regions of the US profile when called from us-east-1 (Nova 2 Lite model card: us-east-1, us-east-2, us-west-2)."
  type        = list(string)
  default     = ["us-east-1", "us-east-2", "us-west-2"]
}
