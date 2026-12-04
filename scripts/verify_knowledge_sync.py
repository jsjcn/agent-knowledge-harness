"""Exercise directory sync through the running Harness and record the RAG results."""

import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import tempfile
import time
from uuid import uuid4

from import_knowledge_corpus import clients, expect, version_path, wait_for_index
from sync_knowledge_directory import DirectorySync, Source


def until(operation, description, timeout=90):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = operation()
        if result:
            return result
        time.sleep(0.35)
    raise RuntimeError("Timed out: " + description)


def snapshot_now():
    return datetime.now(timezone.utc).isoformat(timespec="microseconds")


def find_document(api, project, title):
    listing = api.get("/documents", projectKey=project, size=50)
    return next((item for item in listing["items"] if item["title"] == title), None)


def active_version(api, project, title):
    item = find_document(api, project, title)
    if item and item["knowledgeStatus"] == "ACTIVE":
        return item
    return None


def ask(api, project, question, as_of=None):
    body = {"projectKey": project, "question": question}
    if as_of:
        body["asOf"] = as_of
    result = api.request("POST", "/agent/ask", body)
    return {
        "taskId": result["taskId"], "status": result["status"], "answer": result["answer"],
        "asOf": result["asOf"], "publicationRevision": result["publicationRevision"],
        "versions": [citation["versionId"] for citation in result["citations"]],
    }


def check_answer(answer, minutes, version):
    expect(answer["status"] == "ANSWERED" and str(minutes) in answer["answer"], f"answer gives {minutes} minutes")
    expect(version["versionId"] in answer["versions"], "answer cites the expected version")


def search_versions(api, project, query, as_of=None, mode="KEYWORD"):
    result = api.get("/knowledge/search", query=query, projectKey=project, asOf=as_of, mode=mode, limit=30)
    return {item["evidence"]["versionId"] for item in result["hits"]}


def register_case(api, version, case_key, question, minutes):
    api.request("POST", "/evaluation/cases", {
        "documentId": version["documentId"], "sourceVersionId": version["versionId"],
        "caseKey": case_key, "question": question, "expectedStatus": "ANSWERED",
        "requiredClaims": [f"调度回执保留 {minutes} 分钟"],
    })


class LostUploadResponse:
    def __init__(self, api):
        self.api = api
        self.lost = False

    def request(self, method, path, *args, **kwargs):
        result = self.api.request(method, path, *args, **kwargs)
        if not self.lost and method == "POST" and path == "/documents":
            self.lost = True
            raise ConnectionError("simulated interruption after the server accepted the upload")
        return result

    def get(self, *args, **kwargs):
        return self.api.get(*args, **kwargs)


def verify(project):
    api = clients(timeout=120)["demo-owner"]
    if not any(item["projectKey"] == project for item in api.get("/projects")):
        api.request("POST", "/projects", {"projectKey": project, "displayName": "RAG 知识同步演练"}, status=201)
    marker = "DS" + uuid4().hex[:8]
    case_key = marker.lower()
    title = "调度回执同步演练 " + marker
    question = f"在编号 {marker} 的调度台演练中，回执保留多少分钟？"
    checks = []

    with tempfile.TemporaryDirectory(prefix="rag-directory-sync-") as temporary:
        base = Path(temporary)
        root = base / "reference"
        root.mkdir()
        file = root / (title + ".md")
        state = base / "sync.sqlite3"
        source = Source("reference-" + marker, root, project, "APPROVED_REFERENCE", True)
        worker = DirectorySync(api, source, state)

        def write_version(minutes):
            file.write_text(f"# {title}\n\n编号 {marker} 的调度台演练中，调度回执保留 {minutes} 分钟。\n",
                            encoding="utf-8")

        write_version(32)
        worker.scan()
        initial = find_document(api, project, title)
        expect(initial["reviewStatus"] == "DRAFT", "new file creates a staged version")
        wait_for_index(api, version_path(initial))
        worker.scan()
        old = active_version(api, project, title)
        expect(old and old["versionNo"] == 1, "ready reference automatically publishes")
        checks.append("new file reaches active version without a manual upload")
        old_time = snapshot_now()
        before = ask(api, project, question)
        check_answer(before, 32, old)
        register_case(api, old, case_key, question, 32)

        worker = DirectorySync(api, source, state)
        worker.scan()
        worker.scan()
        versions_url = f'/documents/{old["documentId"]}/versions'
        expect(len(api.get(versions_url)) == 1, "unchanged file and a resumed worker do not create versions")
        checks.append("unchanged SHA-256 stays idempotent across worker reopen")

        write_version(47)
        worker.scan()
        history = api.get(versions_url)
        new = next(item for item in history if item["versionNo"] == 2)
        expect(new["documentId"] == old["documentId"], "edit changes the version of the same document")
        expect(search_versions(api, project, marker) == {old["versionId"]}, "old version is served while replacement is staged")
        wait_for_index(api, version_path(new))
        register_case(api, new, case_key, question, 47)
        worker.scan()
        expect(active_version(api, project, title)["versionId"] == new["versionId"], "replacement becomes active")
        after = ask(api, project, question)
        check_answer(after, 47, new)
        historical = ask(api, project, question, old_time)
        check_answer(historical, 32, old)
        checks.append("before switch serves v1, after switch serves v2, historical query still serves v1")

        def finished_runs():
            rows = api.get("/evaluation/regressions", projectKey=project, publicationRevision=after["publicationRevision"])
            matching = [item for item in rows if item["caseKey"] == case_key]
            return matching if len(matching) == 2 and all(
                item["status"] in ("PASSED", "FAILED", "ERROR") for item in matching) else None

        regressions = until(finished_runs, "revision comparison")
        expect({row["phase"] for row in regressions} == {"BEFORE", "AFTER"}, "both revision phases are evaluated")
        expect(all(row["status"] == "PASSED" for row in regressions), str(regressions))
        checks.append("registered before/after answer and citation checks both pass")

        temporarily_unmounted = base / "unavailable"
        root.rename(temporarily_unmounted)
        try:
            try:
                worker.scan()
            except OSError:
                pass
            else:
                raise AssertionError("A missing source directory must defer the scan")
        finally:
            temporarily_unmounted.rename(root)
        expect(search_versions(api, project, marker) == {new["versionId"]}, "an unavailable directory does not archive files")
        checks.append("missing directory leaves current knowledge available")

        file.unlink()
        worker.scan()
        expect(search_versions(api, project, marker) == {new["versionId"]}, "one missing scan does not archive")
        worker.scan()
        for mode in ("KEYWORD", "VECTOR", "HYBRID"):
            expect(new["versionId"] not in search_versions(api, project, marker, mode=mode), f"archive applies to {mode}")
        expect(search_versions(api, project, marker, old_time) == {old["versionId"]}, "old version remains historically available")
        checks.append("confirmed removal excludes current keyword, vector and hybrid retrieval")

        write_version(47)
        worker.scan()
        restored = next(item for item in api.get(versions_url) if item["versionNo"] == 3)
        wait_for_index(api, version_path(restored))
        worker.scan()
        expect(active_version(api, project, title)["versionId"] == restored["versionId"],
               "bringing back a removed file restores the same document")
        file.unlink()
        worker.scan()
        worker.scan()
        checks.append("same-content file restored after archive has a new version under the same document")

        policy_root = base / "policy"
        policy_root.mkdir()
        policy_title = "正式资料演练 " + marker
        policy_file = policy_root / (policy_title + ".md")
        policy_source = Source("policy-" + marker, policy_root, project, "OFFICIAL_POLICY", False)
        interrupted = LostUploadResponse(api)
        policy_file.write_text(f"# {policy_title}\n\n正式资料演练原文。\n", encoding="utf-8")
        DirectorySync(interrupted, policy_source, state).scan()
        expect(interrupted.lost, "upload response fault was reached")
        first_policy = find_document(api, project, policy_title)
        policy_file.write_text(f"# {policy_title}\n\n正式资料演练修订。\n", encoding="utf-8")
        policy = DirectorySync(api, policy_source, state)
        policy.scan()
        policy_versions = api.get(f'/documents/{first_policy["documentId"]}/versions')
        latest_policy = next(item for item in policy_versions if item["versionNo"] == 2)
        wait_for_index(api, version_path(latest_policy))
        policy.scan()
        policy_view = api.get(version_path(latest_policy))["version"]
        expect(policy_view["reviewStatus"] == "PENDING", "formal material waits for the project owner")
        expect(latest_policy["versionId"] not in search_versions(api, project, marker, mode="HYBRID"),
               "unapproved formal update is outside regular retrieval")
        expect(len(policy_versions) == 2, "lost reply and intervening edit stay on one document")
        checks.append("interrupted upload resumes idempotently, official update waits for review")

    return {
        "verifiedAt": datetime.now().astimezone().isoformat(timespec="seconds"),
        "project": project, "sourceMarker": marker, "documentId": old["documentId"], "checks": checks,
        "before": before, "after": after, "historical": historical,
        "regressions": [{"phase": row["phase"], "status": row["status"], "expectedVersionId": row["expectedVersionId"]}
                        for row in regressions],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", default="rag-sync-demo")
    parser.add_argument("--output", type=Path)
    options = parser.parse_args()
    report = verify(options.project)
    if options.output:
        options.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Passed {len(report['checks'])} directory sync checks.")


if __name__ == "__main__":
    main()
