"""Replay a real Growth release transition through feedback, versioning and automatic evaluation."""

import argparse
import json
import time
from pathlib import Path
from uuid import uuid4

from import_knowledge_corpus import ROOT, clients, expect, upload, version_path, wait_for_index
from verify_agent_runtime import ask


def revision(api):
    return api.get("/knowledge/revision")["revision"]


def prepare(api, corpus, document, document_id=None):
    path = version_path(upload(api, corpus, document, document_id))
    detail = wait_for_index(api, path)
    version = detail["version"]
    candidate = next((item for item in detail["ruleCandidates"] if item["ruleKey"] == corpus["ruleKey"]), None)
    if candidate is None:
        anchor = next(item for item in api.get(path + "/chunks") if item["content"] == document["paragraphs"][0])
        candidate = api.request("POST", path + "/rules", {"ruleKey": corpus["ruleKey"], "amount": document["amount"],
                                "unit": "FLAG", "sourceChunkId": anchor["chunkId"]})
    cases = []
    for case_key in ("device-concept", "device-registry"):
        case = {"documentId": version["documentId"], "sourceVersionId": version["versionId"], "caseKey": case_key,
                "question": corpus["question"], "expectedStatus": "ANSWERED"}
        if case_key == "device-registry":
            case.update(ruleKey=corpus["ruleKey"], expectedUnit="FLAG", expectedAmount=document["amount"])
        cases.append(api.request("POST", "/evaluation/cases", case))
    if version["reviewStatus"] == "DRAFT":
        version = api.request("POST", path + "/submit")
    return version, candidate, cases


def rule_at(reader, corpus, as_of):
    return reader.get("/knowledge/rules/" + corpus["ruleKey"], projectKey="B", asOf=as_of)


def wait_runs(api, number, count):
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        runs = api.get("/evaluation/regressions", projectKey="B", publicationRevision=number)
        if len(runs) == count and all(run["status"] in ("PASSED", "ERROR", "FAILED") for run in runs):
            return runs
        time.sleep(0.75)
    raise RuntimeError(f"Timed out waiting for {count} regression jobs for revision {number}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    corpus = json.loads((ROOT / "data" / "growth-version-update-evidence.json").read_text(encoding="utf-8"))
    accounts = clients(timeout=150)
    owner, a, b = (accounts[name] for name in ("demo-owner", "demo-analyst", "demo-other"))
    older_doc, newer_doc = corpus["documents"]
    boundary = corpus["changeBoundary"]
    old, old_rule, old_cases = prepare(owner, corpus, older_doc)
    # On a repeat run, restore the documented pre-update snapshot inside this historical replay window.
    current = rule_at(b, corpus, boundary) if old["reviewStatus"] == "APPROVED" else None
    if current is None or current["ruleVersionId"] != old_rule["ruleVersionId"]:
        owner.request("POST", version_path(old) + "/publish", {"expectedRevision": revision(owner),
                      "effectiveFrom": corpus["windowStart"], "effectiveTo": corpus["windowEnd"],
                      "ruleVersionIds": [old_rule["ruleVersionId"]]})
    before = ask(b, corpus["question"], "B", asOf=boundary)
    before_rule = ask(b, corpus["question"], "B", asOf=boundary, ruleKey=corpus["ruleKey"])
    expect(before["status"] == "ANSWERED" and any(c["versionId"] == old["versionId"] for c in before["citations"]),
           "natural-language question cites v1")
    expect(before_rule["ruleFact"]["amount"] == 0, "typed v1 value is 0")
    print("BEFORE:", before["answer"], flush=True)

    evidence = next(c for c in before["citations"] if c["versionId"] == old["versionId"])
    feedback_url = "/agent/tasks/" + before["taskId"] + "/feedback"
    payload = {"answerVersion": before["stateVersion"], "category": "STALE_KNOWLEDGE", "evidenceId": evidence["evidenceId"],
               "comment": "Growth 后续周报已经记录桌面网页推出，请核对原三个站点的适用版本。"}
    headers = {"Idempotency-Key": str(uuid4())}
    a.request("POST", feedback_url, payload, headers=headers, status=404)
    b.request("POST", feedback_url, {**payload, "evidenceId": str(uuid4())}, headers=headers, status=400)
    submitted = b.request("POST", feedback_url, payload, headers=headers)
    expect(b.request("POST", feedback_url, payload, headers=headers)["id"] == submitted["id"], "feedback replay is idempotent")

    new, new_rule, new_cases = prepare(owner, corpus, newer_doc, old["documentId"])
    expect(new["previousVersionId"] == old["versionId"] and new["versionNo"] == 2, "update belongs to same document")
    expect(rule_at(b, corpus, boundary)["amount"] == 0, "draft/update is not visible before approval")
    old_head = revision(owner)
    publication = {"expectedRevision": old_head, "effectiveFrom": boundary, "effectiveTo": corpus["windowEnd"],
                   "ruleVersionIds": [new_rule["ruleVersionId"]], "feedbackIds": [submitted["id"]]}
    url = version_path(new) + "/publish"
    b.request("POST", url, publication, status=403 if new["reviewStatus"] == "APPROVED" else 404)
    owner.request("POST", url, {**publication, "feedbackIds": [str(uuid4())]}, status=409)
    expect(revision(owner) == old_head and not owner.get("/evaluation/regressions", projectKey="B", publicationRevision=old_head + 1),
           "invalid feedback rolls back the publication and its jobs")
    published = owner.request("POST", url, publication)
    new_head = published["revision"]
    expect(owner.request("POST", url, publication)["revision"] == new_head, "publication replay is idempotent")
    resolved = next(entry for entry in owner.get("/agent/feedback", projectKey="B") if entry["id"] == submitted["id"])
    expect(resolved["resolvedRevision"] == new_head and resolved["evidenceId"] == evidence["evidenceId"],
           "feedback links the original citation to the exact publication")

    after = ask(b, corpus["question"], "B", asOf=boundary)
    after_rule = ask(b, corpus["question"], "B", asOf=boundary, ruleKey=corpus["ruleKey"])
    expect(after["status"] == "ANSWERED" and any(c["versionId"] == new["versionId"] for c in after["citations"]),
           "same natural-language question now cites v2")
    expect(after_rule["ruleFact"]["amount"] == 1, "typed v2 value is 1")
    print("AFTER:", after["answer"], flush=True)
    expect(rule_at(b, corpus, "2022-01-27T23:59:59Z")["ruleVersionId"] == old_rule["ruleVersionId"], "v1 still historical")
    expect(rule_at(b, corpus, boundary)["ruleVersionId"] == new_rule["ruleVersionId"], "v2 at exact boundary")
    expect(len(b.get("/documents/" + old["documentId"] + "/versions")) == 2, "both versions retained")

    runs = wait_runs(owner, new_head, 4)
    expect(all(run["status"] == "PASSED" for run in runs), json.dumps(runs, ensure_ascii=False))
    expect(all(run["snapshotRevision"] == (old_head if run["phase"] == "BEFORE" else new_head) for run in runs),
           "automatic jobs pin both revisions")
    b.get("/evaluation/regressions", projectKey="B", publicationRevision=new_head, status=403)
    a.get("/evaluation/regressions", projectKey="B", publicationRevision=new_head, status=404)
    report = {"question": corpus["question"], "before": before, "after": after, "beforeRule": before_rule, "afterRule": after_rule,
              "sourceVersions": [old, new], "cases": old_cases + new_cases, "feedback": resolved,
              "publication": published, "runs": runs}
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"PASS: feedback {resolved['id']} resolved by publication {new_head}; {len(runs)} automatic regression runs passed.", flush=True)


if __name__ == "__main__":
    main()
