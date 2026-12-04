
"""Score the live Chengzhou run, keeping native responses and grader evidence separate."""
import argparse
from collections import Counter
import json
from pathlib import Path
from statistics import median
import sys

from evaluate_chengzhou import PACK, read_json, read_jsonl, write_json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report_dir",type=Path)
    parser.add_argument("--pack",type=lambda p:Path(p).resolve(),default=PACK)
    args = parser.parse_args()
    sys.path.insert(0,str(args.pack/"05_tools"))
    from fixture_io import EXPECTED, QUESTIONS
    from score import load_pairs, run

    report_dir = args.report_dir
    run_info = read_json(report_dir/"run-summary.json")
    raw = read_jsonl(report_dir/"answers-native.jsonl")
    responses = read_jsonl(report_dir/"responses.jsonl")
    split = None if run_info["split"] == "all" else run_info["split"]
    chosen = run_info.get("case_ids")
    expected = {key:value for key,value in load_pairs(split) if not chosen or key[0] in chosen}
    assert EXPECTED.is_file() and QUESTIONS.is_file()
    keys = [(a["case_id"],a["turn_id"]) for a in responses]
    if len(keys) != len(set(keys)) or set(keys) != set(expected) or len(raw) != len(keys):
        raise ValueError("The live run must account for all expected turns exactly once.")
    if any(a["normalized"] != b for a,b in zip(raw,responses,strict=True)):
        raise ValueError("A normalized row is not linked to the same native response.")
    unavailable = [a for a in responses if a["status"] == "unavailable"]
    result = run([a for a in responses if a["status"] != "unavailable"],expected)
    result["native_turns_attempted"] = len(responses)
    result["native_unavailable_turns"] = [dict(case_id=a["case_id"],turn_id=a["turn_id"]) for a in unavailable]
    result["timing_ms"] = {"median":round(median(r["elapsed_ms"] for r in raw)),
        "max":max(r["elapsed_ms"] for r in raw)}
    result["http_statuses"] = dict(Counter(r["http_status"] for r in raw))
    result["native_statuses"] = run_info["status_counts"]
    result["explicit_access_probes"] = run_info["access_probes"]
    write_json(report_dir/"score.json",result)
    retest_file = report_dir/"project-selected-retest.json"
    if retest_file.is_file():
        retest = read_json(retest_file)
        selected = {(row["case_id"],"T1") for row in retest}
        subset = {key:value for key,value in expected.items() if key in selected}
        rows = [dict(case_id=row["case_id"],turn_id="T1",status=row["status"],answer=row["answer"],
                     citations=row["citations"]) for row in retest if row["status"] != "unavailable"]
        diagnostic = run(rows,subset)
        before = {row["case_id"]:row["native_response"].get("publicationRevision")
                  for row in raw if row["turn_id"] == "T1"}
        revisions = []
        for row in retest:
            case_id = row["case_id"]
            native = row["native_response"] or {}
            answer = native.get("answer") if row["mode"] == "resume_same_task" else native
            after = answer.get("publicationRevision") if isinstance(answer,dict) else None
            revisions.append(dict(case_id=case_id,original=before[case_id],retest=after))
        diagnostic["publication_revisions"] = revisions
        diagnostic["revision_changes"] = sum(row["original"] != row["retest"] for row in revisions)
        write_json(report_dir/"project-selected-retest-score.json",diagnostic)
    print(json.dumps({k:v for k,v in result.items() if k not in {"turns","by_category"}},ensure_ascii=False,indent=2))


if __name__ == "__main__":
    main()

