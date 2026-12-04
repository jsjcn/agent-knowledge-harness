"""Verify Phase 4 with original Wikimedia Growth release and defect sources."""

import argparse
import json
import subprocess
import time
from pathlib import Path
from urllib.request import urlopen
from uuid import uuid4

from import_knowledge_corpus import ROOT, clients, expect, upload, version_path, wait_for_index
from verify_agent_runtime import ask, verify_origin


def revision(api):
    return api.get("/knowledge/revision")["revision"]


def prepare_sources(api, corpus):
    items = {}
    for doc in corpus["documents"]:
        path = version_path(upload(api, corpus, doc))
        detail = wait_for_index(api, path)
        version = detail["version"]
        candidate = next((item for item in detail["ruleCandidates"] if item["ruleKey"] == corpus["ruleKey"]), None)
        if candidate is None:
            anchor = next(item for item in api.get(path + "/chunks") if item["content"] == doc["paragraphs"][0])
            candidate = api.request("POST", path + "/rules", {
                "ruleKey": corpus["ruleKey"], "amount": doc["amount"], "unit": "FLAG",
                "sourceChunkId": anchor["chunkId"], "evidenceRole": doc["evidenceRole"],
            })
        if version["reviewStatus"] == "DRAFT":
            version = api.request("POST", path + "/submit")
        if doc["id"] != "desktop-gate-fix" and version["reviewStatus"] == "PENDING":
            api.request("POST", path + "/publish", {
                "expectedRevision": revision(api), "effectiveFrom": corpus["reportedAt"],
                "effectiveTo": corpus["deployedAt"],
                "ruleVersionIds": [candidate["ruleVersionId"]] if doc["evidenceRole"] != "OBSERVED" else [],
            })
        items[doc["id"]] = (version, candidate)
    return items


def path(task):
    return "/agent/tasks/" + task["taskId"]


def submit(api, task, endpoint, body, key=None, status=200):
    return api.request("POST", path(task) + "/" + endpoint, body, status=status,
                       headers={"Idempotency-Key": key or str(uuid4())})


def trace(api, task):
    return api.get(path(task) + "/events")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    restart = parser.add_mutually_exclusive_group()
    restart.add_argument("--restart", action="store_true", help="Restart the local Compose app while both tasks are waiting.")
    restart.add_argument("--restart-container", help="Restart the named isolated app container while both tasks are waiting.")
    parser.add_argument("--report", type=Path, help="Write the execution evidence as JSON.")
    args = parser.parse_args()
    corpus = json.loads((ROOT / "data" / "growth-desktop-gate-evidence.json").read_text(encoding="utf-8"))
    accounts = clients(timeout=150)
    owner, a, b = (accounts[name] for name in ("demo-owner", "demo-analyst", "demo-other"))
    sources = prepare_sources(owner, corpus)
    raw_question = "每项任务通常会给几条建议供核对？"
    clarification = ask(owner, raw_question)
    expect(clarification["status"] == "WAITING_CLARIFICATION", "ambiguous scope paused")
    expect({item["projectKey"] for item in clarification["options"]} == {"A", "B"}, "only visible projects offered")

    original = "在 T300336 报告的添加图片桌面网页实验中，该账号点击任务应显示移动端限制弹窗吗？"
    scope = {"asOf": corpus["reportedAt"], "ruleKey": corpus["ruleKey"]}
    conflict = ask(b, original, "B", **scope)
    expect(conflict["status"] == "WAITING_CONFIRMATION", "real expected-versus-observed conflict paused")
    expect(len(conflict["citations"]) == 2 and not conflict["claims"], "both sources carried and no disputed conclusion")
    expect(all(item["originalUrl"] == "https://phabricator.wikimedia.org/T300336" for item in conflict["citations"]),
           "expected and observed evidence both come from the real task")
    expect(owner.get(path(conflict), review="true")["followUp"]["assignee"] == "demo-owner", "assigned to a current project owner")
    expect(any(item["taskId"] == conflict["taskId"] for item in owner.get("/agent/followups")), "owner inbox")
    a.get(path(conflict), review="true", status=404)
    expect(not a.get("/agent/followups"), "other project reader cannot list the case")
    print("Both original tasks are paused:", clarification["taskId"], conflict["taskId"], flush=True)

    if args.restart_container or args.restart:
        if args.restart_container:
            subprocess.run(["docker", "restart", args.restart_container], cwd=ROOT, check=True)
            deadline = time.monotonic() + 60
            while time.monotonic() < deadline:
                try:
                    with urlopen(f"http://127.0.0.1:{owner.port}/actuator/health/readiness", timeout=3) as response:
                        if json.load(response).get("status") == "UP":
                            break
                except OSError:
                    pass
                time.sleep(1)
            else:
                raise RuntimeError("The isolated application did not become ready after restart")
        else:
            subprocess.run(["docker", "compose", "restart", "app"], cwd=ROOT, check=True)
            subprocess.run(["docker", "compose", "up", "-d", "--wait", "--no-build", "app"], cwd=ROOT, check=True)
        expect(owner.get(path(clarification))["stateVersion"] == clarification["stateVersion"], "clarification survives restart")
        expect(b.get(path(conflict))["stateVersion"] == conflict["stateVersion"], "confirmation survives restart")

    initial_response = {"expectedVersion": clarification["stateVersion"], "reply": "我问的是新人首页里的链接建议数量。"}
    first_key = str(uuid4())
    turn_one = submit(owner, clarification, "clarify", initial_response, first_key)
    expect(turn_one["status"] == "WAITING_CLARIFICATION" and turn_one["originalQuestion"] == raw_question,
           "first clarification persisted without changing original question")
    expect(submit(owner, clarification, "clarify", initial_response, first_key)["stateVersion"] == turn_one["stateVersion"],
           "idempotent clarification replay")
    submit(owner, clarification, "clarify", {**initial_response, "projectKey": "A"}, first_key, status=409)
    submit(owner, clarification, "clarify", {**initial_response, "projectKey": "A"}, status=409)
    turn_two = submit(owner, clarification, "clarify", {"expectedVersion": turn_one["stateVersion"], "projectKey": "A"})
    expect(turn_two["status"] == "COMPLETED" and turn_two["taskId"] == clarification["taskId"]
           and turn_two["originalQuestion"] == raw_question and "2 到 10 条" in turn_two["answer"]["answer"],
           "two replies resumed the original question with a correct A answer")
    verify_origin(owner, turn_two["answer"])

    reject_payload = {"expectedVersion": conflict["stateVersion"], "decision": "REJECT", "reason": "观察到缺陷不改变预期规则。"}
    submit(b, conflict, "decision", reject_payload, status=404)
    before = revision(owner)
    info = submit(owner, conflict, "decision", {"expectedVersion": conflict["stateVersion"], "decision": "REQUEST_MORE_INFO",
                                             "reason": "请补充工单的客户端和实验分组。"})
    expect(info["status"] == "WAITING_CLARIFICATION" and info["followUp"]["kind"] == "CLARIFICATION", "owner asked for material")
    reopened = submit(b, conflict, "clarify", {"expectedVersion": info["stateVersion"],
                                               "reply": "桌面网页，imagerecommendation 实验组。"})
    expect(reopened["status"] == "WAITING_CONFIRMATION" and reopened["originalQuestion"] == original,
           "requester replied on the same task and owner review reopened")
    draft, candidate = sources["desktop-gate-fix"]
    publication = {"documentId": draft["documentId"], "versionId": draft["versionId"],
                   "ruleVersionId": candidate["ruleVersionId"], "expectedRevision": before,
                   "effectiveFrom": corpus["deployedAt"], "effectiveTo": corpus["closedAt"]}
    review = {"expectedVersion": reopened["stateVersion"], "decision": "CONFIRM", "reason": "以生产变更记录确认修复生效边界。"}
    published = draft["reviewStatus"] != "APPROVED"
    if published:
        invalid = {**publication, "expectedRevision": before + 1}
        submit(owner, conflict, "decision", {**review, "publication": invalid}, status=409)
        expect(b.get(path(conflict))["stateVersion"] == reopened["stateVersion"], "failed publication leaves review open")
        review["publication"] = publication
    else:
        review["evidenceId"] = reopened["answer"]["citations"][0]["evidenceId"]
    confirmation_key = str(uuid4())
    final = submit(owner, conflict, "decision", review, confirmation_key)
    expect(final["status"] == "COMPLETED" and final["answer"]["status"] == "ANSWERED"
           and final["taskId"] == conflict["taskId"] and "0 FLAG" in final["answer"]["answer"],
           "owner decision resumed original historical question with the registered rule")
    expect(revision(owner) == before + int(published), "review publication is the sole revision change")
    submit(owner, conflict, "decision", review, confirmation_key)
    expect(revision(owner) == before + int(published), "decision replay does not republish")
    post_fix = ask(b, original, "B", asOf=corpus["deployedAt"], ruleKey=corpus["ruleKey"])
    expect(post_fix["status"] == "ANSWERED" and "sal.toolforge.org" in post_fix["citations"][0]["originalUrl"],
           "the published repair applies at its exact timestamp without a false overlap")

    second_conflict = ask(b, original, "B", **scope)
    rejected = submit(owner, second_conflict, "decision", {**reject_payload, "expectedVersion": second_conflict["stateVersion"]})
    expect(rejected["answer"]["status"] == "ANSWERED" and revision(owner) == before + int(published),
           "rejection resumes the task and preserves the published rule")

    missing = ask(b, "西班牙语维基百科目前把新人每日添加图片任务的上限实际配置成多少？", "B")
    missing_events = trace(b, missing)
    expansions = [event for event in missing_events if event["node"] == "expand_query" and event["outcome"].startswith("ROUND_")]
    expect(1 <= len(expansions) <= 2 and missing["status"] in ("INSUFFICIENT", "PARTIAL"), "bounded evidence expansion")
    if len(expansions) < 2:
        expect(any(event["node"] == "expand_query" and event["outcome"] == "NO_DISTINCT_QUERY" for event in missing_events),
               "remaining budget is skipped only when no distinct query is available")
    expect(b.get(path(missing))["followUp"]["kind"] == "MATERIAL", "materials follow-up persisted for missing evidence")
    expect(any(item["taskId"] == missing["taskId"] for item in owner.get("/agent/followups")), "materials follow-up assigned")

    report = {
        "restartedWhilePaused": bool(args.restart or args.restart_container), "publishedAfterConfirmation": published,
        "clarification": [clarification, turn_one, turn_two], "clarificationEvents": trace(owner, clarification),
        "confirmation": [conflict, info, reopened, final], "confirmationEvents": trace(b, conflict),
        "postFix": post_fix, "rejected": rejected, "missingEvidence": missing, "missingEvidenceEvents": missing_events,
    }
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("PASS: same-task clarification, durable pauses, confirmation and rejection, time boundary, bounded expansions and material follow-up.",
          flush=True)


if __name__ == "__main__":
    main()
