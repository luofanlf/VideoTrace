#!/usr/bin/env python3
"""Load the exact frozen retrieval corpus into an empty, dedicated VideoTrace MySQL test stack."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys

DURATION = 1968
SOURCE_SHA256 = "0a721cd8e92e616b76d73707c605adbc7a30cc00231fd5fe0e9c7b94d9547dff"
FILES = {"segments": "cues-zh-CN.json", "rows": "rows-zh-CN.json", "chapters": "chapters.json"}


def load_source(folder):
    source = {
        "durationSeconds": DURATION, "title": "【機器學習2021】Transformer (上)",
        "transcriptSource": "Published zh-TW subtitles, normalized to zh-CN",
        "sourceUrl": "https://www.youtube.com/watch?v=n9TlOhRjYoc",
    }
    for key, name in FILES.items():
        source[key] = json.loads((folder / name).read_text(encoding="utf-8"))
    encoded = json.dumps(source, ensure_ascii=False, sort_keys=True).encode("utf-8")
    actual = hashlib.sha256(encoded).hexdigest()
    if actual != SOURCE_SHA256:
        raise ValueError(f"Frozen inputs differ (SHA-256 {actual})")
    return source


def text(value):
    return "CONVERT(X'" + value.encode("utf-8").hex() + "' USING utf8mb4)"


def obj(value):
    return text(json.dumps(value, ensure_ascii=False, separators=(",", ":")))


def build_sql(source):
    # MySQL 8.0.16+ enforces CHECK. mysql batch mode aborts on the first error.
    # SERIALIZABLE keeps concurrent importers from both observing an empty database and committing.
    statements = [
        "SET NAMES utf8mb4;",
        "CREATE TEMPORARY TABLE benchmark_guard (empty_schema INT NOT NULL CHECK(empty_schema=1));",
        "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE;",
        "START TRANSACTION;",
        "INSERT INTO benchmark_guard SELECT (NOT EXISTS(SELECT 1 FROM media_file) "
        "AND NOT EXISTS(SELECT 1 FROM parse_task));",
    ]
    media_id = hashlib.md5(SOURCE_SHA256.encode(), usedforsecurity=False).hexdigest()
    statements += [
        "INSERT INTO media_file(identifier,filename,total_size,object_key) VALUES"
        f"('{media_id}',{text(source['title'])},0,'benchmark-metadata/{media_id}');",
        "SET @media=LAST_INSERT_ID();",
    ]
    snapshot = dict(durationSeconds=DURATION, frames=[], hasAudio=True, segments=[], report=None,
                    transcriptSource=source["transcriptSource"], context=None)
    statements += [
        "INSERT INTO parse_task(media_id,identifier,parse_version,pipeline,status,generation,timeline,"
        "chapter_count,finished_at) VALUES"
        f"(@media,'{media_id}','caption-30s-v1','timeline','SUCCEEDED',1,{obj(snapshot)},"
        f"{len(source['chapters'])},NOW(6));",
        "SET @task=LAST_INSERT_ID();",
    ]
    cue_refs = {}
    for n, cue in enumerate(sorted(source["segments"], key=lambda c: (c["startSeconds"], c["endSeconds"]))):
        ref = f"T{n}"
        cue_refs[cue["id"]] = ref
        statements.append(
            "INSERT INTO parse_evidence(task_id,evidence_id,entry_order,source,start_seconds,end_seconds,evidence_text)"
            f" VALUES(@task,'{ref}',{n},'ASR',{cue['startSeconds']},{cue['endSeconds']},{text(cue['text'].strip())});")
    for chapter in source["chapters"]:
        statements.append(
            "INSERT INTO parse_chapter(task_id,chapter_index,start_seconds,end_seconds,title,summary,keywords)"
            f" VALUES(@task,{chapter['index']},{chapter['startSeconds']},{chapter['endSeconds']},{text(chapter['title'])},"
            f"{text(chapter['summary'])},{obj(chapter['keywords'])});")
    for row in source["rows"]:
        references = [dict(type="ASR", id=cue_refs[cue_id], frameIndex=None) for cue_id in row["cueIds"]]
        statements.append(
            "INSERT INTO parse_timeline(task_id,generation,seq,start_seconds,end_seconds,text,src)"
            f" VALUES(@task,1,{row['seq']},{row['startSeconds']},{row['endSeconds']},"
            f"{text(row['text'])},{obj(references)});")
    statements.extend(["COMMIT;", "SELECT @task;"])
    return "\n".join(statements)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-dir", required=True, type=Path)
    parser.add_argument("--compose-dir", type=Path, help="Directory of a dedicated benchmark compose.yaml")
    parser.add_argument("--project-name", help="Dedicated Compose project starting vt-rag-eval-")
    args = parser.parse_args()
    if bool(args.project_name) != bool(args.compose_dir):
        parser.error("Use --compose-dir and --project-name together, or omit both for a dry run.")
    if args.project_name and not re.fullmatch(r"vt-rag-eval-[a-z0-9-]+", args.project_name):
        parser.error("A dedicated vt-rag-eval-* Compose project is required.")
    try:
        source = load_source(args.source_dir)
        sql = build_sql(source)
        result = dict(sourceSha256=SOURCE_SHA256, chapters=len(source["chapters"]), captions=len(source["segments"]),
                      rows=len(source["rows"]), dryRun=not args.project_name)
        if args.project_name:
            mysql = 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -N -B -h127.0.0.1 -uvideotrace videotrace'
            command = ["docker", "compose", "--project-name", args.project_name, "exec", "-T", "mysql", "sh", "-c", mysql]
            run = subprocess.run(command, cwd=args.compose_dir, input=sql, text=True, stdout=subprocess.PIPE, check=True)
            result["taskId"] = int(run.stdout.strip().splitlines()[-1])
        print(json.dumps(result, ensure_ascii=False))
        return 0
    except (ValueError, OSError, subprocess.CalledProcessError) as err:
        print(str(err), file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
