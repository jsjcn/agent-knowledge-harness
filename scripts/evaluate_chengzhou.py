
"""Load the Chengzhou fixture through the live loopback knowledge API and run its QA suite."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import csv
from datetime import datetime, timezone
from email import policy
from email.parser import BytesParser
from hashlib import sha256
import json
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
from uuid import uuid4

from import_knowledge_corpus import LocalApi, ROOT, clients, version_path, wait_for_index

PACK = ROOT / "05挑战赛_知识问答测试资料"
GROUP_NAMES = {
    "orion": ("ORI", "星桥"),
    "harbor": ("HBR", "云栈"),
    "canopy": ("CNP", "青禾"),
    "staff": ("TEAM", "内部协作"),
    "finance": ("FIN", "财务"),
    "public": ("PUBLIC", "合作伙伴服务"),
}
SNAPSHOT_ORDER = ("W0", "W1_EARLY", "W1_NO_OCR", "W1", "W2", "W3")
STATUS = {
    "ANSWERED":"answer", "PARTIAL":"partial", "INSUFFICIENT":"insufficient",
    "CONFLICT":"conflict", "WAITING_CLARIFICATION":"clarify", "WAITING_CONFIRMATION":"conflict",
    "GUIDANCE":"insufficient", "UNAVAILABLE":"unavailable",
}


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def read_jsonl(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8-sig").splitlines() if line.strip()]


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def moment(raw):
    return datetime.fromisoformat(raw)


def local_personas(owner, roster, prefix, credentials_file, container, database=None):
    import bcrypt

    if credentials_file.is_file():
        config = read_json(credentials_file)
        if config["prefix"] != prefix:
            raise ValueError("The credentials file belongs to another test prefix.")
    else:
        config = {"prefix":prefix, "personas":{
            row["persona_id"]: {
                "username":f"{prefix.lower()}-{row['persona_id'].replace('_','-')}",
                "password":secrets.token_urlsafe(32),
            } for row in roster}}
        credentials_file.parent.mkdir(parents=True, exist_ok=True)
        with credentials_file.open("x", encoding="utf-8") as stream:
            json.dump(config, stream, ensure_ascii=False)
    api_map = {}
    for row in roster:
        creds = config["personas"][row["persona_id"]]
        api_map[row["persona_id"]] = LocalApi(owner.port, creds["username"], creds["password"], owner.timeout)
    missing = [row for row in roster if api_map[row["persona_id"]].get("/projects", status=None, with_status=True)[0] == 401]
    if missing:
        def quoted(value):
            return "'" + value.replace("'", "''") + "'"

        values = []
        for row in missing:
            creds = config["personas"][row["persona_id"]]
            password_hash = bcrypt.hashpw(creds["password"].encode(), bcrypt.gensalt()).decode()
            values.append("(" + ",".join(map(quoted, (
                str(uuid4()), creds["username"], f"澄舟测试 · {row['name']}", "MEMBER", password_hash
            ))) + ")")
        sql = (
            "INSERT INTO app_user (id, login_subject, display_name, team_role, password_hash) VALUES\n"
            + ",\n".join(values) + "\nON CONFLICT (login_subject) DO NOTHING;\n"
        )
        run = subprocess.run(
            ["docker", "exec", "-i", container, "sh", "-c",
             'psql -X -q -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "${1:-$POSTGRES_DB}"', "psql", database or ""],
            input=sql.encode("utf-8"), capture_output=True, timeout=20,
        )
        if run.returncode:
            raise RuntimeError("Unable to provision fixture-only accounts in the configured local PostgreSQL container.")
    for api in api_map.values():
        api.get("/projects")
    return api_map, {key: value["username"] for key,value in config["personas"].items()}


def member(owner, project, username, enabled=True):
    owner.request("PUT", f"/projects/{project}/members/{username}", {"role":"VIEWER", "enabled":enabled})


def spaces_for(owner, prefix):
    spaces = {group:f"{prefix}-{short}" for group,(short,_) in GROUP_NAMES.items()}
    current = {s["projectKey"]:s for s in owner.get("/projects")}
    for group, project in spaces.items():
        label = f"澄舟测试 · {GROUP_NAMES[group][1]} ({project})"
        if project not in current:
            owner.request("POST", "/projects", {"projectKey":project,"displayName":label}, status=201)
        elif current[project]["displayName"] != label or not current[project]["canPublish"]:
            raise RuntimeError(f"Test scope {project} conflicts with an existing project.")
    return spaces


def converted_sections(doc, file):
    if file.suffix == ".csv":
        labels = {"store_id":"门店编号","city":"城市","store_name":"门店名称","campaign":"活动",
                  "enabled":"是否在试点","date":"日期","weekday":"星期",
                  "settlement_open":"当日是否结算","reason":"原因"}
        with file.open(encoding="utf-8-sig", newline="") as stream:
            for row, anchor in zip(csv.DictReader(stream), doc["anchors"], strict=True):
                yield anchor["anchor_id"], "。".join(f"{labels.get(k,k)} {v}" for k,v in row.items()) + "。"
    elif file.suffix == ".json":
        labels = {"id":"仓点编号","city":"城市","name":"仓点名称","pilot_rule_v2":"是否适用 v2 试点分支","shift_role":"值班角色"}
        for row, anchor in zip(read_json(file)["records"], doc["anchors"], strict=True):
            yield anchor["anchor_id"], "。".join(f"{labels.get(k,k)} {v}" for k,v in row.items()) + "。"
    else:
        message = BytesParser(policy=policy.default).parsebytes(file.read_bytes())
        body = message.get_body(preferencelist=("plain",)).get_content()
        for match in re.finditer(r"^\[([^\]]+)\] ([^\n]+)\n(.*?)(?=^\[[^\]]+\] |\Z)", body, re.M | re.S):
            yield match[1], f"{match[2]}\n\n{match[3].strip()}"


def payload_for(pack, doc):
    file = (pack / doc["path"]).resolve()
    if not file.is_relative_to(pack / "01_corpus") or sha256(file.read_bytes()).hexdigest() != doc["sha256"]:
        raise ValueError(f"Source integrity failed: {doc['doc_id']}")
    converted = file.suffix in {".csv", ".json", ".eml"}
    if converted:
        header = f'# {doc["title"]}\n\n原件 {file.name}　编号 {doc["doc_id"]}\n\n'
        sections = list(converted_sections(doc,file))
        if [key for key,_ in sections] != [a["anchor_id"] for a in doc["anchors"]]:
            raise ValueError(f"Conversion lost anchors: {doc['doc_id']}")
        contents = (header + "\n".join(f'<a id="{key}"></a>\n\n## {key}\n\n{value}\n' for key,value in sections)).encode()
        name = file.stem + "-from-" + file.suffix[1:] + ".md"
    else:
        contents = file.read_bytes()
        name = file.name
    lines = []
    if name.endswith(".md"):
        source = contents.decode().splitlines()
        for i, line in enumerate(source, 1):
            if match := re.fullmatch(r'<a id="([^"]+)"></a>', line):
                lines.append((match[1],i))
        lines = [(key,start,lines[i+1][1]-1 if i+1 < len(lines) else len(source))
                 for i,(key,start) in enumerate(lines)]
    return name, contents, lines, converted


def upload(owner, prefix, project, doc, payload, prior):
    name, contents, _, _ = payload
    kind, state = doc["source_kind"], doc["lifecycle"]
    authority = {"approved_rule":"OFFICIAL_POLICY","policy":"OFFICIAL_POLICY",
                 "chat":"CHAT_LOG","meeting":"MEETING_NOTE"}.get(kind, "APPROVED_REFERENCE")
    role = (
        "PROPOSAL" if state == "draft" else "PLAN" if state == "pending" else
        "RELEASE" if kind in {"approved_rule","policy"} else
        "OBSERVATION" if kind in {"monitor","history","ticket"} else "REFERENCE"
    )
    fields = {"title":f'{doc["title"]} [{doc["doc_id"]}]',"projectKey":project,"authority":authority,
              "sourceRole":role,"sourceLocator":doc["path"]}
    if prior:
        fields["documentId"] = prior["documentId"]
    boundary = "chengzhou-" + uuid4().hex
    parts = [f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode()
             for k,v in fields.items()]
    parts += [f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n'
              "Content-Type: application/octet-stream\r\n\r\n".encode(),
              contents, f"\r\n--{boundary}--\r\n".encode()]
    return owner.request("POST", "/documents", b"".join(parts), status=202,
        headers={"Content-Type":f"multipart/form-data; boundary={boundary}",
                 "Idempotency-Key":f'{prefix}:chengzhou-v1:{doc["doc_id"]}:{sha256(contents).hexdigest()[:16]}'})


def publish(owner, doc, uploaded):
    path = version_path(uploaded)
    detail = wait_for_index(owner, path)
    status = detail["version"]["reviewStatus"]
    if status == "DRAFT":
        status = owner.request("POST", path + "/submit")["reviewStatus"]
    if status == "PENDING":
        # References are first searchable at their fixture index time. Rules additionally honor activation.
        begins = max(filter(None, [doc["effective_from"],doc["indexed_at"]]), key=moment)
        if doc["doc_id"] == "HBR-MAINT":
            begins = doc["indexed_at"]  # An approved dated maintenance record is searchable before and after its window.
        publication = owner.request("POST", path + "/publish", {
            "expectedRevision":owner.get("/knowledge/revision")["revision"],
            "effectiveFrom":begins,"ruleVersionIds":[],
        })
    elif status == "APPROVED":
        publication = None
    else:
        raise RuntimeError(f'{doc["doc_id"]} has unexpected review status {status}')
    chunks = owner.get(path + "/chunks")
    return {"fixture_id":doc["doc_id"],"source_path":doc["path"],"document_id":uploaded["documentId"],
            "version_id":uploaded["versionId"],"version_number":uploaded["versionNo"],"space":uploaded["projectKey"],
            "stored_sha256":uploaded["sha256"],"chunks":len(chunks),
            "ocr_chunks":sum(c["anchor"].get("extraction") == "OCR" for c in chunks),"publication":publication}


def mapped_references(answer, evidence):
    references = set()
    for cite in answer.get("citations", []):
        source = evidence.get(cite["versionId"])
        if not source:
            references.add(("native:" + cite["versionId"], "__unmapped__"))
            continue
        doc, lines = source
        anchor = cite.get("anchor") or {}
        hits = set()
        if lines and anchor.get("lineStart"):
            lo, hi = anchor["lineStart"], anchor.get("lineEnd") or anchor["lineStart"]
            hits.update(key for key,a,b in lines if max(a,lo) <= min(b,hi))
        for entry in doc["anchors"]:
            locator = entry["locator"]
            if locator["type"] == "pdf_page" and locator["page"] == anchor.get("pageNumber"):
                hits.add(entry["anchor_id"])
            if locator["type"] == "image_bbox" and (region := anchor.get("region")):
                left, top, right, bottom = locator["bbox"]
                width, height = region["imageWidth"], region["imageHeight"]
                x, y = region["x"] / width, region["y"] / height
                x1, y1 = (region["x"]+region["width"])/width, (region["y"]+region["height"])/height
                overlap = max(0,min(right,x1)-max(left,x)) * max(0,min(bottom,y1)-max(top,y))
                if overlap > 0 and overlap >= 0.25 * min((right-left)*(bottom-top),(x1-x)*(y1-y)):
                    hits.add(entry["anchor_id"])
        references.update((doc["doc_id"], key) for key in hits or {"__unmapped__"})
    return [dict(doc_id=doc,anchor_id=key) for doc,key in sorted(references)]


def run_case(case, snapshot, api, scopes, evidence):
    history = []
    prior = None
    rows = []
    for turn in case["turns"]:
        question = turn["question"]
        as_of = turn.get("as_of", snapshot["observed_at"])
        scope = turn.get("scope_hint", [])
        payload = {"question":question, "asOf":as_of}
        if len(scope) == 1:
            payload["projectKey"] = scopes[scope[0]]
        if prior and prior["status"] == "WAITING_CLARIFICATION":
            path = f'/agent/tasks/{prior["taskId"]}/clarify'
            payload = {"expectedVersion":prior["stateVersion"],"reply":question}
            if len(scope) == 1 and prior.get("options"):
                payload["projectKey"] = scopes[scope[0]]
        else:
            path = "/agent/ask"
            if history:
                prior_turns = "\n".join(history)
                latest_question = "现在的问题：" + question
                budget = 499 - len(latest_question)
                payload["question"] = (prior_turns[-budget:] + "\n" + latest_question) if budget > 0 else question
        started = time.monotonic()
        code = 0
        events = []
        try:
            code, native = api.request("POST",path,payload,status=None,with_status=True,
                                       headers={"Idempotency-Key":f"czqa-{uuid4().hex}"} if path.endswith("/clarify") else None)
            if code == 200:
                result = native.get("answer") if path.endswith("/clarify") else native
                if not isinstance(result,dict):
                    raise RuntimeError("Native task did not return an answer.")
                prior = result
                raw_status = result["status"]
                normalized = STATUS.get(raw_status, "unavailable")
                answer = result.get("answer") or ""
                citations = mapped_references(result,evidence)
                if result.get("eventsUrl"):
                    events = api.get(result["eventsUrl"].removeprefix("/api"))
            else:
                prior = None
                normalized = "denied" if code in {401,403,404} else "unavailable"
                answer = (native or {}).get("detail") or (native or {}).get("title") or f"HTTP {code}"
                citations = []
        except (RuntimeError, OSError, ValueError, KeyError) as exc:
            prior = None
            native = {"local_error":str(exc)}
            normalized, answer, citations = "unavailable", str(exc), []
        history.extend(["前一轮提问：" + question, "前一轮回答：" + answer[:600]])
        rows.append({
            "case_id":case["case_id"],"turn_id":turn["turn_id"],"snapshot_id":case["snapshot_id"],
            "persona_id":case["persona_id"],"category":case["category"],"request_path":path,"request":payload,
            "http_status":code,"elapsed_ms":round(1000*(time.monotonic()-started)),"native_response":native,
            "events":events,"normalized":{"case_id":case["case_id"],"turn_id":turn["turn_id"],
                "status":normalized,"answer":answer,"citations":citations},
        })
    return rows


def append_lines(stream, values):
    for value in values:
        stream.write(json.dumps(value,ensure_ascii=False)+"\n")
    stream.flush()


def access_probes(owner, accounts, spaces, loaded, snapshot, stage):
    probes = []
    observed_at = snapshot["observed_at"]
    checks = []
    if stage == "W2":
        checks.append(("support_yan", "harbor", "HBR-EVENT", 200))
    if stage == "W3":
        checks += [("support_yan","harbor","HBR-EVENT",404),
                   ("guest_wei","orion","ORI-R3",404),
                   ("pmo_lin","finance","CNP-FIN",404),
                   ("fin_chen","finance","CNP-FIN",200)]
    for persona, group, source_id, expected in checks:
        api = accounts[persona]
        source = loaded[source_id]
        search_code,_ = api.get("/knowledge/search", projectKey=spaces[group], query=source_id,
                                asOf=observed_at,status=None,with_status=True)
        file_code = private_file_status(api, f'/documents/{source["document_id"]}/versions/{source["version_id"]}/file')
        probes.append({"snapshot":stage,"persona":persona,"source_id":source_id,"expected":expected,
                       "search_http":search_code,"file_http":file_code,
                       "passed":search_code==file_code==expected})
    return probes


def private_file_status(api,path):
    from contextlib import closing
    from http.client import HTTPConnection
    with closing(HTTPConnection("127.0.0.1",api.port,timeout=20)) as socket:
        socket.request("GET","/api"+path,headers={"Authorization":api.authorization})
        result = socket.getresponse()
        result.read()
        return result.status


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pack",type=lambda p:Path(p).resolve(), default=PACK)
    parser.add_argument("--report-dir",type=Path,required=True)
    parser.add_argument("--routing-hints",type=Path,help="Fixture project lookup metadata; optional for comparing without hints.")
    parser.add_argument("--postgres-db",help="Database used by an isolated Agent instance.")
    parser.add_argument("--credentials",type=Path,required=True,help="Local private file for temporary fixture test accounts. Keep it out of the project.")
    parser.add_argument("--prefix",default="CZQA")
    parser.add_argument("--postgres-container",default="knowledge-agent-harness-postgres-1")
    parser.add_argument("--jobs",type=int,default=2)
    parser.add_argument("--split",choices=["all","smoke","evaluation"],default="all")
    parser.add_argument("--cases",nargs="+",help="Run these case IDs, while preserving the staged document and permission timeline.")
    args = parser.parse_args()
    if not re.fullmatch(r"CZ[A-Z0-9]{2,12}",args.prefix) or not 1 <= args.jobs <= 4:
        parser.error("Use a dedicated CZ-prefixed project key and 1 to 4 parallel requests.")
    args.report_dir.mkdir(parents=True,exist_ok=True)
    if (args.report_dir/"answers-native.jsonl").exists():
        parser.error("Use an empty report directory to preserve prior runs.")
    pack = args.pack
    source = pack/"02_ingest"
    documents = sorted(read_json(source/"document-index.json")["documents"],key=lambda d:moment(d["indexed_at"]))
    acl = read_json(source/"personas.json")
    snapshots = {s["snapshot_id"]:s for s in read_json(source/"snapshots.json")["snapshots"]}
    questions = [c for c in read_jsonl(pack/"03_questions/questions.jsonl") if args.split in {"all",c["split"]}]
    if args.cases:
        selected = set(args.cases)
        if not selected.issubset({c["case_id"] for c in questions}):
            parser.error("A case ID does not belong to the selected split.")
        questions = [c for c in questions if c["case_id"] in selected]
    payloads = {doc["doc_id"]:payload_for(pack,doc) for doc in documents}
    owner = clients(timeout=110)["demo-owner"]
    accounts,usernames = local_personas(owner,acl["personas"],args.prefix,args.credentials,args.postgres_container,args.postgres_db)
    spaces = spaces_for(owner,args.prefix)
    if args.routing_hints:
        for group, routing in read_json(args.routing_hints).items():
            owner.request("PUT", f"/projects/{spaces[group]}/routing", routing)
    scopes = dict(ORI=spaces["orion"],HBR=spaces["harbor"],CNP=spaces["canopy"],COMMON=spaces["staff"])
    for row in acl["personas"]:
        for group in set(row["base_groups"]) | {acl["public_group"]}:
            member(owner,spaces[group],usernames[row["persona_id"]])
    write_json(args.report_dir/"spaces.json",{"spaces":spaces,"accounts":usernames,"api_base":f"http://127.0.0.1:{owner.port}",
                                             "start_revision":owner.get("/knowledge/revision")["revision"]})
    loaded = {}
    uploaded = {}
    evidence = {}
    print(f"{len(questions)} cases planned. Uploading {len(documents)} sources.",flush=True)
    for doc in documents:
        doc_id = doc["doc_id"]
        prior = uploaded[doc["supersedes"][0]] if doc["supersedes"] else None
        group, = doc["read_groups"]
        handle = upload(owner,args.prefix,spaces[group],doc,payloads[doc_id],prior)
        uploaded[doc_id] = handle
        evidence[handle["versionId"]] = (doc,payloads[doc_id][2])
    if owner.get(version_path(uploaded["HBR-EVENT"]))["version"]["reviewStatus"] == "APPROVED":
        raise RuntimeError("This prefix already published the alert screenshot. Use a fresh prefix for the OCR-outage replay.")
    print(f"All {len(uploaded)} uploads accepted. Publishing by snapshot and running live Agent calls.",flush=True)
    checks = []
    pending = None
    resume_probe = None
    statuses = Counter()
    with (
        (args.report_dir/"answers-native.jsonl").open("x",encoding="utf-8") as raw,
        (args.report_dir/"responses.jsonl").open("x",encoding="utf-8") as normalized,
        (args.report_dir/"imported-documents.jsonl").open("x",encoding="utf-8") as imported,
        ThreadPoolExecutor(max_workers=args.jobs) as pool,
    ):
        for stage in SNAPSHOT_ORDER:
            snapshot = snapshots[stage]
            observed_at = snapshot["observed_at"]
            for doc in documents:
                doc_id = doc["doc_id"]
                if doc_id in loaded or doc_id in snapshot["exclude_doc_ids"] or doc["indexed_at"] > observed_at:
                    continue
                publish_row = publish(owner,doc,uploaded[doc_id])
                publish_row["converted_from"] = Path(doc["path"]).suffix if payloads[doc_id][3] else None
                append_lines(imported,[publish_row])
                loaded[doc_id] = publish_row
            if args.routing_hints and stage == "W1_NO_OCR":
                pending = accounts["harbor_zhou"].request("POST","/agent/ask",{
                    "question":"这次是谁签收的？","asOf":observed_at,
                })
            if pending is not None and stage == "W1":
                api = accounts["harbor_zhou"]
                if pending["status"] == "WAITING_CLARIFICATION":
                    resumed = api.request("POST",f'/agent/tasks/{pending["taskId"]}/clarify',
                        {"expectedVersion":pending["stateVersion"],"projectKey":spaces["harbor"],
                         "reply":"我问的是冷库报警 HBR-6244。"},
                        headers={"Idempotency-Key":f"chengzhou-snapshot-{uuid4().hex}"})
                    after = resumed["answer"]
                    passed = (pending["taskId"] == resumed["taskId"]
                        and pending["publicationRevision"] == after["publicationRevision"]
                        and moment(pending["asOf"]) == moment(after["asOf"])
                        and all(c["versionId"] != loaded["HBR-EVENT"]["version_id"] for c in after["citations"]))
                    resume_probe = {"passed":passed,"before":pending,"after":resumed,
                                    "screenshot_revision":loaded["HBR-EVENT"]["publication"]["revision"]}
                else:
                    resume_probe = {"passed":False,"before":pending,"reason":"Fixture did not prompt for scope."}
                write_json(args.report_dir/"pinned-snapshot-probe.json",resume_probe)
                print(f"Pinned knowledge revision: {'PASS' if resume_probe['passed'] else 'FAIL'}",flush=True)
            if stage == "W3":
                for event in acl["acl_events"]:
                    if event["event"] != "revoke":
                        raise ValueError("Unexpected fixture authorization operation")
                    member(owner,spaces[event["group"]],usernames[event["persona_id"]],enabled=False)
            checks.extend(access_probes(owner,accounts,spaces,loaded,snapshot,stage))
            stage_cases = [c for c in questions if c["snapshot_id"] == stage]
            print(f"{stage}: {len(loaded)} published sources, {len(stage_cases)} cases.",flush=True)
            jobs = {pool.submit(run_case,c,snapshot,accounts[c["persona_id"]],scopes,evidence):c for c in stage_cases}
            from concurrent.futures import as_completed
            for future in as_completed(jobs):
                rows = future.result()
                append_lines(raw,rows)
                append_lines(normalized,(r["normalized"] for r in rows))
                statuses.update(r["normalized"]["status"] for r in rows)
                print(" ".join(f'{r["case_id"]}/{r["turn_id"]}={r["normalized"]["status"]}' for r in rows),flush=True)
    write_json(args.report_dir/"run-summary.json",{"recorded_at":datetime.now(timezone.utc).isoformat(),
        "split":args.split,"case_ids":[c["case_id"] for c in questions] if args.cases else None,
        "cases":len(questions),"turns":sum(statuses.values()),"status_counts":dict(statuses),
        "source_count":len(loaded),"native_count":sum(v["converted_from"] is None for v in loaded.values()),
        "adapted_count":sum(v["converted_from"] is not None for v in loaded.values()),
        "ocr_source_count":sum(v["ocr_chunks"] > 0 for v in loaded.values()),"access_probes":checks,
        "pinned_snapshot_probe":resume_probe["passed"] if resume_probe else None,
        "end_revision":owner.get("/knowledge/revision")["revision"]})
    print(f"Finished: {sum(statuses.values())} live turns. Access probes passed: {sum(c['passed'] for c in checks)}/{len(checks)}.",flush=True)


if __name__ == "__main__":
    main()

