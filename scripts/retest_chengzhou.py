
"""Repeat selected live cases after choosing a project, as a user can in the workbench."""
import argparse
from pathlib import Path
import time
from uuid import uuid4

from evaluate_chengzhou import (
    LocalApi, PACK, STATUS, mapped_references, payload_for, read_json, read_jsonl, write_json,
)
from import_knowledge_corpus import clients

SCOPED = {
    "Q005":"orion", "Q006":"orion", "Q008":"orion",
    "Q016":"harbor", "Q018":"harbor", "Q057":"harbor", "Q073":"harbor",
    "Q024":"canopy", "Q025":"canopy", "Q026":"canopy", "Q027":"canopy",
    "Q063":"staff",
}
BOUNDARIES = (
    ("coupon-before-v2", "orion", "2026-11-23T09:59:00+08:00", "会员券",
     "ORI-R1", ("ORI-R2","ORI-R3")),
    ("coupon-v2-start", "orion", "2026-11-23T10:00:00+08:00", "会员券",
     "ORI-R2", ("ORI-R1","ORI-R3")),
    ("coupon-before-rollback", "orion", "2026-11-27T15:59:00+08:00", "会员券",
     "ORI-R2", ("ORI-R1","ORI-R3")),
    ("coupon-after-rollback", "orion", "2026-11-27T16:00:00+08:00", "会员券",
     "ORI-R3", ("ORI-R1","ORI-R2")),
    ("settlement-before-cutoff-change", "canopy", "2026-11-25T08:59:00+08:00", "标准线",
     "CNP-R1", ("CNP-R2",)),
    ("settlement-cutoff-change", "canopy", "2026-11-25T09:00:00+08:00", "标准线",
     "CNP-R2", ("CNP-R1",)),
)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report_dir",type=Path)
    parser.add_argument("--credentials",type=Path,required=True)
    parser.add_argument("--checks-only",action="store_true")
    args = parser.parse_args()
    root = args.report_dir
    spaces = read_json(root/"spaces.json")["spaces"]
    credentials = read_json(args.credentials)["personas"]
    owner = clients(timeout=110)["demo-owner"]
    accounts = {key:LocalApi(owner.port, row["username"],row["password"],owner.timeout)
                for key,row in credentials.items()}
    imports = {row["fixture_id"]:row for row in read_jsonl(root/"imported-documents.jsonl")}
    ref_docs = read_json(PACK/"02_ingest/document-index.json")["documents"]
    anchors = {imports[doc["doc_id"]]["version_id"]:(doc,payload_for(PACK,doc)[2]) for doc in ref_docs}
    cases = {c["case_id"]:c for c in read_jsonl(PACK/"03_questions/questions.jsonl")}
    snapshots = {s["snapshot_id"]:s for s in read_json(PACK/"02_ingest/snapshots.json")["snapshots"]}
    first = {r["case_id"]:r for r in read_jsonl(root/"answers-native.jsonl") if r["turn_id"]=="T1"}

    evidence_probes = []
    for label, group, sample_time, query, should_hit, should_exclude in BOUNDARIES:
        response = owner.get("/knowledge/search", projectKey=spaces[group], query=query,
                             asOf=sample_time,limit=30)
        seen = {hit["evidence"]["versionId"] for hit in response["hits"]}
        fixture_hits = sorted(i for i, row in imports.items() if row["version_id"] in seen)
        passed = should_hit in fixture_hits and not set(should_exclude).intersection(fixture_hits)
        evidence_probes.append({"name":label,"as_of":sample_time,"query":query,"hits":fixture_hits,"passed":passed})
        print(f"{label}: {'PASS' if passed else 'FAIL'}",flush=True)
    write_json(root/"effective-time-probes.json",evidence_probes)
    if args.checks_only:
        return

    rows = []
    for cid,group in SCOPED.items():
        if cid not in first:
            continue
        case = cases[cid]
        api = accounts[case["persona_id"]]
        earlier = first[cid]["native_response"]
        question = case["turns"][0]["question"]
        started = time.monotonic()
        if earlier.get("status") == "WAITING_CLARIFICATION" and earlier.get("options"):
            path = f'/agent/tasks/{earlier["taskId"]}/clarify'
            request = {"expectedVersion":earlier["stateVersion"],"projectKey":spaces[group]}
            code, native = api.request("POST",path,request,status=None,with_status=True,
                                       headers={"Idempotency-Key":f"czqa-ui-{uuid4().hex}"})
            answer = (native or {}).get("answer") if code == 200 else None
            mode = "resume_same_task"
        elif case["snapshot_id"] != "W1_NO_OCR":
            mode = "new_scoped_question"
            request = {"question":question,"projectKey":spaces[group],
                       "asOf":case["turns"][0].get("as_of",snapshots[case["snapshot_id"]]["observed_at"])}
            code,native = api.request("POST","/agent/ask",request,status=None,with_status=True)
            answer = native if code == 200 else None
        else:
            print(f"{cid}: the original OCR-outage task cannot be resumed at its frozen revision.",flush=True)
            continue
        events = api.get(answer["eventsUrl"].removeprefix("/api")) if answer and answer.get("eventsUrl") else []
        rows.append({"case_id":cid,"mode":mode,"request":request,"http_status":code,
            "duration_ms":round((time.monotonic()-started)*1000),"native_response":native,
            "status":STATUS.get(answer["status"],"unavailable") if answer else "unavailable",
            "answer":answer.get("answer","") if answer else "",
            "citations":mapped_references(answer,anchors) if answer else [],
            "events":events})
        write_json(root/"project-selected-retest.json",rows)
        print(f"{cid}: {rows[-1]['status']} ({mode})",flush=True)


if __name__ == "__main__":
    main()

