"""Replay the same Agent and knowledge APIs in an isolated database with a second domain."""

import argparse
import json
import re
from pathlib import Path

from import_knowledge_corpus import ROOT, clients, expect, import_corpus, version_path
from verify_agent_runtime import ask
from verify_phase4 import submit, trace


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    corpus = json.loads((ROOT / "data/portability-platform-gitops.json").read_text(encoding="utf-8"))
    accounts = clients(timeout=120)
    owner = accounts["demo-owner"]
    expect(owner.port != 18085, "set APP_PORT to an isolated application's port before importing this fixture")
    versions = import_corpus(owner, corpus, create_projects=True)
    allowed_urls = {row["source"] for row in corpus["documents"]}
    platform, gitops = "release-platform", "gitops-delivery"
    for scope, username in ((platform, "demo-analyst"), (gitops, "demo-other")):
        owner.request("PUT", f"/projects/{scope}/members/{username}", {"role": "VIEWER", "enabled": True})

    cases = [
        ("workload-overview", "demo-analyst", platform, "我们现在选的这个项目，主要替平台团队解决了什么？",
         {"ANSWERED"}, (r"(部署|更新|发布|回滚)", r"(Pod|副本|ReplicaSet)")),
        ("release-history-default", "demo-analyst", platform, "为了以后能撤回更新，旧发布默认留多少份？",
         {"ANSWERED"}, (r"10\s*(个|份|组)", r"(ReplicaSet|旧副本集|回滚)")),
        ("automated-rollback", "demo-other", gitops, "自动同步一直开着，出了问题还能直接把应用退回上一版吗？",
         {"ANSWERED"}, (r"(不能|无法|不支持)[^。；]{0,22}(回滚|退回)",)),
        ("shared-gitops", "demo-owner", "GLOBAL", "按 OpenGitOps 原则，期望状态的存放记录应有什么特性？",
         {"ANSWERED"}, ("不可变", "版本", "历史")),
        ("unknown-site-setting", "demo-analyst", platform, "本团队生产集群 payroll-prod 的账务 Deployment 实际把旧修订保留上限设成多少？",
         {"INSUFFICIENT", "PARTIAL"}, ()),
    ]
    rows = []
    for label, subject, scope, question, statuses, facts in cases:
        api = accounts[subject]
        answer = ask(api, question, scope)
        expect(answer["status"] in statuses, f"{label}: {answer['status']} {answer['answer']}")
        expect(all(re.search(pattern, answer["answer"]) for pattern in facts), f"{label}: grounded answer {answer['answer']}")
        expect(answer["chatModel"] and (answer["embeddingModel"] or "").startswith("openai:"), f"{label}: real model and vector search")
        expect(answer["status"] != "ANSWERED" or answer["citations"], f"{label}: cited result")
        for cite in answer["citations"]:
            expect(cite["projectKey"] in (None, scope) and cite["originalUrl"] in allowed_urls, f"{label}: expected scope and source")
            original = api.get(cite["fileUrl"].removeprefix("/api"), raw=True)
            expect(cite["excerpt"] in original, f"{label}: excerpt is present in accessible original")
        rows.append({"case": label, "input": question, "answer": answer, "events": trace(api, answer)})
        print("PASS", label, answer["status"], answer["answer"].replace("\n", " "), flush=True)

    question = "旧发布默认留多少份，方便以后撤回更新？"
    waiting = ask(owner, question)
    expect(waiting["status"] == "WAITING_CLARIFICATION" and not any(row["node"] == "retrieve" for row in trace(owner, waiting)),
           "ambiguous project is clarified before reading evidence")
    resumed = submit(owner, waiting, "clarify", {"projectKey": platform, "expectedVersion": waiting["stateVersion"]})
    expect(resumed["taskId"] == waiting["taskId"] and resumed["answer"]["status"] == "ANSWERED"
           and "10" in resumed["answer"]["answer"], "same task resumes against new project")
    for username, scope, doc in (("demo-analyst", gitops, "argocd-automated-sync"),
                                 ("demo-other", platform, "kubernetes-revision-history")):
        api = accounts[username]
        api.request("POST", "/agent/ask", {"projectKey": scope, "question": question}, status=404)
        api.get(version_path(versions[doc]) + "/file", status=404)
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps({"corpus": corpus["id"], "runs": rows, "clarification": [waiting, resumed],
                                          "bidirectionalDenials": 2}, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("PASS: five sourced cases, same-task clarification, two project and file denials.", flush=True)


if __name__ == "__main__":
    main()
