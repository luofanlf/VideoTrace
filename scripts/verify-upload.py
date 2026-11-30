#!/usr/bin/env python3
"""Exercise VideoTrace via its real HTTP API, using new synthetic data on each run."""

import argparse
import hashlib
import json
import os
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen


CHUNK_SIZE = 5 * 1024 * 1024


def md5(data):
    return hashlib.md5(data).hexdigest()


class VerificationError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise VerificationError(message)


class API:
    def __init__(self, address):
        self.base = address.rstrip("/") + "/api/upload/"

    def post(self, endpoint, content, content_type):
        request = Request(
            self.base + endpoint, data=content, method="POST",
            headers={"Content-Type": content_type},
        )
        try:
            with urlopen(request, timeout=60) as response:
                status, body = response.status, response.read()
        except HTTPError as exc:
            status, body = exc.code, exc.read()
        if body:
            try:
                body = json.loads(body)
            except (UnicodeDecodeError, ValueError):
                body = body[:400].decode(errors="replace")
        return status, body

    def json(self, endpoint, payload):
        return self.post(endpoint, json.dumps(payload).encode(), "application/json")

    def check(self, identifier, name, data):
        status, body = self.json("check", {
            "identifier": identifier, "filename": name, "totalSize": len(data),
            "totalChunks": (len(data) + CHUNK_SIZE - 1) // CHUNK_SIZE,
        })
        require(200 <= status < 300 and isinstance(body, dict),
                f"check returned HTTP {status}: {body!r}")
        return body

    def chunk(self, identifier, number, data, checksum=None):
        boundary = "videotrace-" + uuid.uuid4().hex
        marker = ("--" + boundary).encode()
        form = []
        for key, value in (
            ("identifier", identifier), ("chunkNumber", str(number)),
            ("chunkMd5", checksum or md5(data)),
        ):
            form.extend((marker, f'Content-Disposition: form-data; name="{key}"'.encode(),
                         b"", value.encode()))
        form.extend((marker, b'Content-Disposition: form-data; name="file"; filename="part.bin"',
                     b'Content-Type: application/octet-stream', b'', data, marker + b'--', b''))
        return self.post("chunk", b'\r\n'.join(form), "multipart/form-data; boundary=" + boundary)

    def merge(self, identifier):
        return self.json("merge", {"identifier": identifier})


def retry_contention(call):
    """Only a known lock conflict is retryable in a positive-flow assertion."""
    for attempt in range(12):
        status, body = call()
        if status not in (409, 423) or attempt == 11:
            return status, body
        time.sleep(min(0.1 * (attempt + 1), 0.8))


def success(result, action):
    status, body = result
    require(200 <= status < 300, f"{action} returned HTTP {status}: {body!r}")
    return body


def rejected(result, action):
    status, body = result
    require(400 <= status < 500, f"{action} should be rejected, got HTTP {status}: {body!r}")


def completed(body):
    require(isinstance(body, dict) and body.get("status") == "COMPLETED",
            f"expected COMPLETED response: {body!r}")
    media_id = body.get("mediaId")
    require(type(media_id) is int and media_id > 0, f"invalid mediaId: {body!r}")
    return media_id


def verify_multipart(api, run):
    data = os.urandom(3 * CHUNK_SIZE + 371)
    name = f"verify-{run}.mp4"
    identifier = md5(data)
    parts = [data[i:i + CHUNK_SIZE] for i in range(0, len(data), CHUNK_SIZE)]
    check = lambda: api.check(identifier, name, data)

    first = check()
    require(first.get("status") == "NEW" and first.get("uploadedChunks") == [],
            f"new data must start with no chunks: {first!r}")
    rejected(api.chunk(identifier, 2, parts[2], md5(b"wrong digest")), "bad chunk MD5")
    require(check().get("uploadedChunks") == [], "bad chunk credited in Redis")
    print("PASS new upload and rejection of corrupted chunk", flush=True)

    success(api.chunk(identifier, 2, parts[2]), "out-of-order chunk #2")
    success(api.chunk(identifier, 2, parts[2]), "repeated chunk #2")
    partial = check()
    require(partial.get("status") == "UPLOADING" and partial.get("uploadedChunks") == [2],
            f"partial progress was not preserved and deduplicated: {partial!r}")
    rejected(api.merge(identifier), "merge with missing parts")
    require(check().get("uploadedChunks") == [2], "premature merge changed partial progress")
    print("PASS out-of-order pause/resume, part retry and incomplete merge rejection", flush=True)

    # The caller lost all local progress. Schedule only indexes the check response lacks.
    missing = sorted(set(range(len(parts))) - set(partial["uploadedChunks"]))
    with ThreadPoolExecutor(max_workers=3) as pool:
        pending = {i: pool.submit(retry_contention,
                                  lambda i=i: api.chunk(identifier, i, parts[i])) for i in missing}
        for number, future in pending.items():
            success(future.result(), f"parallel upload #{number}")
    require(sorted(check()["uploadedChunks"]) == list(range(len(parts))),
            "uploaded index set is incomplete after parallel uploads")

    meet = Barrier(2)
    def merge_simultaneously():
        meet.wait(timeout=10)
        return success(retry_contention(lambda: api.merge(identifier)), "concurrent merge")

    with ThreadPoolExecutor(max_workers=2) as pool:
        results = [pool.submit(merge_simultaneously) for _ in range(2)]
        media_ids = [completed(result.result()) for result in results]
    require(media_ids[0] == media_ids[1], f"concurrent merge created different records: {media_ids}")
    require(completed(success(api.merge(identifier), "repeated merge")) == media_ids[0],
            "merge after a lost response changed mediaId")
    require(completed(api.check(identifier, "renamed-" + name, data)) == media_ids[0],
            "same content under another name missed instant deduplication")
    print(f"PASS 3 parallel workers, ordered merge, duplicate merge and instant hit (mediaId={media_ids[0]})",
          flush=True)


def verify_final_checksum(api, run):
    good = os.urandom(703)
    wrong = bytes([good[0] ^ 1]) + good[1:]
    identifier = md5(good)
    check = lambda: api.check(identifier, f"verify-small-{run}.mp4", good)
    require(check().get("status") == "NEW", "small file was not registered as new")
    success(api.chunk(identifier, 0, wrong), "individually valid part with wrong whole-file hash")
    rejected(api.merge(identifier), "whole-file MD5 mismatch")
    recovered = check()
    require(recovered.get("status") in ("NEW", "UPLOADING") and not recovered.get("mediaId"),
            f"whole-file mismatch became visible as completed: {recovered!r}")
    require(recovered.get("uploadedChunks") == [],
            f"corrupt chunks were still offered as resumable: {recovered!r}")
    success(api.chunk(identifier, 0, good), "replacement chunk")
    media_id = completed(success(api.merge(identifier), "merge after whole-file mismatch"))
    require(completed(check()) == media_id, "recovered small file is not readable through check")
    print(f"PASS whole-file mismatch rejection, clean retry and single small part (mediaId={media_id})",
          flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:19090",
                        help="running VideoTrace server (default: %(default)s)")
    api = API(parser.parse_args().base_url)
    run = uuid.uuid4().hex
    verify_multipart(api, run)
    verify_final_checksum(api, run)


if __name__ == "__main__":
    try:
        main()
    except (VerificationError, URLError, OSError) as error:
        print(f"FAIL {error}", file=sys.stderr)
        sys.exit(1)
