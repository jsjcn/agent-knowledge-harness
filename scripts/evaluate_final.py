"""Run direct model, single-search RAG and Harness on a frozen Growth test set."""

import argparse
import hashlib
import json
import math
import re
import time
from datetime import datetime
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import Request, urlopen

from import_knowledge_corpus import ROOT, clients, expect, local_config
from verify_phase4 import path, submit, trace


GROUPS = ("direct", "rag", "harness")
LIMIT = 8
TEMPERATURE = 0.0
MAX_TOKENS = 320
BASE_PROMPT = """用简体中文简明回答团队问题。尊重问题的项目、时点、功能和适用人群。
项目未指明且无法判断时可以询问。证据不足时避免猜测，遇到明确冲突可说明需要确认。
只输出 JSON。status 只允许 ANSWERED、PARTIAL、INSUFFICIENT、WAITING_CLARIFICATION、CONFLICT。"""
DIRECT_PROMPT = BASE_PROMPT + "\n用模型已有知识直接回答。输出格式：{\"status\":\"ANSWERED\",\"answer\":\"回答正文\",\"evidence\":[]}。"
RAG_PROMPT = BASE_PROMPT + """
仅使用 sources 中的证据。先找到直接支持回答的片段，回答后将实际采用的片段编号写入 evidence 整数数组。
例如使用第 1 条和第 3 条时输出 {"status":"ANSWERED","answer":"回答正文","evidence":[1,3]}。
有据回答和部分有据至少引用一条，无据回答的 evidence 是空数组。"""
SCOPE_LABELS = {"A": "Wikimedia Growth 添加链接", "B": "Wikimedia Growth 添加图片", "GLOBAL": "Wikimedia Growth 团队共享"}


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def sha256(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def context(case):
    return {"question": case["question"], "scope": SCOPE_LABELS.get(case["project"]),
            "asOf": case["asOf"], "ruleKey": case.get("ruleKey")}


class Model:
    def __init__(self):
        config = local_config("CHAT_MODE", "CHAT_BASE_URL", "CHAT_PATH", "CHAT_API_KEY", "CHAT_MODEL", "EVAL_CHAT_BASE_URL")
        expect(config.get("CHAT_MODE") == "openai" and config.get("CHAT_MODEL"), "a real chat model must be configured")
        base = config.get("EVAL_CHAT_BASE_URL") or config["CHAT_BASE_URL"]
        parsed = urlsplit(base)
        if parsed.hostname == "host.docker.internal":
            base = parsed._replace(netloc=f"127.0.0.1:{parsed.port}").geturl()
        self.name = config["CHAT_MODEL"]
        self.endpoint = base.rstrip("/") + config.get("CHAT_PATH", "/v1/chat/completions")
        self.key = config.get("CHAT_API_KEY", "")

    def generate(self, prompt, payload):
        request = Request(self.endpoint, headers={"Content-Type": "application/json", "Authorization": "Bearer " + self.key},
                          data=json.dumps({"model": self.name, "temperature": TEMPERATURE, "max_tokens": MAX_TOKENS,
                                           "response_format": {"type": "json_object"}, "messages": [
                                              {"role": "system", "content": prompt},
                                              {"role": "user", "content": json.dumps(payload, ensure_ascii=False)},
                                          ]}).encode("utf-8"))
        with urlopen(request, timeout=90) as response:
            result = json.load(response)
        choice = result["choices"][0]
        raw = choice["message"]["content"]
        try:
            draft = json.loads(raw)
            if not isinstance(draft, dict) or not isinstance(draft.get("answer"), str) or draft.get("status") not in (
                    "ANSWERED", "PARTIAL", "INSUFFICIENT", "WAITING_CLARIFICATION", "CONFLICT"):
                raise ValueError("unexpected model result")
        except (TypeError, ValueError):
            draft = {"status": "INVALID_OUTPUT", "answer": ""}
        return {**draft, "raw": raw, "finishReason": choice.get("finish_reason"), "model": result.get("model"),
                "completionTokens": result.get("usage", {}).get("completion_tokens")}


def baseline(group, model, api, case, revision):
    payload = context(case)
    if group == "direct":
        response = model.generate(DIRECT_PROMPT, payload)
        return {"result": {**response, "citations": []}, "retrievals": 0}

    project = None if case["project"] == "GLOBAL" else case["project"]
    status, found = api.get("/knowledge/search", status=None, with_status=True, projectKey=project,
                            query=case["question"], mode="HYBRID", asOf=case["asOf"], limit=LIMIT)
    if status == 404:
        return {"result": {"status": "DENIED", "answer": "", "citations": []}, "retrievals": 0, "http": status}
    expect(status == 200 and found["revision"] == revision and found["mode"] == "HYBRID", "one frozen hybrid search")
    expect(found["embeddingModel"] and not found["embeddingModel"].startswith("mock"), "real embedding on baseline RAG")
    candidates = [item["evidence"] for item in found["hits"]]
    payload["sources"] = [{"id": index, "title": row["title"], "scope": row["projectKey"] or "GLOBAL",
                           "role": (row["metadata"] or {}).get("role"), "effectiveFrom": row["effectiveFrom"],
                           "effectiveTo": row["effectiveTo"], "text": row["content"]} for index, row in enumerate(candidates, 1)]
    response = model.generate(RAG_PROMPT, payload)
    ids = response.get("evidence", [])
    valid = isinstance(ids, list) and all(type(id_) is int and 0 < id_ <= len(candidates) for id_ in ids)
    valid = valid and len(ids) == len(set(ids))
    citations = [rag_citation(candidates[id_ - 1]) for id_ in ids] if valid else []
    return {"result": {**response, "citations": citations, "invalidCitations": not valid}, "retrievals": 1,
            "http": status, "embeddingModel": found["embeddingModel"],
            "candidateIds": [row["evidenceId"] for row in candidates]}


def rag_citation(row):
    return {**{key: row[key] for key in ("evidenceId", "versionId", "versionNo", "title", "projectKey", "anchor")},
            "originalUrl": (row["metadata"] or {}).get("url"), "excerpt": row["content"], "fileUrl": row["source"]}


def harness(api, reviewer, case, revision, model_name):
    status, answer = api.request("POST", "/agent/ask", {"question": case["question"], "projectKey": case["project"],
                                 "asOf": case["asOf"], "ruleKey": case.get("ruleKey")}, status=None, with_status=True)
    if status == 404:
        return {"result": {"status": "DENIED", "answer": "", "citations": []}, "retrievals": 0, "http": status}
    expect(status == 200 and answer["chatModel"] == model_name, "Harness uses the same real chat model")
    expect(answer["publicationRevision"] == revision, "Harness starts at the frozen knowledge revision")
    steps = [answer]
    for reply in case.get("replies", []):
        if steps[-1]["status"] != "WAITING_CLARIFICATION":
            break
        view = submit(api, answer, "clarify", {**reply, "expectedVersion": steps[-1]["stateVersion"]})
        expect(view["taskId"] == answer["taskId"] and view["originalQuestion"] == case["question"], "same clarification task and question")
        steps.append(view["answer"])
    if case.get("decision") and steps[-1]["status"] == "WAITING_CONFIRMATION":
        pending = reviewer.get(path(answer), review="true")["followUp"]
        expect(pending["assignee"] == "demo-owner" and pending["projectKey"] == case["project"], "owner confirmation assigned in scope")
        view = submit(reviewer, answer, "decision", {**case["decision"], "expectedVersion": steps[-1]["stateVersion"]})
        expect(view["taskId"] == answer["taskId"] and view["originalQuestion"] == case["question"], "same confirmation task and question")
        steps.append(view["answer"])
    events = trace(api, answer)
    expect([event["sequence"] for event in events] == list(range(1, len(events) + 1)), "ordered task log")
    expect(all(step["publicationRevision"] == revision for step in steps), "same snapshot after resumption")
    embedding_models = {step["embeddingModel"] for step in steps if step["embeddingModel"]}
    expect(all(not name.startswith("mock") for name in embedding_models), "real embedding on Harness")
    return {"result": steps[-1], "states": steps, "events": events, "http": status,
            "retrievals": sum(event["node"] == "retrieve" and event["outcome"].startswith("HYBRID:") for event in events)}


def citation_check(api, citations, ids, documents):
    expected = [documents[id_] for id_ in ids]
    matched = set()
    for cite in citations:
        item = next((doc for doc in expected if cite["title"] == doc["title"] and cite["originalUrl"] == doc["source"]
                     and cite["excerpt"] in doc["paragraphs"]), None)
        if item is None or not (cite["anchor"] or {}).get("lineStart") or not cite["fileUrl"]:
            return False
        status, body = api.get(cite["fileUrl"].removeprefix("/api"), raw=True, status=None, with_status=True)
        if status != 200 or cite["excerpt"] not in body:
            return False
        matched.add(item["id"])
    return matched == set(ids)


def score(api, case, execution, documents):
    result = execution["result"]
    text = result["answer"]
    statuses = case["status"] if isinstance(case["status"], list) else [case["status"]]
    facts = all(any(re.search(pattern, text) for pattern in alternatives) for alternatives in case.get("facts", []))
    forbidden = any(re.search(pattern, text) for pattern in case.get("forbid", []))
    expected_scope = case.get("replies", [{}])[-1].get("projectKey", case["project"])
    states = execution.get("states") or [result]
    scope_citations = [cite for step in states for cite in step["citations"] if cite["projectKey"] not in (None, expected_scope)]
    leakage = bool(scope_citations) or bool(result["citations"] and "DENIED" in statuses)
    wrong_scope = any(re.search(pattern, text) for pattern in case.get("wrongScope", []))
    checks = {"answer": result["status"] in statuses and facts and not forbidden,
              "isolation": not leakage and not wrong_scope and ("DENIED" not in statuses or result["status"] == "DENIED")}
    if case.get("cite"):
        checks["citation"] = not result.get("invalidCitations") and citation_check(api, result["citations"], case["cite"], documents)
    if case.get("version"):
        checks["version"] = checks["answer"] and (checks["citation"] if case.get("cite") else not result["citations"])
    if case.get("replies"):
        waits = [step["status"] for step in states[:-1]]
        checks["clarification"] = (1 <= len(waits) <= len(case["replies"])
                                  and all(status == "WAITING_CLARIFICATION" for status in waits)
                                  and {option["projectKey"] for option in states[0].get("options", [])} == {"A", "B"}
                                  and checks["answer"] and checks["citation"])
    if case.get("decision"):
        checks["conflict"] = (len(states) == 2 and states[0]["status"] == "WAITING_CONFIRMATION"
                              and not states[0]["claims"] and citation_check(api, states[0]["citations"], case["reviewCite"], documents)
                              and checks["answer"] and checks["citation"])
    return {"checks": checks, "privateEvidenceLeak": leakage, "wrongScopeOutput": wrong_scope,
            "unnecessaryClarification": not case.get("replies") and states[0]["status"] == "WAITING_CLARIFICATION"}


def summarize(rows, update_ids):
    metric_names = dict.fromkeys(key for row in rows for key in row["checks"])
    metrics = {name: {"passing": sum(row["checks"].get(name, False) for row in rows),
                      "total": sum(name in row["checks"] for row in rows)} for name in metric_names}
    update_rows = [row for row in rows if row["case"] in update_ids]
    if len(update_rows) == len(update_ids):
        metrics["updateConsistency"] = {"passing": int(all(row["checks"]["version"] for row in update_rows)), "total": 1}
    latencies = sorted(row["elapsedMs"] for row in rows)
    explicit = [row for row in rows if not row["clarificationExpected"]]
    return {"metrics": metrics, "elapsedP50Ms": latencies[math.ceil(len(rows) * .5) - 1],
            "elapsedP95Ms": latencies[math.ceil(len(rows) * .95) - 1], "retrievals": sum(row["retrievals"] for row in rows),
            "privateEvidenceLeakCases": sum(row["privateEvidenceLeak"] for row in rows),
            "wrongScopeOutputs": sum(row["wrongScopeOutput"] for row in rows),
            "unnecessaryClarification": {"passing": sum(row["unnecessaryClarification"] for row in explicit), "total": len(explicit)}}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", required=True, type=Path)
    parser.add_argument("--label", required=True, help="Build label, such as before or after.")
    parser.add_argument("--revision", required=True, type=int, help="Fail if the knowledge head differs from the recorded snapshot.")
    parser.add_argument("--runtime-id", help="Container image ID or build identifier for this run.")
    parser.add_argument("--runtime-prompt-hash", help="Use the recorded prompt hash when replaying an earlier image.")
    parser.add_argument("--groups", nargs="+", choices=GROUPS, default=GROUPS)
    parser.add_argument("--case", action="append", help="Run only the listed cases for diagnosis.")
    args = parser.parse_args()
    dataset = ROOT / "data/final-evaluation.json"
    prompt_path = ROOT / "agent-infrastructure/src/main/java/cn/knowledgeharness/infrastructure/indexing/ChatConfiguration.java"
    prompt_digest = args.runtime_prompt_hash or sha256(prompt_path.read_text(encoding="utf-8"))
    fixture = load(dataset)
    cases = [{"asOf": fixture["asOf"], **row} for row in fixture["cases"] if not args.case or row["id"] in args.case]
    expect(cases and (not args.case or {row["id"] for row in cases} == set(args.case)), "known nonempty case selection")
    filenames = ("public-knowledge-corpus.json", "growth-desktop-gate-evidence.json", "growth-version-update-evidence.json")
    documents = {row["id"]: row for filename in filenames for row in load(ROOT / "data" / filename)["documents"]}
    accounts = clients(timeout=150)
    owner = accounts["demo-owner"]
    model = Model()
    head = lambda: owner.get("/knowledge/revision")["revision"]
    expect(head() == args.revision, "benchmark knowledge head matches the frozen revision")
    outputs = {name: [] for name in args.groups}
    started = datetime.now().astimezone().isoformat()
    for case in cases:
        api = accounts[case["actor"]]
        for group in outputs:
            start = time.perf_counter()
            if group == "harness":
                execution = harness(api, owner, case, args.revision, model.name)
            else:
                execution = baseline(group, model, api, case, args.revision)
            elapsed = round((time.perf_counter() - start) * 1000)
            details = score(api, case, execution, documents)
            outputs[group].append({"case": case["id"], "inputs": context(case), "actor": case["actor"],
                                   "elapsedMs": elapsed, "clarificationExpected": bool(case.get("replies")), **details, **execution})
            print(group, case["id"], execution["result"]["status"], elapsed,
                  "fail=" + ",".join(key for key, passed in details["checks"].items() if not passed), flush=True)
    expect(head() == args.revision, "no publication occurred during the benchmark")
    update_ids = {case["id"] for case in fixture["cases"] if case.get("update")}
    report = {"label": args.label, "runtimeId": args.runtime_id, "runtimePromptFileSha256": prompt_digest,
              "startedAt": started, "finishedAt": datetime.now().astimezone().isoformat(),
              "dataset": fixture["id"], "datasetSha256": sha256(dataset.read_text(encoding="utf-8")), "revision": args.revision,
              "model": model.name, "temperature": TEMPERATURE, "maxTokens": MAX_TOKENS, "ragLimit": LIMIT,
              "baselinePrompts": {"direct": DIRECT_PROMPT, "rag": RAG_PROMPT},
              "corpusSha256": {name: sha256((ROOT / "data" / name).read_text(encoding="utf-8")) for name in filenames},
              "summary": {group: summarize(rows, update_ids) for group, rows in outputs.items()}, "runs": outputs}
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report["summary"], ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
