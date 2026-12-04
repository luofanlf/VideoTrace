#!/usr/bin/env python3
"""Attach the independently verified course frame to an isolated Phase A corpus copy."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import tempfile

from PIL import Image
from import_frozen_captions import SOURCE_SHA256


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--frame", type=Path, required=True)
    parser.add_argument("--compose-dir", type=Path, required=True)
    parser.add_argument("--project-name", required=True)
    parser.add_argument("--task-id", type=int, required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"vt-rag-eval-memory-[a-z0-9-]+", args.project_name) or args.task_id < 1:
        parser.error("Select a dedicated vt-rag-eval-memory-* project and a positive task ID.")
    meta = json.loads(Path(__file__).resolve().parents[1].joinpath("source.json").read_text())["visualEvidence"]
    png = args.frame.read_bytes()
    if hashlib.sha256(png).hexdigest() != meta["sha256"]:
        parser.error("Frame SHA-256 differs from the frozen source.json.")
    with Image.open(io.BytesIO(png)) as image:
        encoded = io.BytesIO()
        image.convert("RGB").save(encoded, format="JPEG", quality=95, subsampling=0)
    jpeg = encoded.getvalue()
    digest = hashlib.sha256(jpeg).hexdigest()
    key = "benchmark-memory/frames/" + digest + ".jpg"
    moment = int(meta["frameTimeSeconds"])
    task = args.task_id
    media = hashlib.md5(SOURCE_SHA256.encode(), usedforsecurity=False).hexdigest()
    compose = ["docker", "compose", "--project-name", args.project_name]

    def run(command, **kwargs):
        return subprocess.check_output(command, cwd=args.compose_dir, **kwargs)

    def sql(statement):
        return run(compose + ["exec", "-T", "mysql", "sh", "-c",
                   'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -N -B -h127.0.0.1 -uvideotrace videotrace'],
                   input=statement, text=True).strip()

    # Require the exact imported task and its unique published window before touching the object store.
    select = f"""SELECT w.seq FROM parse_timeline w JOIN parse_task t ON t.id=w.task_id
        JOIN media_file m ON m.id=t.media_id
        WHERE t.id={task} AND t.generation=w.generation AND w.generation=1 AND t.pipeline='timeline'
        AND t.status='SUCCEEDED' AND t.parse_version='caption-30s-v1' AND t.identifier='{media}'
        AND m.identifier=t.identifier AND m.object_key='benchmark-metadata/{media}'
        AND w.start_seconds<={moment} AND {moment}<w.end_seconds"""
    seq = int(sql(select))
    mapping = run(compose + ["port", "minio", "9000"], text=True).strip()
    if not re.fullmatch(r"127\.0\.0\.1:\d+", mapping):
        raise ValueError("The isolated MinIO endpoint must be bound to IPv4 loopback.")
    settings = json.loads(run(compose + ["config", "--format", "json"]))["services"]["minio"]["environment"]
    credentials = settings["MINIO_ROOT_USER"] + ":" + settings["MINIO_ROOT_PASSWORD"]
    if "\n" in credentials or "\r" in credentials:
        raise ValueError("Unexpected newline in MinIO credentials.")
    config = ('user = "' + credentials.replace('\\', '\\\\').replace('"', '\\"') + '"\n').encode()
    url = f"http://{mapping}/videotrace/{key}"
    signed = ["curl", "--config", "-", "--aws-sigv4", "aws:amz:us-east-1:s3", "--noproxy", "*",
              "--fail", "--silent", "--show-error"]
    with tempfile.NamedTemporaryFile(suffix=".jpg") as stream:
        stream.write(jpeg)
        stream.flush()
        run(signed + ["--upload-file", stream.name, "--header", "Content-Type: image/jpeg", url], input=config)
    if run(signed + [url], input=config) != jpeg:
        raise ValueError("MinIO JPEG differs from the local conversion.")

    # SQL updates commit together. A retry after a transient failure reuses the same immutable JPEG key.
    item = "JSON_OBJECT('type','FRAME','id','F0','frameIndex',0)"
    sql(f"""
        CREATE TEMPORARY TABLE attachment_guard (ok INT NOT NULL CHECK (ok=1));
        START TRANSACTION;
        SET @seq=NULL;
        {select.replace('SELECT w.seq FROM', 'SELECT w.seq INTO @seq FROM')} FOR UPDATE;
        INSERT INTO attachment_guard VALUES (@seq={seq});
        SELECT JSON_LENGTH(timeline,'$.frames') INTO @n FROM parse_task WHERE id={task};
        SELECT COUNT(*) INTO @frames FROM parse_evidence WHERE task_id={task} AND source='FRAME';
        SELECT JSON_CONTAINS(src,{item}) INTO @linked FROM parse_timeline
            WHERE task_id={task} AND generation=1 AND seq=@seq;
        INSERT INTO attachment_guard SELECT (@n=0 AND @frames=0 AND @linked=0) OR
            (@n=1 AND @frames=1 AND @linked=1 AND timeline->>'$.frames[0].objectKey'='{key}'
            AND timeline->'$.frames[0].timeSeconds'={moment} AND EXISTS(SELECT 1 FROM parse_evidence
            WHERE task_id={task} AND evidence_id='F0' AND source='FRAME' AND frame_index=0
            AND start_seconds={moment} AND end_seconds={moment}))
            FROM parse_task WHERE id={task};
        SELECT COUNT(*) INTO @pos FROM parse_evidence WHERE task_id={task} AND start_seconds<{moment};
        UPDATE parse_evidence SET entry_order=entry_order+1 WHERE task_id={task} AND @n=0
            AND entry_order>=@pos ORDER BY entry_order DESC;
        INSERT INTO parse_evidence(task_id,evidence_id,entry_order,source,start_seconds,end_seconds,frame_index)
            SELECT {task},'F0',@pos,'FRAME',{moment},{moment},0 WHERE @n=0;
        UPDATE parse_timeline SET src=JSON_ARRAY_APPEND(src,'$',{item})
            WHERE task_id={task} AND generation=1 AND seq=@seq AND @n=0;
        UPDATE parse_task SET timeline=JSON_SET(timeline,'$.frames',JSON_ARRAY(
            JSON_OBJECT('timeSeconds',{moment},'objectKey','{key}'))) WHERE id={task} AND @n=0;
        COMMIT;
    """)
    print(json.dumps(dict(taskId=task, generation=1, seq=seq, evidenceId="F0", frameIndex=0,
                          frameTimeSeconds=moment, sourceSha256=meta["sha256"],
                          jpegSha256=digest, jpegBytes=len(jpeg), objectKey=key)))


if __name__ == "__main__":
    main()
