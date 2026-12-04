"""Verify intake and rule governance on an isolated demo instance with Pillow and PyMuPDF."""

import argparse
from collections import Counter
from contextlib import closing
from io import BytesIO
import http.client
from pathlib import Path
import time
from uuid import uuid4

from PIL import Image, ImageDraw, ImageFont
import pymupdf

from import_knowledge_corpus import clients, expect, search_evidence, version_path, wait_for_index


SOURCE = "https://kubernetes.io/docs/concepts/workloads/controllers/deployment/#revision-history-limit"
SOURCE_ZH = "https://kubernetes.io/zh-cn/docs/concepts/workloads/controllers/deployment/"
ARGO_SOURCE = "https://argo-cd.readthedocs.io/en/stable/#what-is-argo-cd"
ARGO_FACT = "Argo CD is a declarative, GitOps continuous delivery tool for Kubernetes."
LOCATOR = "Deployments / Revision History Limit"
SECTION = "Revision History Limit"
FIELD = "revisionHistoryLimit"
FACT = "By default, 10 old ReplicaSets will be kept"
EXPLANATION = "A Deployment's revision history is stored in the ReplicaSets it controls."
MARKDOWN = f"""# Kubernetes Deployment

## {SECTION}

{EXPLANATION}

| Field | Default |
| --- | --- |
| `.spec.{FIELD}` | 10 |

```yaml
spec:
  {FIELD}: 10
```
"""


def make_files(font_path):
    image = Image.new("RGB", (1280, 300), "white")
    cells = ImageDraw.Draw(image)
    face = ImageFont.truetype(font_path, 42)
    for index, text in enumerate(["Kubernetes Deployment", SECTION, FACT]):
        cells.text((45, 24 + 76 * index), text, font=face, fill="black")
    streams = {}
    for name in ("PNG", "JPEG"):
        with BytesIO() as stream:
            image.save(stream, format=name, dpi=(180, 180))
            streams[name] = stream.getvalue()
    with pymupdf.open() as document:
        page = document.new_page(width=640, height=150)
        page.insert_image(page.rect, stream=streams["PNG"])
        scan = document.tobytes()
        page = document.new_page(width=640, height=170)
        page.insert_text((30, 55), EXPLANATION, fontsize=14)
        mixed = document.tobytes()
    return streams["PNG"], streams["JPEG"], scan, mixed


def upload(api, name, contents, key, **fields):
    boundary = "intake-test-" + uuid4().hex
    parts = []
    for field, value in {"sourceUrl": SOURCE, "sourceLocator": LOCATOR, **fields}.items():
        parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{field}"\r\n\r\n{value}\r\n'.encode())
    parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n'
                 "\r\n".encode())
    parts.extend((contents, f"\r\n--{boundary}--\r\n".encode()))
    return api.request("POST", "/intakes", b"".join(parts), status=202,
                       headers={"Content-Type": f"multipart/form-data; boundary={boundary}", "Idempotency-Key": key})


def wait_for_review(api, path, expected="REVIEW"):
    deadline = time.monotonic() + 110
    while time.monotonic() < deadline:
        row = api.get(path)
        if row["status"] == expected:
            return row
        if row["status"] in ("FAILED", "FILED"):
            raise RuntimeError(f"{path}: {row['status']} {row.get('errorCode')}")
        time.sleep(0.65)
    raise RuntimeError(f"{path}: timed out waiting for {expected}")


def original(api, path):
    with closing(http.client.HTTPConnection("127.0.0.1", api.port, timeout=10)) as connection:
        connection.request("GET", "/api" + path + "/file", headers={"Authorization": api.authorization})
        response = connection.getresponse()
        expect(response.status == 200, "private original can be downloaded")
        return response.read()


def choice(project, authority, kind, document=None):
    return {"projectKey": project, "authority": authority, "sourceRole": kind,
            "documentId": document, "reason": "Verified against the original documentation."}


def publish(api, path, begins, rules, status=200):
    return api.request("POST", path + "/publish", {
        "expectedRevision": api.get("/knowledge/revision")["revision"],
        "effectiveFrom": begins,
        "ruleVersionIds": rules,
    }, status=status)


def check_ocr(block, width=None, height=None):
    anchor = block["anchor"]
    expect(anchor["extraction"] == "OCR", "OCR extraction method")
    expect(0 < anchor["confidence"] <= 100, "OCR confidence from word scores")
    region = anchor["region"]
    expect(0 <= region["x"] < region["x"] + region["width"] <= region["imageWidth"], "OCR horizontal region")
    expect(0 <= region["y"] < region["y"] + region["height"] <= region["imageHeight"], "OCR vertical region")
    if width is not None:
        expect((region["imageWidth"], region["imageHeight"]) == (width, height), "original image dimensions")


def check_chinese_ocr(api, font, suffix):
    image = Image.new("RGB", (1250, 225), "white")
    canvas = ImageDraw.Draw(image)
    face = ImageFont.truetype(font, 46)
    heading = "修订历史限制"
    canvas.text((32, 25), heading, font=face, fill="black")
    canvas.text((32, 105), "默认情况下，系统保留 10 个旧 ReplicaSet", font=face, fill="black")
    with BytesIO() as stream:
        image.save(stream, format="PNG", dpi=(180, 180))
        item = upload(api, "revision-history-zh.png", stream.getvalue(), suffix + "-zh", sourceUrl=SOURCE_ZH)
    row = wait_for_review(api, "/intakes/" + item["id"])
    for block in row["preview"]:
        check_ocr(block, 1250, 225)
    text = "".join("".join(block["content"].split()) for block in row["preview"])
    expect(heading in text and "保留10个" in text and "replicaset" in text.lower(),
           "Chinese headings, rule value, and Latin text in the same image")
    print("PASS  mixed Chinese and English OCR, key rule value and original region", flush=True)


def run(font, require_model, cjk_font=None):
    accounts = clients(timeout=65)
    owner, analyst, other = (accounts[name] for name in ("demo-owner", "demo-analyst", "demo-other"))
    expect(owner.get("/knowledge/revision")["revision"] == 0, "run this test on a fresh isolated demo database")
    suffix = uuid4().hex[:10]
    owner.request("PATCH", "/projects/A", {"displayName": "Kubernetes Deployment"})
    owner.request("PATCH", "/projects/B", {"displayName": "Argo CD"})
    source_key = "docs:kubernetes-deployment:" + suffix
    mapping = {"sourceKey": source_key, "trustedUploader": "demo-analyst", "projectKey": "A"}
    owner.request("PUT", "/projects/A/members/demo-analyst", {"role": "EDITOR", "enabled": True})
    owner.request("PUT", "/intakes/mappings", mapping)
    other.request("PUT", "/intakes/mappings", mapping, status=403)

    png, jpeg, scan, mixed = make_files(font)
    part = upload(analyst, "deployment.png", png, suffix + "-png", sourceKey=source_key, reviewer="demo-owner")
    path = "/intakes/" + part["id"]
    duplicate = upload(analyst, "deployment.png", png, suffix + "-png", sourceKey=source_key, reviewer="demo-owner")
    expect(duplicate["id"] == part["id"], "idempotent intake upload")
    other.get(path, status=404)
    other.get(path + "/file", status=404)
    expect(part["id"] not in [item["id"] for item in other.get("/intakes")], "private staged intake list")
    expect(original(owner, path) == png, "designated reviewer sees unmodified private original")
    preview = wait_for_review(owner, path)
    expect(preview["suggestion"]["projectKey"] == "A" and preview["suggestion"]["basis"] == "SOURCE_MAPPING", "trusted mapping")
    ocr = next(block for block in preview["preview"] if "10 old ReplicaSets" in block["content"])
    check_ocr(ocr, 1280, 300)
    expect(not search_evidence(owner, "ReplicaSets", "A", "2028-01-01"), "staging outside retrieval")
    analyst.request("POST", path + "/confirm", choice("B", "OFFICIAL_POLICY", "REFERENCE"), status=404)
    analyst.request("POST", path + "/confirm", choice(None, "OFFICIAL_POLICY", "REFERENCE"), status=400)
    print("PASS  private intake, explicit scope, trusted mapping, uploader/reviewer/other authorization", flush=True)

    decision = choice("A", "OFFICIAL_POLICY", "REFERENCE")
    filed = owner.request("POST", path + "/confirm", decision)
    expect(filed["status"] == "FILED" and filed["decidedBy"] == "demo-owner", "confirmed filing audit")
    expect(owner.request("POST", path + "/confirm", decision)["versionId"] == filed["versionId"], "idempotent confirmation")
    owner.request("POST", path + "/confirm", choice("GLOBAL", "OFFICIAL_POLICY", "REFERENCE"), status=409)
    v1 = version_path(filed)
    expect(wait_for_index(owner, v1)["version"]["reviewStatus"] == "DRAFT", "filing produces a draft")
    expect(not search_evidence(owner, "ReplicaSets", "A", "2028-01-01"), "draft excluded from retrieval")
    chunks = owner.get(v1 + "/chunks")
    chunk = next(chunk for chunk in chunks if "10 old ReplicaSets" in chunk["content"])
    expect(chunk["anchor"] == ocr["anchor"], "OCR anchor survives materialization and indexing")

    jpg_row = upload(other, "deployment.jpg", jpeg, suffix + "-jpg", sourceKey=source_key, reviewer="demo-owner")
    jpg_path = "/intakes/" + jpg_row["id"]
    jpg = wait_for_review(other, jpg_path)
    expect((jpg.get("suggestion") or {}).get("basis") != "SOURCE_MAPPING", "untrusted account cannot claim a source mapping")
    check_ocr(jpg["preview"][0], 1280, 300)
    expect(not jpg["destinations"], "viewer cannot file without a reviewer")
    expect({space["projectKey"] for space in owner.get(jpg_path)["destinations"]} == {None, "B"}, "reviewer can only use uploader-visible owner spaces")

    for label, data in [("scan", scan), ("mixed", mixed)]:
        item = upload(owner, label + ".pdf", data, suffix + "-" + label)
        row = wait_for_review(owner, "/intakes/" + item["id"])
        blocks = row["preview"]
        by_page = {block["anchor"]["pageNumber"]: block["anchor"]["extraction"] for block in blocks}
        expect(by_page == ({1: "OCR"} if label == "scan" else {1: "OCR", 2: "PDF_TEXT"}), "PDF page-specific extraction")
        check_ocr(next(block for block in blocks if "10 old ReplicaSets" in block["content"]))

    invalid = upload(owner, "broken.pdf", b"This is not a PDF.", suffix + "-bad")
    expect(wait_for_review(owner, "/intakes/" + invalid["id"], "FAILED")["errorCode"] == "INVALID_DOCUMENT", "bad file fails without indexing")
    print("PASS  original source bytes, PNG, JPEG, scanned PDF, mixed PDF, invalid input and OCR anchors", flush=True)
    if cjk_font:
        check_chinese_ocr(owner, cjk_font, suffix)

    md = upload(owner, "deployment.md", MARKDOWN.encode(), suffix + "-md")
    md_path = "/intakes/" + md["id"]
    data = wait_for_review(owner, md_path)
    sections = Counter(tuple(block["anchor"][field] for field in ("section", "lineStart", "lineEnd")) for block in data["preview"])
    heading = "Kubernetes Deployment / Revision History Limit"
    expect(sections[(heading, 7, 9)] == 1 and sections[(heading, 11, 14)] == 1, "Markdown table and fenced code line spans")
    expect(any("| `.spec.revisionHistoryLimit` | 10 |" in block["content"] for block in data["preview"]), "table keeps field and value together")
    if require_model:
        suggestion = data["suggestion"]
        expect(suggestion and suggestion["basis"] == "CONTENT" and suggestion["projectKey"] == "A", "real model routes by document content")
        expect(suggestion["evidence"] and all(1 <= i <= len(data["preview"]) for i in suggestion["evidence"]), "content suggestion maps to actual preview")
        argo = upload(owner, "argocd.md", f"# Argo CD\n\n{ARGO_FACT}\n".encode(), suffix + "-argo",
                      sourceUrl=ARGO_SOURCE, sourceLocator="What Is Argo CD?")
        argo_suggestion = wait_for_review(owner, "/intakes/" + argo["id"])["suggestion"]
        expect(argo_suggestion and argo_suggestion["basis"] == "CONTENT" and argo_suggestion["projectKey"] == "B",
               "same classifier routes the second project and distinguishes dependency from subject")
        ambiguous = upload(owner, "shared-context.md", (
            MARKDOWN + f"\n# Argo CD\n\n{ARGO_FACT}\n"
            "Both projects' documentation is quoted here for comparison.\n"
        ).encode(), suffix + "-ambiguous")
        ambiguous_path = "/intakes/" + ambiguous["id"]
        expect(wait_for_review(owner, ambiguous_path)["suggestion"] is None, "mixed project content stays unassigned")
    print("PASS  Markdown heading, table, code spans" + (", semantic routing and ambiguous content" if require_model else ""), flush=True)

    key = "intake_revision_history_limit"
    endpoint = "/knowledge/rules/" + key
    rule = {"ruleKey": key, "amount": 10, "unit": "REPLICASET", "sourceChunkId": chunk["chunkId"]}
    r1 = owner.request("POST", v1 + "/rules", rule)["ruleVersionId"]
    owner.request("POST", v1 + "/submit")
    owner.get(endpoint, projectKey="A", asOf="2028-01-01", status=404)
    publish(owner, v1, "2028-01-01", [r1])
    owner.get(endpoint, projectKey="A", asOf="2027-12-31", status=404)
    first = analyst.get(endpoint, projectKey="A", asOf="2028-01-01")
    expect(first["amount"] == 10 and first["evidence"]["anchor"] == ocr["anchor"]
           and first["evidence"]["metadata"]["url"] == SOURCE, "published rule, original source and OCR anchor")
    other.get(endpoint, projectKey="A", asOf="2028-01-01", status=404)
    other.get(v1 + "/file", status=404)
    expect(not search_evidence(other, "ReplicaSets", "B", "2028-01-01"), "other project's retrieval excludes A")

    next_version = owner.request("POST", md_path + "/confirm", choice("A", "OFFICIAL_POLICY", "REFERENCE", filed["documentId"]))
    v2 = version_path(next_version)
    version = wait_for_index(owner, v2)["version"]
    expect(version["versionNo"] == 2 and version["previousVersionId"] == filed["versionId"], "confirmed update uses same document lifecycle")
    table = next(chunk for chunk in owner.get(v2 + "/chunks") if chunk["anchor"]["lineStart"] == 7)
    r2 = owner.request("POST", v2 + "/rules", {**rule, "sourceChunkId": table["chunkId"]})["ruleVersionId"]
    owner.request("POST", v2 + "/submit")
    publish(owner, v2, "2029-01-01", [r2])
    historical = analyst.get(endpoint, projectKey="A", asOf="2028-12-31")
    effective = analyst.get(endpoint, projectKey="A", asOf="2029-01-01")
    expect(historical["evidence"]["versionId"] == filed["versionId"] and effective["evidence"]["versionId"] == next_version["versionId"],
           "approved future rule activates only on its effective date and preserves historical version")

    proposal = upload(owner, "decision-source.md", MARKDOWN.encode(), suffix + "-proposal")
    p_path = "/intakes/" + proposal["id"]
    wait_for_review(owner, p_path)
    p_version = owner.request("POST", p_path + "/confirm", choice("A", "OFFICIAL_POLICY", "PROPOSAL"))
    p_draft = version_path(p_version)
    wait_for_index(owner, p_draft)
    p_chunk = owner.get(p_draft + "/chunks")[0]["chunkId"]
    p_rule = owner.request("POST", p_draft + "/rules", {**rule, "sourceChunkId": p_chunk})["ruleVersionId"]
    owner.request("POST", p_draft + "/submit")
    publish(owner, p_draft, "2029-01-01", [p_rule], status=409)
    publish(owner, p_draft, "2029-01-01", [])
    expect(analyst.get(endpoint, projectKey="A", asOf="2029-01-01")["evidence"]["versionId"] == next_version["versionId"],
           "published proposal evidence cannot replace the effective rule")
    expect(any(hit["versionId"] == p_version["versionId"] and hit["metadata"]["role"] == "PROPOSAL"
               for hit in search_evidence(analyst, "revisionHistoryLimit", "A", "2029-01-01")), "published proposal is discoverable with a proposal label")
    shared = owner.request("POST", jpg_path + "/confirm", choice("GLOBAL", "APPROVED_REFERENCE", "REFERENCE"))
    shared_path = version_path(shared)
    expect(wait_for_index(owner, shared_path)["version"]["projectKey"] is None, "team scope needs explicit GLOBAL decision")
    owner.request("POST", shared_path + "/submit")
    publish(owner, shared_path, "2029-01-01", [])
    expect(any(hit["versionId"] == shared["versionId"] for hit in search_evidence(other, "ReplicaSets", "B", "2029-01-01")),
           "explicitly published shared reference is visible in project B")
    print("PASS  idempotent draft, proposal permission, historical version and scheduled publication", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--font", type=Path, required=True, help="Path to a readable TrueType font")
    parser.add_argument("--cjk-font", type=Path, help="Also check OCR on a Chinese screenshot using this font")
    parser.add_argument("--require-model", action="store_true", help="Verify semantic suggestions using configured chat")
    args = parser.parse_args()
    run(str(args.font), args.require_model, str(args.cjk_font) if args.cjk_font else None)
