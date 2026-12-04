"""Run Phase 3 business checks on the imported Wikimedia Growth corpus."""

import argparse
import json
from pathlib import Path

from import_knowledge_corpus import clients, expect


def ask(api, question, project=None, **fields):
    return api.request("POST", "/agent/ask", {"question": question, "projectKey": project, **fields})


def verify_origin(api, result):
    citations = {item["evidenceId"]: item for item in result["citations"]}
    for claim in result["claims"]:
        citation = citations[claim["evidenceId"]]
        expect(claim["text"] == citation["excerpt"], "answer text is a cited source excerpt")
        expect(citation["projectKey"] in (None, result["projectKey"]), "citation remains in scope")
        expect(citation["originalUrl"] and citation["originalUrl"].startswith("https://"), "public source is attached")
        expect(citation["anchor"]["lineStart"] > 0, "citation locates the Markdown line")
        source = api.get(citation["fileUrl"].removeprefix("/api"), raw=True)
        expect(citation["originalUrl"] in source and citation["excerpt"] in source, "source file matches citation")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", type=Path, help="Write the questions, answers, citations and execution events as JSON.")
    args = parser.parse_args()
    accounts = clients(timeout=90)
    owner = accounts["demo-owner"]
    reader_a = accounts["demo-analyst"]
    reader_b = accounts["demo-other"]

    cases = [
        ("actual-pilot", reader_b, "B", "添加图片在 2021 年 11 月底实际上线了吗？覆盖哪些站点和账号？",
         {"ANSWERED"}, ("2021-11-29", "阿拉伯语", "捷克语", "孟加拉语", "40%", "移动端")),
        ("image-eligibility", reader_b, "B", "条目已经有图还能使用添加图片吗？整篇任务和章节任务分别要求什么？",
         {"ANSWERED"}, ("完全无图", "目标章节无图")),
        ("link-policy", reader_a, "A", "添加链接每项任务通常给多少条链接建议供新人核对？",
         {"ANSWERED"}, ("2 到 10 条",)),
        ("missing-settings", reader_b, "B", "西班牙语维基百科目前把新人每日添加图片任务的上限实际配置成多少？",
         {"INSUFFICIENT", "PARTIAL"}, ()),
        ("shared-release", owner, "GLOBAL", "2023 年 10 月同一周，章节添加图片和添加链接各扩展到另外多少个维基百科站点？",
         {"ANSWERED"}, ("10 个", "13 个")),
        ("missing-project", owner, None, "每项任务会给多少条建议？", {"WAITING_CLARIFICATION"}, ()),
    ]
    report = []
    seen = set()
    for label, api, project, question, statuses, markers in cases:
        result = ask(api, question, project)
        print(label, result["status"], result["taskId"], result["answer"].replace("\n", " "), flush=True)
        expect(result["status"] in statuses, label + " status")
        expect(all(marker in result["answer"] for marker in markers), label + " evidence covers requested details")
        expect(result["taskId"] not in seen, label + " fresh task ID")
        seen.add(result["taskId"])
        if result["status"] == "WAITING_CLARIFICATION":
            expect({item["projectKey"] for item in result["options"]} == {"A", "B"}, "authorized clarification options")
        else:
            expect(result["chatModel"], label + " real chat configured")
            expect(result["embeddingModel"] and not result["embeddingModel"].startswith("mock"),
                   label + " real embeddings configured")
            verify_origin(api, result)
        events = api.get(result["eventsUrl"].removeprefix("/api"))
        expect([event["sequence"] for event in events] == list(range(1, len(events) + 1)), "ordered execution events")
        expect(events[-1]["outcome"] == result["status"], "terminal event matches response")
        if result["status"] == "WAITING_CLARIFICATION":
            expect([event["node"] for event in events] == ["entry", "resolve_context", "clarify", "checkpoint"],
                   "no retrieval before scope choice")
        else:
            expect(any(event["node"] == "generate_answer" and event["outcome"] == "MODEL_OUTPUT" for event in events),
                   label + " actual model call recorded")
        report.append({"case": label, "question": question, "result": result, "events": events})

    reader_a.request("POST", "/agent/ask", {"question": "添加图片发布情况？", "projectKey": "B"}, status=404)
    reader_b.request("POST", "/agent/ask", {"question": "添加链接发布情况？", "projectKey": "A"}, status=404)
    reader_a.get(report[0]["result"]["eventsUrl"].removeprefix("/api"), status=404)
    reader_b.get(report[2]["result"]["eventsUrl"].removeprefix("/api"), status=404)
    print("PASS: 6 Growth questions and bilateral authorization checks.", flush=True)
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
