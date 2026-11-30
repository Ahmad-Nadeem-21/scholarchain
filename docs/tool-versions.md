# Tool-version record

Author: documentation-engineer. DRAFT for human review. Versions below were read on 2026-11-20 on the author's Windows 11 workstation with read-only version commands (shown verbatim) or from the pinned sources named in the "Source" column. A value that could not be read is `TODO(verify)`. This is deliverable D02's "tool-version record" (`docs/course-spec.md:816`); it states what is needed to replay the workflow.

## 1. Agent workflow tools

| Tool | Version | Source |
|---|---|---|
| Claude Code client | `2.1.285 (Claude Code)` | `claude --version`, exit 0 |
| Claude Code version to document for graders | Claude Code client 2.1.285 at Phase 17. The client versions of earlier phases were not recorded (disclosed; the repository does not hold them). | human statement, 2026-11-30 |
| Orchestrator model for the Phase 15/16 documentation session | The work order names Claude Opus 5.5 (`claude-opus-5-5`) for the orchestrating session. The documentation subagent that drafted this file reported its own runtime model as `claude-sonnet-5-5` (Sonnet 5.5). The model used for each past session was not recorded in the repository (disclosed); no model is asserted here beyond what is stated in this row. | work order; the subagent's own environment |
| Subagent models (configured) | `model: opus` for `factory-engineer`, `code-reviewer` and `incident-responder`; `model: sonnet` for the other 15 agents. These are aliases in each agent file's frontmatter. The exact model ID that each alias resolved to at each past run was not recorded (disclosed). The frontmatter of all 18 agent files was re-read on 2026-11-30 and agrees with the human's statement. | `.claude/agents/*.md` frontmatter |
| Runtime models (Bedrock) | model IDs and versions come from configuration (`SCHOLARCHAIN_SYNTHESIS_MODEL_ID`, `SCHOLARCHAIN_EMBEDDING_MODEL_ID`, `SCHOLARCHAIN_EMBEDDING_MODEL_VERSION`, `SCHOLARCHAIN_EMBEDDING_DIMENSION`; reference defaults are null) and are never hardcoded. The planner and synthesis model referred to in the documents is Nova 2 Lite, and the embedding model is Titan Text Embeddings V2 ([service limits](service-limits.md)). The exact IDs used in a run are recorded in each answer's `provenance` and the explain record. Values for the final run: `TODO(results)`. | `reference-v1.yaml:80-84`; `docs/service-limits.md` |
| Hooks and permissions | `.claude/settings.json` and `.claude/hooks/*.sh`; validated by `bash .claude/hooks/validate-agent-files.sh` (exit 0, 4 warnings; the validator prints `settings.json keeps all 49 floor deny rules`, its own count of required rules, from `.claude/hooks/validate-agent-files.sh:440`) | replayed 2026-11-20 |
| MCP servers | `github`: Docker image `ghcr.io/github/github-mcp-server`, **unpinned**. `aws-api`: `uvx awslabs.aws-api-mcp-server`, **unpinned**. `terraform`: Docker image `hashicorp/terraform-mcp-server`, **unpinned**. `aws-docs`: `uvx awslabs.aws-documentation-mcp-server`, **unpinned**. `context7`: `npx @upstash/context7-mcp@4.4.4` (pinned). `metals`: `metals-mcp` (version `TODO(verify)`). Pinning is a human action (`docs/agents.md`, decision 6). | `.mcp.json`; `validate-agent-files.sh` warnings |

## 2. Local toolchain

| Tool | Version | Source |
|---|---|---|
| JDK | `openjdk version "17.0.20.1" 2026-08-18`, Eclipse Temurin build 17.0.20.1+1, 64-Bit Server VM | `java -version`, exit 0 |
| JDK required by the build | 17 (`javaRelease`) | `project/Versions.scala:21` |
| sbt (project pin) | 1.10.11 | `project/build.properties`; `Versions.sbtRelease` |
| sbt launcher script | 2.0.9 | `sbt --script-version`, exit 0 |
| Scala | 3.3.6 | `Versions.scala3`; `build.sbt:35` |
| scalafmt | 3.9.4 (config `.scalafmt.conf`, Scala 3 dialect) | `Versions.scalafmt` |
| sbt plugins | sbt-scalafmt 2.5.4, sbt-assembly 2.3.1, built-in dependency-tree plugin | `Versions.scala`, `project/plugins.sbt` |
| Terraform | `Terraform v1.15.8 on windows_386` (as printed by the command) | `terraform version`, exit 0 |
| Terraform required range | `>= 1.10.0, < 2.0.0` | `versions.tf` files |
| Terraform AWS provider | `hashicorp/aws` 6.71.0 | `infra/terraform/modules/pipeline/main.tf` (`required_providers`); other modules: `TODO(verify)` |
| AWS CLI | `aws-cli/2.39.3 Python/3.14.8 Windows/11 exe/AMD64` | `aws --version`, exit 0 |
| AWS CLI required by the scripts | v2.17 or newer (`put-object --if-none-match`) | `scripts/run-bounded-pipeline.sh --help` |
| Git | `git version 2.45.1.windows.1` | `git --version`, exit 0 |
| Git Bash (bash) | `TODO(verify)`: `bash --version` is refused by the command guard in this environment (it classes the command as a shell reading from stdin). The scripts need bash 4.4 or newer. | `scripts/check.sh --help` |
| shellcheck | 0.9.0 | `shellcheck --version`, exit 0 |
| Docker | `Docker version 29.9.3, build 5457199` | `docker --version`, exit 0 |
| Python | 3.13.5 (the dataset validator and `check.sh` need Python 3.8+ with PyYAML; PyYAML version `TODO(verify)`) | `python --version`, exit 0 |
| Session Manager plugin | `TODO(verify)` | `scripts/smoke-test.sh --help` |
| Node.js and `npx` (context7 MCP), `uvx` (AWS MCP servers) | `TODO(verify)` | `.mcp.json` |
| Checkov, tflint (security scans named in the Terraform README) | `TODO(verify)` | `infra/terraform/README.md` |

## 3. Pinned libraries and runtime images

From `project/Versions.scala` (the single version ledger; owner dependency-updater):

| Entry | Version |
|---|---|
| uPickle | 4.1.0 |
| ScalaTest | 3.2.19 |
| SLF4J / Logback | 2.0.17 / 1.5.18 |
| Hadoop (Provided) | 3.4.1 |
| Spark (Provided) | 4.0.0 |
| AWS SDK for Java v2 | 2.55.8 |
| Apache Parquet | 1.15.2 |
| snappy-java override | 1.1.10.12 |
| aircompressor override | 2.0.3 |
| Container base image | `eclipse-temurin:17.0.16_8-jre-noble` |

EMR release labels (defaults in `infra/terraform/modules/stack/variables.tf:101-115`): cluster H `emr-7.14.0` (the variable's description says it ships Hadoop 3.4.2 and Spark 3.5.8) and cluster S `emr-spark-8.0.0` (description: Spark 4.0.2, no Hadoop application). The build compiles against Hadoop 3.4.1 and Spark 4.0.0 as `Provided`. `TODO(verify)`: that the small patch-level difference between the compile-time pins and the EMR images is intended and was exercised on a real run (`TODO(results)`).

## 4. Replay commands for this record

```
claude --version
java -version
sbt --script-version
terraform version
aws --version
git --version
docker --version
python --version
shellcheck --version
bash .claude/hooks/validate-agent-files.sh
```

All were run on 2026-11-20 and exited 0, except `bash --version`, which the guard refused (see the Git Bash row above). `sbt check` is the definition of done; its outcome for this draft is in the [README replay record](../README.md#replay-record-for-this-readme).
