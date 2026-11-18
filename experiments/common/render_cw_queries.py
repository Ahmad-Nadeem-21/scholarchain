#!/usr/bin/env python3
"""Render CloudWatch get-metric-data query files for the metrics-export plan (experiment-engineer).
Local only: it reads a names file and writes JSON files. It makes NO AWS call. The human runs the
resulting `aws cloudwatch get-metric-data` commands (experiments/common/cw_export_commands.txt) with ops-read.

Usage:
  python experiments/common/render_cw_queries.py --names <names.json> --out <dir> [--period 60] [--groups ecs,sqs,...]

names.json (values come from the stack outputs and `aws ... list-*` calls; nothing is guessed here):
  {"ecs_cluster": "...", "services": {"api": "...", "embedder": "...", "worker": "..."},
   "queues": {"embedding": "<queue name>", "embedding_dlq": "<dlq name>"},
   "alb": "app/<name>/<id>", "target_group": "targetgroup/<name>/<id>",
   "neptune_cluster": "<DBClusterIdentifier>", "dynamodb_tables": ["..."],
   "emr_job_flows": ["j-..."], "state_machine_arn": "arn:aws:states:...", "bedrock_model_ids": ["..."]}
Groups: ecs, ecs_ci (Container Insights; only if enabled), sqs, alb, dynamodb, neptune, emr, states, bedrock.
Every metric/dimension below is UNVERIFIED against the live account (written from the AWS metric
documentation without access): run the LIST commands first and drop or rename what does not exist.
Output: <out>/cwq-<group>.json (a JSON list for --metric-data-queries file://...) and <out>/render-info.json.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path


def qid(*parts: str) -> str:
    s = "_".join(parts).lower()
    s = re.sub(r"[^a-z0-9_]", "_", s)
    return ("m" + s)[:255]


def q(group, label, ns, metric, dims, stat, period):
    return {"Id": qid(group, label, metric, stat), "Label": f"{label}.{metric}.{stat}",
            "MetricStat": {"Metric": {"Namespace": ns, "MetricName": metric,
                                      "Dimensions": [{"Name": k, "Value": v} for k, v in dims.items()]},
                           "Period": period, "Stat": stat},
            "ReturnData": True}


def build(group: str, n: dict, period: int) -> list[dict]:
    out = []
    if group == "ecs":
        for svc_label, svc in n.get("services", {}).items():
            d = {"ClusterName": n["ecs_cluster"], "ServiceName": svc}
            for m in ("CPUUtilization", "MemoryUtilization"):
                for st in ("Average", "Maximum"):
                    out.append(q(group, svc_label, "AWS/ECS", m, d, st, period))
    elif group == "ecs_ci":
        for svc_label, svc in n.get("services", {}).items():
            d = {"ClusterName": n["ecs_cluster"], "ServiceName": svc}
            for m in ("DesiredTaskCount", "RunningTaskCount", "PendingTaskCount"):
                out.append(q(group, svc_label, "ECS/ContainerInsights", m, d, "Average", period))
    elif group == "sqs":
        for ql, qn in n.get("queues", {}).items():
            d = {"QueueName": qn}
            for m in ("ApproximateNumberOfMessagesVisible", "ApproximateNumberOfMessagesNotVisible", "ApproximateAgeOfOldestMessage"):
                out.append(q(group, ql, "AWS/SQS", m, d, "Maximum", period))
            for m in ("NumberOfMessagesSent", "NumberOfMessagesReceived", "NumberOfMessagesDeleted"):
                out.append(q(group, ql, "AWS/SQS", m, d, "Sum", period))
    elif group == "alb":
        d_lb = {"LoadBalancer": n["alb"]}
        d_tg = {"LoadBalancer": n["alb"], "TargetGroup": n["target_group"]}
        out.append(q(group, "alb", "AWS/ApplicationELB", "RequestCount", d_lb, "Sum", period))
        for m in ("HTTPCode_Target_2XX_Count", "HTTPCode_Target_4XX_Count", "HTTPCode_Target_5XX_Count"):
            out.append(q(group, "alb", "AWS/ApplicationELB", m, d_lb, "Sum", period))
        for st in ("p50", "p95", "p99", "Average", "Maximum"):
            out.append(q(group, "alb", "AWS/ApplicationELB", "TargetResponseTime", d_lb, st, period))
        out.append(q(group, "tg", "AWS/ApplicationELB", "HealthyHostCount", d_tg, "Minimum", period))
        out.append(q(group, "tg", "AWS/ApplicationELB", "UnHealthyHostCount", d_tg, "Maximum", period))
    elif group == "dynamodb":
        for tbl in n.get("dynamodb_tables", []):
            d = {"TableName": tbl}
            for m in ("ConsumedReadCapacityUnits", "ConsumedWriteCapacityUnits", "ReadThrottleEvents", "WriteThrottleEvents", "ThrottledRequests", "ConditionalCheckFailedRequests", "SystemErrors", "UserErrors"):
                out.append(q(group, tbl, "AWS/DynamoDB", m, d, "Sum", period))
            # SuccessfulRequestLatency needs an Operation dimension
            for op in ("GetItem", "PutItem", "Query", "UpdateItem"):
                out.append(q(group, f"{tbl}_{op}", "AWS/DynamoDB", "SuccessfulRequestLatency", {"TableName": tbl, "Operation": op}, "Average", period))
    elif group == "neptune":
        d = {"DBClusterIdentifier": n["neptune_cluster"]}
        for m in ("CPUUtilization", "ServerlessDatabaseCapacity", "NCUUtilization", "MainRequestQueuePendingRequests", "OpenCypherRequestsPerSec"):
            for st in ("Average", "Maximum"):
                out.append(q(group, "neptune", "AWS/Neptune", m, d, st, period))
    elif group == "emr":
        for jf in n.get("emr_job_flows", []):
            d = {"JobFlowId": jf}
            for m in ("TotalUnitsRequested", "TotalNodesRequested", "TotalNodesRunning", "ContainerPending", "ContainerAllocated", "AppsRunning", "YARNMemoryAvailablePercentage", "CoreNodesRunning", "CoreNodesPending", "IsIdle"):
                out.append(q(group, jf, "AWS/ElasticMapReduce", m, d, "Average", period))
    elif group == "states":
        d = {"StateMachineArn": n["state_machine_arn"]}
        for m in ("ExecutionsStarted", "ExecutionsSucceeded", "ExecutionsFailed", "ExecutionsTimedOut", "ExecutionsAborted"):
            out.append(q(group, "sfn", "AWS/States", m, d, "Sum", period))
        out.append(q(group, "sfn", "AWS/States", "ExecutionTime", d, "Maximum", period))
    elif group == "bedrock":
        for mid in n.get("bedrock_model_ids", []):
            d = {"ModelId": mid}
            for m in ("Invocations", "InvocationThrottles", "InvocationClientErrors", "InvocationServerErrors", "InputTokenCount", "OutputTokenCount"):
                out.append(q(group, mid, "AWS/Bedrock", m, d, "Sum", period))
            for st in ("Average", "p95"):
                out.append(q(group, mid, "AWS/Bedrock", "InvocationLatency", d, st, period))
    else:
        raise SystemExit(f"unknown group {group}")
    return out


GROUPS = ["ecs", "ecs_ci", "sqs", "alb", "dynamodb", "neptune", "emr", "states", "bedrock"]


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--names", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--period", type=int, default=60)
    ap.add_argument("--groups", default=",".join(GROUPS))
    a = ap.parse_args(argv)
    if a.period % 60 != 0 or a.period < 60:
        print("error: --period must be a multiple of 60 seconds", file=sys.stderr)
        return 2
    n = json.loads(a.names.read_text(encoding="utf-8"))
    a.out.mkdir(parents=True, exist_ok=True)
    info = {"period_s": a.period, "files": {}, "skipped": {}}
    for g in a.groups.split(","):
        g = g.strip()
        try:
            qs = build(g, n, a.period)
        except KeyError as e:
            info["skipped"][g] = f"names.json lacks {e}"
            continue
        if not qs:
            info["skipped"][g] = "no resources named for this group"
            continue
        if len(qs) > 500:
            info["skipped"][g] = "more than 500 queries (get-metric-data limit): split the names"
            continue
        p = a.out / f"cwq-{g}.json"
        p.write_text(json.dumps(qs, indent=1) + "\n", encoding="utf-8")
        info["files"][g] = {"file": p.name, "queries": len(qs)}
    (a.out / "render-info.json").write_text(json.dumps(info, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(info))
    return 0


if __name__ == "__main__":
    sys.exit(main())
