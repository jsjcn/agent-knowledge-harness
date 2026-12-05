"""Run the direct-chat baseline on the Chengzhou fixture and score each turn."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
import time

from evaluate_chengzhou import PACK, read_json, read_jsonl, write_json
from evaluate_final import DIRECT_PROMPT, Model


STATUSES = {
    "ANSWERED": "answer",
    "PARTIAL": "partial",
    "INSUFFICIENT": "insufficient",
    "WAITING_CLARIFICATION": "clarify",
    "CONFLICT": "conflict",
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("--pack", type=Path, default=PACK)
    parser.add_argument("--jobs", type=int, default=2)
    args = parser.parse_args()
    pack = args.pack.resolve()
    questions = read_jsonl(pack / "03_questions/questions.jsonl")
    snapshots = {row["snapshot_id"]: row["observed_at"]
                 for row in read_json(pack / "02_ingest/snapshots.json")["snapshots"]}
    model = Model()

    def answer_case(case):
        history = []
        rows = []
        for turn in case["turns"]:
            question = turn["question"]
            started = time.monotonic()
            response = model.generate(DIRECT_PROMPT, {
                "question": question,
                "scope": turn.get("scope_hint"),
                "asOf": turn.get("as_of") or snapshots[case["snapshot_id"]],
                "previousUserQuestions": history,
            })
            rows.append({
                "case_id": case["case_id"], "turn_id": turn["turn_id"], "answer": response["answer"],
                "status": STATUSES.get(response["status"], "unavailable"), "citations": [],
                "native_status": response["status"], "elapsed_ms": round((time.monotonic() - started) * 1000),
            })
            history.append(question)
        print(case["case_id"], " ".join(row["status"] for row in rows), flush=True)
        return rows

    with ThreadPoolExecutor(max_workers=args.jobs) as executor:
        rows = [row for group in executor.map(answer_case, questions) for row in group]
    sys.path.insert(0, str(pack / "05_tools"))
    from score import load_pairs, run

    scored = run([row for row in rows if row["status"] != "unavailable"], dict(load_pairs(None)))
    args.report.parent.mkdir(parents=True, exist_ok=True)
    write_json(args.report, {"model": model.name, "prompt": DIRECT_PROMPT, "cases": len(questions),
                             "attempted_turns": len(rows), "score": scored, "responses": rows})


if __name__ == "__main__":
    main()
