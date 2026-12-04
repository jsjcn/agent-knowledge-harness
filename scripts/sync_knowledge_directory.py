"""Keep a project knowledge space in sync with a configured directory."""

import argparse
from contextlib import closing
from dataclasses import dataclass
from hashlib import sha256
import json
import logging
import os
from pathlib import Path
import re
import sqlite3
import stat
import time

from import_knowledge_corpus import LocalApi, local_config, upload_file, version_path


FORMATS = {".pdf", ".docx", ".doc", ".md", ".txt", ".png", ".jpg", ".jpeg"}
MAX_BYTES = 20 * 1024 * 1024
LOG = logging.getLogger("knowledge-sync")

SCHEMA = """
CREATE TABLE IF NOT EXISTS sync_source (
    id TEXT PRIMARY KEY,
    identity TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS sync_file (
    source_id TEXT NOT NULL REFERENCES sync_source(id),
    path TEXT NOT NULL,
    document_id TEXT,
    version_id TEXT,
    active_version_id TEXT,
    content_hash TEXT,
    pending_hash TEXT,
    pending_body BLOB,
    missing_scans INTEGER NOT NULL DEFAULT 0,
    removal TEXT,
    PRIMARY KEY (source_id, path)
);
"""


@dataclass(frozen=True)
class Source:
    id: str
    root: Path
    project: str
    authority: str
    auto_publish: bool

    def __post_init__(self):
        if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}", self.id):
            raise ValueError("Use a source ID of up to 64 letters, digits, underscores, or hyphens")
        if self.authority not in ("APPROVED_REFERENCE", "OFFICIAL_POLICY", "MEETING_NOTE", "CHAT_LOG"):
            raise ValueError("Unsupported knowledge source authority")
        if self.auto_publish and self.authority != "APPROVED_REFERENCE":
            raise ValueError("Automatic publication is available for approved reference sources")


def discover(root):
    if root.is_symlink() or not root.is_dir():
        raise OSError("The source directory is unavailable")

    def on_error(error):
        raise error

    files = {}
    for folder, directories, names in os.walk(root, onerror=on_error, followlinks=False):
        parent = Path(folder)
        directories[:] = sorted(name for name in directories if not name.startswith(".")
                                and not (parent / name).is_symlink())
        for name in sorted(names):
            path = parent / name
            if name.startswith(".") or path.suffix.lower() not in FORMATS:
                continue
            try:
                mode = path.lstat().st_mode
            except FileNotFoundError:
                # A rename during enumeration invalidates this snapshot for deletion detection.
                raise OSError("The source changed during directory enumeration") from None
            if stat.S_ISREG(mode):
                files[path.relative_to(root).as_posix()] = path
    return files


def read_stable(path, root):
    before = path.lstat()
    if not stat.S_ISREG(before.st_mode) or not path.resolve(strict=True).is_relative_to(root.resolve(strict=True)):
        raise OSError("The source is outside the configured directory")
    if not 0 < before.st_size <= MAX_BYTES:
        raise ValueError("File size must be between one byte and 20 MiB")
    flags = os.O_RDONLY | getattr(os, "O_BINARY", 0) | getattr(os, "O_NOFOLLOW", 0)
    with os.fdopen(os.open(path, flags), "rb") as stream:
        opened = os.fstat(stream.fileno())
        body = stream.read(MAX_BYTES + 1)
    after = path.lstat()
    same_file = os.path.samestat(before, opened) and os.path.samestat(opened, after)
    same_content_stamp = (before.st_mtime_ns, before.st_size) == (after.st_mtime_ns, after.st_size)
    if not same_file or not same_content_stamp or len(body) != after.st_size or len(body) > MAX_BYTES:
        raise OSError("The source file changed while it was being read")
    return body


class DirectorySync:
    def __init__(self, api, source, state_path):
        self.api = api
        self.source = source
        self.state_path = Path(state_path)
        self.state_path.parent.mkdir(parents=True, exist_ok=True)

    def scan(self):
        lock_path = self.state_path.with_suffix(self.state_path.suffix + ".lock")
        with closing(sqlite3.connect(lock_path, timeout=0)) as lock:
            try:
                lock.execute("BEGIN IMMEDIATE")
            except sqlite3.OperationalError as error:
                if error.sqlite_errorcode in (sqlite3.SQLITE_BUSY, sqlite3.SQLITE_LOCKED):
                    return
                raise
            root_before = self.source.root.stat()
            files = discover(self.source.root)
            with closing(sqlite3.connect(self.state_path)) as db:
                db.row_factory = sqlite3.Row
                db.execute("PRAGMA foreign_keys=ON")
                db.executescript(SCHEMA)
                self.register(db)
                for relative, path in files.items():
                    self.reconcile(db, relative, self.present, path)
                if not os.path.samestat(root_before, self.source.root.stat()):
                    raise OSError("The source directory changed during the scan")
                missing = db.execute(
                    "SELECT path FROM sync_file WHERE source_id=? ORDER BY path", (self.source.id,)
                ).fetchall()
                for row in missing:
                    if row["path"] not in files:
                        self.reconcile(db, row["path"], self.absent)

    def register(self, db):
        identity = json.dumps([str(self.source.root.resolve()), self.source.project, self.source.authority])
        with db:
            db.execute("INSERT OR IGNORE INTO sync_source VALUES (?, ?)", (self.source.id, identity))
        previous = db.execute("SELECT identity FROM sync_source WHERE id=?", (self.source.id,)).fetchone()
        if previous["identity"] != identity:
            raise ValueError("The source ID already belongs to another directory, project, or authority")

    def reconcile(self, db, relative, operation, *arguments):
        try:
            operation(db, relative, *arguments)
        except (OSError, RuntimeError, ValueError) as error:
            LOG.warning("%s/%s: %s", self.source.id, relative, error)

    def entry(self, db, relative):
        return db.execute(
            "SELECT * FROM sync_file WHERE source_id=? AND path=?", (self.source.id, relative)
        ).fetchone()

    def present(self, db, relative, path):
        row = self.entry(db, relative)
        if row and row["missing_scans"]:
            with db:
                db.execute(
                    """UPDATE sync_file SET missing_scans=0,
                       removal=CASE WHEN removal='REVIEW_REQUIRED' THEN NULL ELSE removal END
                       WHERE source_id=? AND path=?""", (self.source.id, relative)
                )
            row = self.entry(db, relative)
        if row and row["pending_hash"]:
            row = self.send_staged_upload(db, row)

        body = read_stable(path, self.source.root)
        digest = sha256(body).hexdigest()
        if row is None or digest != row["content_hash"] or row["removal"] == "ARCHIVED":
            event = "updated" if row and row["document_id"] else "added"
            with db:
                db.execute(
                    """INSERT INTO sync_file (source_id,path,pending_hash,pending_body)
                       VALUES (?,?,?,?) ON CONFLICT (source_id,path) DO UPDATE
                       SET pending_hash=excluded.pending_hash,pending_body=excluded.pending_body""",
                    (self.source.id, relative, digest, body),
                )
            row = self.send_staged_upload(db, self.entry(db, relative))
            LOG.info("%s %s/%s document=%s version=%s", event, self.source.id, relative,
                     row["document_id"], row["version_id"])
            return

        self.advance_version(db, row)

    def send_staged_upload(self, db, row):
        relative = row["path"]
        source_name = Path(relative).name
        identity = json.dumps([self.source.id, relative, self.source.project, self.source.authority,
                               row["version_id"], row["pending_hash"]], ensure_ascii=False)
        fields = {
            "projectKey": self.source.project,
            "title": Path(source_name).stem[:120],
            "authority": self.source.authority,
            "sourceLocator": (self.source.id + "/" + relative)[:300],
        }
        if row["document_id"]:
            fields["documentId"] = row["document_id"]
        version = upload_file(self.api, fields, source_name, row["pending_body"], "sync:" + sha256(identity.encode()).hexdigest())
        if version["sha256"] != row["pending_hash"]:
            raise RuntimeError("The uploaded file checksum did not match")
        with db:
            db.execute(
                """UPDATE sync_file SET document_id=?,version_id=?,content_hash=pending_hash,
                   pending_hash=NULL,pending_body=NULL,removal=NULL WHERE source_id=? AND path=?""",
                (version["documentId"], version["versionId"], self.source.id, relative),
            )
        return self.entry(db, relative)

    def advance_version(self, db, row):
        if row["version_id"] == row["active_version_id"]:
            return
        path = self.version_path(row, row["version_id"])
        version = self.api.get(path)["version"]
        if version["ingestStatus"] != "READY" or version["chunkCount"] < 1:
            return

        status = version["reviewStatus"]
        if status == "DRAFT":
            status = self.api.request("POST", path + "/submit")["reviewStatus"]
            LOG.info("ready for review %s/%s", self.source.id, row["path"])
        if self.source.auto_publish and status == "PENDING":
            versions = self.api.get(f'/documents/{row["document_id"]}/versions')
            if any(item["versionNo"] > version["versionNo"] for item in versions):
                return
            release = self.change_release(path, "publish")
            LOG.info("published %s/%s at R%s", self.source.id, row["path"], release["revision"])
            self.remember_release(db, row)
        elif version["knowledgeStatus"] == "ACTIVE":
            # Also covers a successful publish followed by an interrupted sync response.
            self.remember_release(db, row)

    def remember_release(self, db, row):
        with db:
            db.execute(
                "UPDATE sync_file SET active_version_id=version_id WHERE source_id=? AND path=?",
                (self.source.id, row["path"]),
            )

    def absent(self, db, relative):
        row = self.entry(db, relative)
        if row["removal"]:
            return
        if row["missing_scans"] < 2:
            with db:
                db.execute("UPDATE sync_file SET missing_scans=missing_scans+1 WHERE source_id=? AND path=?",
                           (self.source.id, relative))
            if row["missing_scans"] == 0:
                return

        if not self.source.auto_publish:
            self.mark_removed(db, relative, "REVIEW_REQUIRED")
            LOG.info("source removal awaits owner review %s/%s", self.source.id, relative)
            return
        if row["pending_hash"]:
            row = self.send_staged_upload(db, row)

        for version_id in dict.fromkeys((row["version_id"], row["active_version_id"])):
            if version_id:
                path = self.version_path(row, version_id)
                version = self.api.get(path)["version"]
                if version["reviewStatus"] == "APPROVED" and version["knowledgeStatus"] in ("ACTIVE", "PENDING"):
                    release = self.change_release(path, "archive")
                    LOG.info("archived %s/%s at R%s", self.source.id, relative, release["revision"])
        self.mark_removed(db, relative, "ARCHIVED")

    def mark_removed(self, db, relative, removal):
        with db:
            db.execute(
                """UPDATE sync_file SET removal=?,active_version_id=CASE WHEN ?='ARCHIVED' THEN NULL
                   ELSE active_version_id END WHERE source_id=? AND path=?""",
                (removal, removal, self.source.id, relative),
            )

    def change_release(self, path, action):
        revision = self.api.get("/knowledge/revision")["revision"]
        return self.api.request("POST", path + "/" + action, {"expectedRevision": revision})

    @staticmethod
    def version_path(row, version_id):
        return version_path({"documentId": row["document_id"], "versionId": version_id})


def configured_worker():
    config = local_config(
        "APP_PORT", "KNOWLEDGE_SYNC_ROOT", "KNOWLEDGE_SYNC_PROJECT", "KNOWLEDGE_SYNC_SOURCE",
        "KNOWLEDGE_SYNC_USER", "KNOWLEDGE_SYNC_PASSWORD", "KNOWLEDGE_SYNC_STATE", "KNOWLEDGE_SYNC_API_HOST",
        "KNOWLEDGE_SYNC_AUTHORITY", "KNOWLEDGE_SYNC_AUTO_PUBLISH", "KNOWLEDGE_SYNC_INTERVAL_SECONDS",
    )
    required = ("KNOWLEDGE_SYNC_ROOT", "KNOWLEDGE_SYNC_PROJECT", "KNOWLEDGE_SYNC_USER", "KNOWLEDGE_SYNC_PASSWORD")
    missing = [key for key in required if not config.get(key)]
    if missing:
        raise ValueError("Set " + ", ".join(missing))
    source_id = config.get("KNOWLEDGE_SYNC_SOURCE") or "local-files"
    authority = config.get("KNOWLEDGE_SYNC_AUTHORITY") or "APPROVED_REFERENCE"
    auto = (config.get("KNOWLEDGE_SYNC_AUTO_PUBLISH") or "false").lower()
    if auto not in ("true", "false"):
        raise ValueError("Set KNOWLEDGE_SYNC_AUTO_PUBLISH to true or false")
    source = Source(source_id, Path(config["KNOWLEDGE_SYNC_ROOT"]).absolute(),
                    config["KNOWLEDGE_SYNC_PROJECT"], authority, auto == "true")
    api = LocalApi(int(config.get("APP_PORT") or 18085), config["KNOWLEDGE_SYNC_USER"],
                   config["KNOWLEDGE_SYNC_PASSWORD"], 30, config.get("KNOWLEDGE_SYNC_API_HOST") or "127.0.0.1")
    interval = float(config.get("KNOWLEDGE_SYNC_INTERVAL_SECONDS") or 10)
    if not 1 <= interval <= 86400:
        raise ValueError("Use a scan interval between 1 and 86400 seconds")
    state = config.get("KNOWLEDGE_SYNC_STATE") or "data/knowledge-sync-state.sqlite3"
    return DirectorySync(api, source, state), interval


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--once", action="store_true", help="Run a single scan and exit")
    options = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    worker, interval = configured_worker()
    LOG.info("watching source %s in project %s every %g seconds", worker.source.id, worker.source.project, interval)
    while True:
        try:
            worker.scan()
        except (OSError, RuntimeError, sqlite3.Error) as error:
            if options.once:
                raise
            LOG.warning("scan deferred: %s", error)
        if options.once:
            return
        time.sleep(interval)


if __name__ == "__main__":
    main()
