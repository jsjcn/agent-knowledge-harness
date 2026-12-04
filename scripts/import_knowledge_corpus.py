"""Import and verify the public-source corpus against the local knowledge API."""

import argparse
import base64
import http.client
import json
import os
import time
from contextlib import closing
from pathlib import Path
from urllib.parse import urlencode
from uuid import uuid4


ROOT = Path(__file__).resolve().parent.parent
CORPUS = ROOT / "data" / "public-knowledge-corpus.json"
USERS = {
    "demo-owner": "DEMO_OWNER_PASSWORD",
    "demo-analyst": "DEMO_ANALYST_PASSWORD",
    "demo-other": "DEMO_OTHER_PASSWORD",
}


class LocalApi:
    def __init__(self, port, username, password, timeout, host="127.0.0.1"):
        self.host = host
        self.port = port
        self.timeout = timeout
        basic = base64.b64encode(f"{username}:{password}".encode()).decode("ascii")
        self.authorization = f"Basic {basic}"

    def request(self, method, path, body=None, *, headers=None, status=200, raw=False, with_status=False):
        request_headers = {"Authorization": self.authorization, **(headers or {})}
        if isinstance(body, dict):
            body = json.dumps(body, ensure_ascii=False).encode("utf-8")
            request_headers["Content-Type"] = "application/json"

        with closing(http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)) as connection:
            connection.request(method, "/api" + path, body, request_headers)
            response = connection.getresponse()
            content = response.read()
            if status is not None and response.status != status:
                detail = content.decode("utf-8", errors="replace")[:400]
                raise RuntimeError(f"{method} {path}: expected HTTP {status}, got {response.status}. {detail}")
        result = content.decode("utf-8") if raw else (json.loads(content) if content else None)
        return (response.status, result) if with_status else result

    def get(self, path, *, status=200, raw=False, with_status=False, **query):
        parameters = {key: value for key, value in query.items() if value is not None}
        suffix = "?" + urlencode(parameters) if parameters else ""
        return self.request("GET", path + suffix, status=status, raw=raw, with_status=with_status)


def local_config(*keys):
    config = {}
    env_file = ROOT / ".env"
    if env_file.is_file():
        with env_file.open(encoding="utf-8-sig") as stream:
            for line in stream:
                stripped = line.strip()
                if not stripped.startswith("#") and "=" in stripped:
                    key, value = stripped.split("=", 1)
                    if key in keys:
                        config[key] = value.strip().strip('"').strip("'")
    for key in keys:
        if key in os.environ:
            config[key] = os.environ[key]
    return config


def clients(timeout=20):
    config = local_config("APP_PORT", *USERS.values())
    port = int(config.get("APP_PORT", "18085"))
    missing = [key for key in USERS.values() if not config.get(key)]
    if missing:
        raise RuntimeError("Configure local demo credentials in .env: " + ", ".join(missing))
    return {user: LocalApi(port, user, config[key], timeout) for user, key in USERS.items()}


def markdown(corpus, document):
    if document.get("sourceRole"):
        return ("\n\n".join(["# " + document["title"], *document["paragraphs"]]) + "\n").encode("utf-8")
    sections = [
        "# " + document["title"],
        corpus["spaces"][document["space"]] + "。一手公开资料中文摘要。",
        "资料类型 " + document["sourceKind"] + "。",
        f'原始出处 {document["publisher"]} · {document["source"]}',
        "原文定位 " + document["sourceSection"] + "。核验日期 " + corpus["verifiedOn"] + "。",
    ]
    if original_date := document.get("originalDate"):
        sections.append(original_date["label"] + " " + original_date["value"] + "。")
    sections.extend(document["paragraphs"])
    return ("\n\n".join(sections) + "\n").encode("utf-8")


def upload(api, corpus, document, document_id=None):
    fields = {"title": document["title"], "authority": document.get("authority", "APPROVED_REFERENCE")}
    if document_id:
        fields["documentId"] = document_id
    if document.get("sourceRole"):
        fields.update(sourceUrl=document["source"], sourceLocator=document["sourceSection"], sourceRole=document["sourceRole"])
    if document["space"] != "GLOBAL":
        fields["projectKey"] = document["space"]

    return upload_file(api, fields, document["id"] + ".md", markdown(corpus, document),
                       corpus["id"] + ":" + document["id"], content_type="text/markdown; charset=utf-8")


def upload_file(api, fields, filename, content, upload_key, *, content_type="application/octet-stream"):
    boundary = "harness-" + uuid4().hex
    filename = filename.replace("\\", "_").replace('"', "_").replace("\r", "_").replace("\n", "_")
    parts = []
    for name, value in fields.items():
        parts.append((f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"'
                      f"\r\n\r\n{value}\r\n").encode("utf-8"))
    parts.extend((
        (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"'
         f"\r\nContent-Type: {content_type}\r\n\r\n").encode("utf-8"),
        content,
        f"\r\n--{boundary}--\r\n".encode("ascii"),
    ))
    return api.request("POST", "/documents", b"".join(parts), status=202, headers={
        "Content-Type": "multipart/form-data; boundary=" + boundary,
        "Idempotency-Key": upload_key,
    })


def version_path(version):
    return "/documents/{documentId}/versions/{versionId}".format_map(version)


def wait_for_index(api, path):
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        detail = api.get(path)
        state = detail["version"]["ingestStatus"]
        if state == "READY":
            return detail
        if state == "FAILED":
            raise RuntimeError(f"Indexing failed for {detail['version']['title']}: {detail['version']['errorCode']}")
        time.sleep(0.4)
    raise RuntimeError("Indexing timed out: " + path)


def expect(condition, description):
    if not condition:
        raise RuntimeError("Verification failed: " + description)


def import_document(api, corpus, document):
    path = version_path(upload(api, corpus, document))
    version = wait_for_index(api, path)["version"]
    status = version["reviewStatus"]
    if status == "DRAFT":
        version = api.request("POST", path + "/submit")
        status = version["reviewStatus"]

    if status == "PENDING":
        api.request("POST", path + "/publish", {
            "expectedRevision": api.get("/knowledge/revision")["revision"],
            "effectiveFrom": corpus["verifiedOn"],
            "ruleVersionIds": [],
        })
        status = "APPROVED"
    else:
        expect(status == "APPROVED", document["id"] + " publishable review status")

    print(f'{document["space"]:6} {status:8} {document["id"]}', flush=True)
    return version


def search_evidence(api, query, project, as_of, **options):
    response = api.get("/knowledge/search", projectKey=project, query=query, asOf=as_of, limit=30, **options)
    return [hit["evidence"] for hit in response["hits"]]


def verify_documents(owner, corpus, documents):
    counts = {space: 0 for space in corpus["spaces"]}
    for item in corpus["documents"]:
        version = documents[item["id"]]
        project = None if item["space"] == "GLOBAL" else item["space"]
        content = owner.get(version_path(version) + "/file", raw=True)
        expect(content == markdown(corpus, item).decode("utf-8"), item["id"] + " stored source summary")
        evidence = search_evidence(owner, item["title"], project, corpus["verifiedOn"])
        expect(any(hit["versionId"] == version["versionId"] and (hit["metadata"] or {}).get("url") == item["source"]
                   for hit in evidence), item["id"] + " searchable public source")
        counts[item["space"]] += 1
    print("Verified document sources: " + ", ".join(f"{scope}={count}" for scope, count in counts.items()), flush=True)


def verify_growth(corpus, documents, accounts):
    owner, reader_a, reader_b = (accounts[name] for name in ("demo-owner", "demo-analyst", "demo-other"))
    snapshot = corpus["verifiedOn"]
    for api, project, opposite, hidden_id, query in (
        (reader_a, "A", "B", "growth-image-help", "添加图片"),
        (reader_b, "B", "A", "growth-link-help", "添加链接"),
    ):
        api.get("/knowledge/search", projectKey=opposite, query=query, asOf=snapshot, status=404)
        api.get(version_path(documents[hidden_id]) + "/file", status=404)
        scoped = search_evidence(api, query, project, snapshot)
        expect(scoped and all(hit["projectKey"] in (None, project) for hit in scoped), project + " scoped evidence")
    unscoped = search_evidence(owner, "添加链接 添加图片", None, snapshot)
    expect(unscoped and all(hit["projectKey"] is None for hit in unscoped), "unscoped query is GLOBAL only")
    print("PASS shared visibility and bidirectional project isolation.", flush=True)

    for key, marker in (("growth-image-first-pilot-plan", "上线前计划"), ("growth-image-project", "40% 移动端账户")):
        expect(any(hit["versionId"] == documents[key]["versionId"] and marker in hit["content"]
                   for hit in search_evidence(reader_b, marker, "B", snapshot)), key + " dated evidence")
    image_scope = search_evidence(reader_b, "整篇无图与章节无图规则", "B", snapshot, mode="VECTOR")
    expect(any(hit["versionId"] == documents["growth-image-help"]["versionId"] for hit in image_scope),
           "vector retrieval for the image eligibility guide")
    print("PASS vector retrieval and separately sourced planned and actual pilot records.", flush=True)


def label_demo_projects(owner, corpus):
    for project in owner.get("/projects"):
        key = project["projectKey"]
        if key in corpus["spaces"] and project["displayName"] == f"示例项目 {key}":
            owner.request("PATCH", "/projects/" + key, {"displayName": corpus["spaces"][key]})


def import_corpus(owner, corpus, *, create_projects=False):
    project_keys = set(corpus["spaces"])
    documents = corpus["documents"]
    expect(documents and len({item["id"] for item in documents}) == len(documents), "unique, nonempty document IDs")
    expect({item["space"] for item in documents}.issubset(project_keys), "every document declares a known scope")
    visible = {item["projectKey"] or "GLOBAL": item for item in owner.get("/projects")}
    for key in sorted(project_keys - visible.keys()):
        if create_projects and key != "GLOBAL":
            visible[key] = owner.request("POST", "/projects", {"projectKey": key, "displayName": corpus["spaces"][key]}, status=201)
    missing = sorted(key for key in project_keys if not visible.get(key, {}).get("canPublish"))
    expect(not missing, "publishing access required for: " + ", ".join(missing))
    versions = {item["id"]: import_document(owner, corpus, item) for item in documents}
    verify_documents(owner, corpus, versions)
    return versions


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--corpus", type=Path, default=CORPUS)
    parser.add_argument("--create-projects", action="store_true", help="Create missing project spaces named by the manifest.")
    args = parser.parse_args()
    with args.corpus.open(encoding="utf-8") as stream:
        corpus = json.load(stream)
    accounts = clients()
    owner = accounts["demo-owner"]
    if corpus["id"] in {"wikimedia-growth-public-v1", "wikimedia-growth-project-context-v1"}:
        label_demo_projects(owner, corpus)
    versions = import_corpus(owner, corpus, create_projects=args.create_projects)
    if corpus["id"] == "wikimedia-growth-public-v1":
        verify_growth(corpus, versions, accounts)
    print(f"Corpus imported: {len(set(v['documentId'] for v in versions.values()))} documents, "
          f"{len(versions)} versions. Knowledge revision {owner.get('/knowledge/revision')['revision']}.")


if __name__ == "__main__":
    main()
