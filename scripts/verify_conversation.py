"""Verify natural questions in two authorized Growth projects with real model calls."""

import argparse
import json
import re
from pathlib import Path

from import_knowledge_corpus import clients, expect
from verify_agent_runtime import ask
from verify_phase4 import submit, trace


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    accounts = clients(timeout=150)
    owner = accounts["demo-owner"]
    cases = [
        ("screenshot-greeting", "A", "你好", "GUIDANCE", ("项目",), ()),
        ("unscoped-greeting", None, "下午好，我是第一次用这个工具。", "GUIDANCE", ("项目",), ()),
        ("screenshot-overview", "A", "这个项目主要是什么业务", "PROJECT_OVERVIEW", ("内部链接|站内链接", "新人|新编辑"), ("添加图片",)),
        ("other-project-overview", "B", "能不能概括一下我们选中的这一块是给谁用的，主要解决什么？", "PROJECT_OVERVIEW",
         ("推荐[^。]{0,36}图片|图片[^。]{0,16}推荐", "无图"), ("添加链接", "只适用于移动端")),
        ("screenshot-progress", "A", "目前这个项目完成到哪里了", "PROJECT_PROGRESS", ("2026", "英语维基", "大小写|建议池", "已入库资料"), ("添加图片",)),
        ("other-project-progress", "B", "这项工作最近确认了哪些里程碑？", "PROJECT_PROGRESS", ("202[34]", "实验分析|章节", "已入库资料"), ("添加链接", "大小写")),
        ("greeting-with-question", "A", "您好，想问添加链接一次建议几条？", "SCOPED", (r"2\s*(到|至|-|–)\s*10\s*条",), ()),
        ("implicit-project-rule", "B", "在这个项目里，新人每次打开建议任务通常会看到多少个候选供复核？", "SCOPED",
         (r"[一1]\s*张[^。]{0,12}(图|图片)",), (r"2\s*(到|至|-|–)\s*10\s*条",)),
    ]
    report = []
    failures = []
    for label, project, question, intent, facts, forbidden in cases:
        result = ask(owner, question, project)
        events = trace(owner, result)
        resolved = next(row["outcome"] for row in events if row["node"] == "resolve_context")
        text = result["answer"]
        guidance = intent == "GUIDANCE"
        expected_status = {"GUIDANCE"} if guidance else {"ANSWERED", "PARTIAL"}
        checks = {
            "intent": resolved == ("CONVERSATION" if guidance else intent),
            "status": result["status"] in expected_status,
            "answer": all(re.search(pattern, text) for pattern in facts) and not any(re.search(pattern, text) for pattern in forbidden),
            "scope": all(cite["projectKey"] in (None, project) for cite in result["citations"]),
            "evidence": (not result["citations"] and not any(row["node"] == "retrieve" for row in events)) if guidance
                        else bool(result["citations"]) and all(cite["originalUrl"] for cite in result["citations"]),
        }
        if intent == "PROJECT_OVERVIEW":
            checks["primaryEvidence"] = all(cite["projectKey"] == project for cite in result["citations"])
        failures.extend(f"{label}.{key}" for key, passed in checks.items() if not passed)
        print(label, resolved, result["status"], "PASS" if all(checks.values()) else "FAIL", text.replace("\n", " "), flush=True)
        report.append({"case": label, "question": question, "checks": checks, "result": result, "events": events})

    clarification = ask(owner, "每项任务给几条建议供核对？")
    expect(clarification["status"] == "WAITING_CLARIFICATION" and not clarification["citations"], "unscoped factual input asks for project")
    expect(not any(row["node"] == "retrieve" for row in trace(owner, clarification)), "no search during project clarification")
    resumed = submit(owner, clarification, "clarify", {"projectKey": "A", "expectedVersion": clarification["stateVersion"]})
    expect(resumed["taskId"] == clarification["taskId"] and resumed["answer"]["status"] == "ANSWERED", "same task resumes")
    expect(re.search(r"2\s*(到|至|-|–)\s*10\s*条", resumed["answer"]["answer"]), "clarified query gives A's answer")
    accounts["demo-analyst"].request("POST", "/agent/ask", {"question": "这个项目业务主要是什么？", "projectKey": "B"}, status=404)
    accounts["demo-other"].request("POST", "/agent/ask", {"question": "目前做到了哪一步？", "projectKey": "A"}, status=404)
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps({"cases": report, "clarification": [clarification, resumed], "failures": failures},
                                          ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    expect(not failures, ", ".join(failures))
    print("PASS: eight natural inputs, same-task clarification and both authorization denials.", flush=True)


if __name__ == "__main__":
    main()
