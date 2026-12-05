"""Replay the Chengzhou Xingqiao coupon correction through the running workbench."""

import argparse
from pathlib import Path
import time
from uuid import uuid4

from evaluate_chengzhou import PACK, payload_for, read_json, upload, write_json
from import_knowledge_corpus import clients, version_path, wait_for_index
from verify_agent_runtime import ask


QUESTION = "星桥试点现在新领会员券，最高能减多少元？"
AS_OF = "2026-11-24T18:00:00+08:00"
RULE = "xingqiao_new_coupon_max_discount"


def revision(api):
    return api.get("/knowledge/revision")["revision"]


def prepare(api, pack, metadata, project, value, prior=None):
    record = upload(api, project, project, metadata, payload_for(pack, metadata), prior)
    path = version_path(record)
    version = wait_for_index(api, path)["version"]
    chunks = api.get(path + "/chunks")
    source = next(chunk for chunk in chunks
                  if any(term in chunk["content"].replace(" ", "") for term in (
                      f"最高减{value}元", f"最高抵扣{value}元", f"最多减{value}元")))
    rule = api.request("POST", path + "/rules", {
        "ruleKey": RULE, "amount": value, "unit": "CNY", "sourceChunkId": source["chunkId"],
    })
    case = api.request("POST", "/evaluation/cases", {
        "documentId": version["documentId"], "sourceVersionId": version["versionId"],
        "caseKey": "coupon-max-discount", "question": QUESTION, "ruleKey": RULE,
        "expectedStatus": "ANSWERED", "expectedAmount": value, "expectedUnit": "CNY",
    })
    return api.request("POST", path + "/submit"), rule, case


def published_answer(api, project, version, expected):
    answer = ask(api, QUESTION, project, asOf=AS_OF, ruleKey=RULE)
    assert answer["status"] == "ANSWERED" and answer["ruleFact"]["amount"] == expected, answer["status"]
    assert any(cite["versionId"] == version["versionId"] for cite in answer["citations"])
    return answer


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("--pack", type=Path, default=PACK)
    args = parser.parse_args()
    pack = args.pack.resolve()
    documents = {row["doc_id"]: row for row in read_json(pack / "02_ingest/document-index.json")["documents"]}
    accounts = clients(timeout=120)
    owner, reader = accounts["demo-owner"], accounts["demo-analyst"]
    project = "CZ-LOOP-" + uuid4().hex[:6].upper()
    owner.request("POST", "/projects", {"projectKey": project, "displayName": "澄舟 · 星桥发布回归"}, status=201)
    owner.request("PUT", f"/projects/{project}/members/demo-analyst", {"role": "VIEWER", "enabled": True})
    older, old_rule, old_case = prepare(owner, pack, documents["ORI-R1"], project, 30)
    owner.request("POST", version_path(older) + "/publish", {
        "expectedRevision": revision(owner), "effectiveFrom": documents["ORI-R1"]["effective_from"],
        "ruleVersionIds": [old_rule["ruleVersionId"]],
    })
    before = published_answer(reader, project, older, 30)
    print("Before: 30 CNY", flush=True)
    feedback = reader.request("POST", f'/agent/tasks/{before["taskId"]}/feedback', {
        "answerVersion": before["stateVersion"], "category": "STALE_KNOWLEDGE",
        "evidenceId": before["citations"][0]["evidenceId"], "comment": "11 月 23 日变更单已经调整新领券的最高抵扣额。",
    }, headers={"Idempotency-Key": str(uuid4())})
    newer, new_rule, new_case = prepare(owner, pack, documents["ORI-R2"], project, 45, older)
    assert newer["versionNo"] == 2 and newer["previousVersionId"] == older["versionId"]
    assert published_answer(reader, project, older, 30)["publicationRevision"] == before["publicationRevision"]
    published = owner.request("POST", version_path(newer) + "/publish", {
        "expectedRevision": revision(owner), "effectiveFrom": documents["ORI-R2"]["effective_from"],
        "ruleVersionIds": [new_rule["ruleVersionId"]], "feedbackIds": [feedback["id"]],
    })
    after = published_answer(reader, project, newer, 45)
    print("After: 45 CNY", flush=True)
    resolved = next(row for row in owner.get("/agent/feedback", projectKey=project) if row["id"] == feedback["id"])
    assert resolved["resolvedRevision"] == published["revision"]
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        runs = owner.get("/evaluation/regressions", projectKey=project, publicationRevision=published["revision"])
        if len(runs) == 2 and all(row["status"] in ("PASSED", "FAILED", "ERROR") for row in runs):
            break
        time.sleep(0.75)
    else:
        raise RuntimeError("Timed out waiting for the two publication regression runs.")
    assert all(row["status"] == "PASSED" for row in runs), [(r["phase"], r["status"]) for r in runs]
    assert {row["phase"]: row["snapshotRevision"] for row in runs} == {
        "BEFORE": before["publicationRevision"], "AFTER": published["revision"],
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    write_json(args.report, {
        "project": project, "question": QUESTION, "asOf": AS_OF, "source_ids": ["ORI-R1", "ORI-R2"],
        "before": before, "after": after, "feedback": resolved, "publication": published,
        "cases": [old_case, new_case], "runs": runs,
    })
    print("Both publication regressions passed.", flush=True)


if __name__ == "__main__":
    main()
