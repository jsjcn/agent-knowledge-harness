"""Exercise natural-language planning with the real Growth corpus at the current snapshot."""

import argparse
from contextlib import closing
import http.client
import json
import re
import subprocess
import time
from datetime import datetime
from pathlib import Path
from uuid import UUID, uuid4

from import_knowledge_corpus import ROOT, clients, expect, upload, version_path, wait_for_index


def ask(api, question, **options):
    response = api.request("POST", "/agent/ask", {"question": question, **options})
    return response, api.get(response["eventsUrl"].removeprefix("/api"))


def source_links(answer):
    evidence_ids = {entry["evidenceId"] for entry in answer["citations"]}
    return all(claim["text"] in answer["answer"] and claim["evidenceIds"]
               and set(claim["evidenceIds"]) <= evidence_ids for claim in answer["claims"])


def run():
    accounts = clients(timeout=150)
    owner, analyst, reviewer = (accounts[user] for user in ("demo-owner", "demo-analyst", "demo-other"))
    results = []

    def check(name, api, query, **options):
        result, events = ask(api, query, **options)
        results.append({"case": name, "question": query, "answer": result, "events": events})
        print(name, result["status"], result["projectKey"], result.get("projectKeys"), flush=True)
        expect(source_links(result), f"{name}: presented claims have traceable evidence")
        return result, events

    named, _ = check("project-in-text", owner, "添加链接这个项目，每项任务会给多少条链接建议？")
    expect(named["projectKey"] == "A" and named["status"] == "ANSWERED"
           and re.search(r"2\s*(?:到|至|[-–—])\s*10", named["answer"]), "select project from natural language")
    task = owner.get(f"/agent/tasks/{named['taskId']}")
    expect(task["projectKey"] == "A" and task["answer"] is not None, "inferred scope is committed")

    ambiguous, events = check("unknown-scope", owner, "每项任务通常会给几条建议？")
    expect(ambiguous["status"] == "WAITING_CLARIFICATION" and all(event["node"] != "retrieve" for event in events),
           "ambiguous project waits before retrieval")

    comparison, events = check("two-projects", owner, "对比添加链接和添加图片两个项目，每项任务各会给出多少条建议？")
    expect(set(comparison["projectKeys"]) == {"A", "B"}, "authorized comparison retains both scopes")
    expect({item["projectKey"] for item in comparison["citations"]} >= {"A", "B"}
           and len([event for event in events if event["node"] == "comparison_branch"]) == 2,
           "each authorized project is retrieved independently")
    expect(owner.get(f"/agent/tasks/{comparison['taskId']}")["answer"]["projectKeys"] == comparison["projectKeys"],
           "comparison survives read-back")
    shared, _ = check("shared-report-comparison", owner,
                      "2023 年 10 月同一周，章节添加图片和添加链接各扩展到另外多少个维基百科站点？", projectKey="GLOBAL")
    expect(shared["status"] == "ANSWERED" and set(shared["projectKeys"]) == {"A", "B"}
           and all(cite["projectKey"] is None for cite in shared["citations"])
           and all(re.search(rf"{value}\s*个", shared["answer"]) for value in (10, 13)),
           "explicit shared range covers both dimensions from shared evidence only")
    restricted, _ = check("one-project-reader", analyst, "对比添加链接和添加图片，每项各给多少条建议？")
    expect("B" not in restricted["projectKeys"] and all(cite["projectKey"] != "B" for cite in restricted["citations"]),
           "unavailable project never enters a comparison result")

    timestamp = "2022-01-28T08:21:06Z"
    disputed, events = check("natural-rule-and-time", reviewer,
                              f"{timestamp} 时，在 T300336 报告的添加图片桌面网页实验中，该账号点击任务应显示移动端限制弹窗吗？")
    expect(disputed["projectKey"] == "B" and disputed["status"] == "WAITING_CONFIRMATION"
           and datetime.fromisoformat(disputed["asOf"]) == datetime.fromisoformat(timestamp)
           and any(event["node"] == "retrieve" and event["outcome"] == "RULE_FOUND" for event in events),
           "project, exact effective time, and rule key inferred from text")
    path = f"/agent/tasks/{disputed['taskId']}"
    review = owner.get(path, review="true")
    expect(review["followUp"]["projectKey"] == "B", "confirmation assigned to the inferred project")
    resumed = owner.request("POST", path + "/decision", {
        "expectedVersion": disputed["stateVersion"], "decision": "REJECT", "reason": "测试回放保留已登记口径",
    }, headers={"Idempotency-Key": uuid4().hex})
    expect(resumed["taskId"] == disputed["taskId"] and resumed["answer"]["status"] == "ANSWERED"
           and resumed["answer"]["ruleFact"]["amount"] == 0 and source_links(resumed["answer"]),
           "formal rule returned from the same task after reviewer decision")
    results.append({"case": "resume-natural-rule", "answer": resumed["answer"]})

    history, _ = check("event-date", reviewer, "截至 2021 年 11 月 29 日，添加图片项目上线覆盖了哪些账号？")
    expect(history["status"] == "ANSWERED" and re.search(r"40\s*[%％]", history["answer"])
           and datetime.fromisoformat(history["asOf"]).year > 2021, "event date is distinct from knowledge effective time")
    return results


def verify_recovery():
    container = "knowledge-harness-architecture-qa"
    database = "knowledge_harness_architecture_qa"
    api = clients(timeout=120)["demo-owner"]
    expect(api.port == 18087, "recovery only runs on localhost:18087")
    command = lambda *args: subprocess.check_output(args, text=True, encoding="utf-8").strip()
    expect(command("docker", "exec", container, "printenv", "DATABASE_URL") ==
           f"jdbc:postgresql://postgres:5432/{database}", "fault injection targets an isolated app")

    def sql(statement):
        return subprocess.run(
            ["docker", "compose", "exec", "-T", "postgres", "sh", "-ec",
             f'psql -Atq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d {database}'],
            input=statement, text=True, encoding="utf-8", check=True, capture_output=True,
        ).stdout.strip()

    question = "比较添加链接和添加图片两个项目。新人每项任务可复核多少候选建议，接受前各自还需做什么？"
    with closing(http.client.HTTPConnection("127.0.0.1", api.port, timeout=20)) as connection:
        connection.request("POST", "/api/agent/ask/stream", json.dumps({"question": question}).encode("utf-8"),
                           {"Authorization": api.authorization, "Content-Type": "application/json",
                            "Accept": "text/event-stream"})
        response = connection.getresponse()
        expect(response.status == 200, "SSE task creation")
        line = response.readline().decode("utf-8").strip()
        expect(line == "event:task", "first SSE event is the committed task ID")
        task_id = UUID(json.loads(response.readline().decode("utf-8").split("data:", 1)[1])["taskId"])
        command("docker", "kill", container)
    try:
        # Leave the process interruption genuine and advance only the test lease to avoid a two-minute wait.
        changed = sql(f"UPDATE agent_task SET run_lease_until=now()-interval '1 second' "
                      f"WHERE id='{task_id}' AND status='RUNNING' AND run_attempts=1 RETURNING id;")
        expect(changed == str(task_id), "the process was interrupted while the task was running")
    finally:
        command("docker", "start", container)
    path = f"/agent/tasks/{task_id}"
    until = time.monotonic() + 100
    task = None
    while time.monotonic() < until:
        try:
            task = api.get(path)
            if task["status"] != "RUNNING":
                break
        except (OSError, RuntimeError):
            pass
        time.sleep(0.6)
    expect(task and task["answer"] is not None and task["taskId"] == str(task_id), "same task survives process loss")
    events = api.get(path + "/events")
    expect(sum(event["node"] == "execution_recovered" for event in events) == 1
           and sum(event["node"] in ("complete", "checkpoint") for event in events) == 1,
           "one lease takeover and one terminal write")
    print("PASS actual container interruption and automatic same-task recovery", flush=True)
    return {"case": "process-crash-recovery", "answer": task["answer"], "events": events}


def verify_semantic_regression():
    api = clients(timeout=120)["demo-owner"]
    expect(api.port == 18087, "publication checks require the isolated instance on port 18087")
    suffix = uuid4().hex[:8]
    project = f"qa-claim-{suffix}"
    api.request("POST", "/projects", {"projectKey": project, "displayName": "Deployment 历史记录"},
                status=201)
    corpus = json.loads((ROOT / "data/portability-platform-gitops.json").read_text(encoding="utf-8"))
    source = next(row for row in corpus["documents"] if row["id"] == "kubernetes-revision-history")
    doc = {**source, "space": project, "id": f"deployment-retention-{suffix}"}
    version = upload(api, {"id": "qa-required-claims", "spaces": {project: "Deployment 历史记录"}}, doc)
    path = version_path(version)
    wait_for_index(api, path)
    for case, claim in [
        ("correct-scope", "Kubernetes Deployment 默认保留 10 个旧 ReplicaSet 以支持回滚。"),
        ("contradictory-value", "Kubernetes Deployment 默认保留 30 个旧 ReplicaSet。"),
    ]:
        api.request("POST", "/evaluation/cases", {
            "documentId": version["documentId"], "sourceVersionId": version["versionId"],
            "caseKey": case, "question": "为了能够回滚，Kubernetes Deployment 默认会保留多少个旧 ReplicaSet？",
            "expectedStatus": "ANSWERED", "requiredClaims": [claim],
        })
    api.request("POST", path + "/submit")
    publication = api.request("POST", path + "/publish", {
        "expectedRevision": api.get("/knowledge/revision")["revision"],
    })
    until = time.monotonic() + 100
    jobs = {}
    while time.monotonic() < until:
        jobs = {job["caseKey"]: job for job in api.get("/evaluation/regressions", projectKey=project,
                                                     publicationRevision=publication["revision"])}
        if jobs and all(job["status"] in ("PASSED", "FAILED", "ERROR") for job in jobs.values()):
            break
        time.sleep(0.6)
    expect(jobs.get("correct-scope", {}).get("status") == "PASSED", f"documented claim passes: {jobs}")
    negative = jobs["contradictory-value"]
    expect(negative["status"] == "FAILED" and negative["result"]["failedChecks"] == ["REQUIRED_CLAIMS"],
           "wrong fact fails even with the expected answer status and version")
    print("PASS publication regression distinguishes correct and contradictory claims", flush=True)
    return {"case": "publication-semantic-regression", "jobs": jobs}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--recovery", action="store_true")
    parser.add_argument("--semantic", action="store_true")
    args = parser.parse_args()
    outcomes = run()
    if args.recovery:
        outcomes.append(verify_recovery())
    if args.semantic:
        outcomes.append(verify_semantic_regression())
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(outcomes, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("PASS", len(outcomes), "natural-language and durable task checks")
