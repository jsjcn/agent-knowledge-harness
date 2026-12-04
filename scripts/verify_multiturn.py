"""Verify follow-up questions against the imported Chengzhou demo and persist a compact run report."""

import argparse
import json
from datetime import datetime
from pathlib import Path

from import_knowledge_corpus import clients


def verify():
    accounts = clients(timeout=120)
    owner = accounts["demo-owner"]
    other = accounts["demo-analyst"]
    results = []

    def new_conversation():
        return owner.request("POST", "/agent/conversations")

    def ask(question, conversation_id=None, expected=None, **options):
        body = {"question": question, **options}
        if conversation_id is not None:
            body.update(conversationId=conversation_id, expectedTurn=expected)
        answer = owner.request("POST", "/agent/ask", body)
        events = owner.get(answer["eventsUrl"].removeprefix("/api"))
        results.append({
            "question": question, "taskId": answer["taskId"], "status": answer["status"],
            "projectKey": answer["projectKey"], "answer": answer["answer"], "asOf": answer["asOf"],
            "revision": answer["publicationRevision"], "chatModel": answer["chatModel"],
            "citations": [{"title": item["title"], "versionId": item["versionId"], "projectKey": item["projectKey"]}
                          for item in answer["citations"]],
            "events": [{"node": item["node"], "outcome": item["outcome"]} for item in events],
        })
        print(question, answer["status"], answer["projectKey"], flush=True)
        return answer, events

    baseline, _ = ask("那用了多久？")
    assert baseline["status"] == "WAITING_CLARIFICATION", baseline["answer"]

    thread = new_conversation()
    thread_id = thread["id"]
    first, _ = ask("冷库报警 HBR-6244 是谁签收的？", thread_id, 0)
    assert first["status"] == "ANSWERED" and "余禾" in first["answer"], first["answer"]
    checkpoint = owner.get(f"/agent/conversations/{thread_id}")
    assert checkpoint["conversation"]["lastTurn"] == 1

    second, events = ask("那用了多久？", thread_id, 1)
    assert second["status"] == "ANSWERED" and "11 分钟" in second["answer"], second["answer"]
    assert second["projectKey"] == first["projectKey"] and second["taskId"] != first["taskId"]
    assert any(event["outcome"] == "CONVERSATION_CONTEXT_INHERITED" for event in events)
    assert all(citation["projectKey"] in (first["projectKey"], None) for citation in second["citations"])

    owner.request("POST", "/agent/ask", {
        "question": "重复发送的旧请求", "conversationId": thread_id, "expectedTurn": 1,
    }, status=409)
    other.get(f"/agent/conversations/{thread_id}", status=404)
    other.request("POST", "/agent/ask", {
        "question": "别人的会话", "conversationId": thread_id, "expectedTurn": 2,
    }, status=404)

    third, events = ask("换到青禾，商户结算队列有哪些处理线？", thread_id, 2)
    assert third["projectKey"] and third["projectKey"] != first["projectKey"], third["answer"]
    assert all(event["outcome"] != "CONVERSATION_CONTEXT_INHERITED" for event in events)
    assert all(citation["projectKey"] in (third["projectKey"], None) for citation in third["citations"])

    page = owner.get(f"/agent/conversations/{thread_id}")
    assert page["conversation"]["lastTurn"] == 3
    assert [turn["number"] for turn in page["turns"]] == [1, 2, 3]
    assert [turn["task"]["taskId"] for turn in page["turns"]] == [
        first["taskId"], second["taskId"], third["taskId"],
    ]
    assert page["turns"][1]["task"]["answer"]["answer"] == second["answer"]

    independent = new_conversation()
    isolated, _ = ask("那用了多久？", independent["id"], 0)
    assert isolated["status"] == "WAITING_CLARIFICATION", isolated["answer"]
    assert not isolated["citations"]

    return {
        "verifiedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
        "conversationId": thread_id, "questions": results,
        "checks": ["single-question baseline asks for context", "follow-up inherits an authorized record",
                   "each turn has a separate task", "append rejects a stale turn number",
                   "another account cannot load or append", "explicit topic change uses its own project",
                   "conversation reload returns turns in order", "new conversation starts without that topic"],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path)
    options = parser.parse_args()
    report = verify()
    if options.output:
        options.output.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Passed {len(report['checks'])} conversation checks.")


if __name__ == "__main__":
    main()
