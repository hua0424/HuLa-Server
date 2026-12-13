#!/usr/bin/env python3
"""Verify attachment expiry on fresh, disposable A/B replicas of one local V2 image."""
import argparse
import base64
from datetime import datetime, timedelta, timezone
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time
import uuid

SERVICES = ("replica-a", "replica-b")
DATA = b"attachment-ttl-check"
PNG = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/n9sAAAAASUVORK5CYII="
)
FORM = {"Content-Type": "multipart/form-data; boundary=v2-ttl-check"}


def record(**values):
    print(json.dumps(values), flush=True)


def request(port, method, path, status, *, token=None, payload=None, upload=None, error=None):
    headers = {"X-Request-Id": secrets.token_hex(12)}
    body = None
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if payload is not None:
        headers["Content-Type"] = "application/json"
        body = json.dumps(payload).encode()
    if upload is not None:
        headers.update(FORM)
        body = (b'--v2-ttl-check\r\nContent-Disposition: form-data; name="file"; filename="ttl.bin"\r\n'
                b"Content-Type: application/octet-stream\r\n\r\n" + upload + b"\r\n--v2-ttl-check--\r\n")
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
    try:
        conn.request(method, path, body, headers)
        response = conn.getresponse()
        raw = response.read()
        value = json.loads(raw) if raw and "application/json" in response.getheader("Content-Type", "") else raw
        code = value.get("error", {}).get("code") if isinstance(value, dict) else None
        replica = response.getheader("X-Aichat-Instance")
        request_id = response.getheader("X-Request-Id")
        record(method=method, path=path, replica=replica, status=response.status, error=code, requestId=request_id)
        assert request_id == headers["X-Request-Id"]
        assert (response.status, code) == (status, error), (method, path, response.status, code)
        return value, replica
    finally:
        conn.close()


def verify(compose, environment, overlay, image, image_id):
    def command(*args, **kwargs):
        return subprocess.run([*compose, *args], env=environment, text=True, check=True, **kwargs)

    def sql(query):
        return command("exec", "-T", "mysql", "sh", "-c",
                       'MYSQL_PWD="$MYSQL_PASSWORD" mysql -N -B -u"$MYSQL_USER" "$MYSQL_DATABASE"',
                       input=query, capture_output=True).stdout.strip()

    def restart(phase, ttl=None, clock=None):
        env = {}
        if ttl is not None:
            env["AICHAT_ATTACHMENT_TTL_SECONDS"] = str(ttl)
        first_start = not overlay.exists()
        if clock is not None:
            # New application sessions inherit the clock from this disposable MySQL instance.
            command("exec", "-T", "mysql", "sh", "-c", 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -N -B -uroot',
                    input=f"SET GLOBAL init_connect = 'SET timestamp = {clock}';", capture_output=True)
        # JSON is YAML-compatible, but Compose's !override tag requires YAML here.
        config = ["services:", "  minio:", "    ports: !reset []"]
        for service in SERVICES:
            config.extend([f"  {service}:", f"    image: {json.dumps(image)}",
                           '    ports: !override ["127.0.0.1::8080"]', f"    environment: {json.dumps(env)}"])
        overlay.write_text("\n".join(config) + "\n")
        record(phase=phase, ttl=ttl, sessionTimestamp=clock)
        recreate = [] if first_start else ["--no-deps", "--force-recreate"]
        command("up", "-d", "--no-build", "--pull", "never", "--wait", "--wait-timeout", "150", *recreate, *SERVICES)
        ports = [int(command("port", service, "8080", capture_output=True).stdout.rpartition(":")[2])
                 for service in SERVICES]
        for service in SERVICES:
            container = command("ps", "-q", service, capture_output=True).stdout.strip()
            actual = subprocess.check_output(["docker", "inspect", "-f", "{{.Image}}", container], text=True).strip()
            assert actual == image_id, (service, actual)
        return ports

    def upload_attachments(ports, room, seconds):
        rows = {}
        for port, replica in zip(ports, ("a", "b")):
            result, actual = request(port, "POST", room + "/attachments", 201, token=token, upload=DATA)
            assert actual == replica
            attachment = result["attachmentId"]
            assert re.fullmatch(r"att_[a-f0-9-]{36}", attachment)
            row = sql(f"SELECT uploaded_at,expires_at,TIMESTAMPDIFF(MICROSECOND,uploaded_at,expires_at) "
                      f"FROM attachment WHERE id='{attachment}';").split("\t")
            uploaded, expires, delta = row
            assert int(delta) == seconds * 1_000_000 and uploaded[-3:] == expires[-3:]
            projected = datetime.fromisoformat(result["expiresAt"].replace("Z", "+00:00"))
            assert projected == datetime.fromisoformat(expires).replace(tzinfo=timezone.utc)
            record(attachment=attachment, replica=replica, uploadedAt=uploaded, expiresAt=expires,
                   elapsedMicroseconds=int(delta), projectedExpiresAt=result["expiresAt"])
            rows[attachment] = expires
        return rows

    def unchanged(rows, phase):
        for attachment, expires in rows.items():
            actual = sql(f"SELECT expires_at FROM attachment WHERE id='{attachment}';")
            assert actual == expires
            record(phase=phase, attachment=attachment, storedExpiresAt=actual)

    def read(ports, attachment, status):
        path = f"/api/v2/attachments/{attachment}/content"
        for port, replica in zip(ports, ("a", "b")):
            raw, actual = request(port, "GET", path, status, token=token,
                                  error="ATTACHMENT_EXPIRED" if status == 410 else None)
            assert actual == replica
            if status == 200:
                assert raw == DATA
            _, actual = request(port, "HEAD", path, status, token=token)
            assert actual == replica

    def avatar_read(ports):
        for port, replica in zip(ports, ("a", "b")):
            raw, actual = request(port, "GET", avatar_path, 200)
            assert actual == replica and raw == PNG

    ports = restart("default")
    record(mysqlVersion=sql("SELECT VERSION();"))
    creds = {"username": "ttl-" + secrets.token_hex(6), "password": secrets.token_urlsafe(20)}
    request(ports[0], "POST", "/api/v2/auth/register", 201, payload={**creds, "displayName": "TTL sample"})
    login, _ = request(ports[0], "POST", "/api/v2/auth/login", 200, payload={**creds, "clientType": "WINDOWS"})
    token = login["accessToken"]
    group, _ = request(ports[0], "POST", "/api/v2/rooms/groups", 201, token=token, payload={"name": "TTL sample"})
    room = "/api/v2/rooms/" + group["roomId"]
    avatar, _ = request(ports[0], "POST", "/api/v2/assets/avatars", 201, token=token, upload=PNG)
    assert set(avatar) == {"avatarUrl"}
    avatar_path = avatar["avatarUrl"]
    request(ports[0], "PATCH", "/api/v2/me/profile", 200, token=token, payload=avatar)
    defaults = upload_attachments(ports, room, 259200)

    ports = restart("override", ttl=300)
    unchanged(defaults, "override")
    short = upload_attachments(ports, room, 300)
    sample = next(iter(short))
    request(ports[1], "POST", room + "/messages", 201, token=token, payload={
        "clientMessageId": str(uuid.uuid4()), "memberEpoch": "1", "kind": "FILE", "body": {"attachmentId": sample},
    })
    ports = restart("restored-default")
    unchanged(defaults | short, "restored-default")
    restored = upload_attachments(ports, room, 259200)
    read(ports, sample, 200)
    avatar_read(ports)

    for value, label in (("0", "zero"), ("-1", "negative"), ("", "empty"), ("oops", "text"),
                         ("1.5", "fractional"), ("2147483648", "overflow")):
        invalid = subprocess.run([*compose, "run", "--no-deps", "--rm", "-T",
                                  "-e", f"AICHAT_ATTACHMENT_TTL_SECONDS={value}", SERVICES[0]],
                                 env=environment, capture_output=True, text=True, timeout=90)
        diagnostic = "aichat.attachment.ttl-seconds must be a positive 32-bit integer"
        assert invalid.returncode != 0 and diagnostic in invalid.stdout + invalid.stderr, label
        record(phase="invalid-config", input=label, exitCode=invalid.returncode, diagnostic=diagnostic)

    for attachment in short:
        remaining = int(sql(f"SELECT TIMESTAMPDIFF(MICROSECOND,UTC_TIMESTAMP(3),expires_at) "
                            f"FROM attachment WHERE id='{attachment}';"))
        while remaining > 0:
            time.sleep(min(15, (remaining + 1000) / 1_000_000))
            remaining = int(sql(f"SELECT TIMESTAMPDIFF(MICROSECOND,UTC_TIMESTAMP(3),expires_at) "
                                f"FROM attachment WHERE id='{attachment}';"))
        record(phase="natural-expiry", attachment=attachment, mysqlUtcNow=sql("SELECT UTC_TIMESTAMP(3);"),
               storedExpiresAt=short[attachment], elapsedAfterExpiryMicroseconds=-remaining)
        read(ports, attachment, 410)
    for attachment in defaults | restored:
        read(ports, attachment, 200)
    unchanged(defaults | short | restored, "natural-expiry")
    avatar_read(ports)
    assert sql("SELECT COUNT(*) FROM attachment;") == "6"
    record(phase="natural-expiry", result="pass")

    # Use a still-live default-TTL row so natural expiry and cleanup cannot affect the boundary probe.
    sample, expires = next(iter(defaults.items()))
    expiry = datetime.fromisoformat(expires).replace(tzinfo=timezone.utc)
    for phase, delta, status in (("one-ms-before", 1, 200), ("exact-expiry", 0, 410)):
        point = expiry - timedelta(milliseconds=delta)
        clock = f"{int(point.timestamp())}.{point.microsecond // 1000:03d}"
        ports = restart(phase, clock=clock)
        now = sql("SELECT UTC_TIMESTAMP(3);")
        assert now == point.isoformat(sep=" ", timespec="milliseconds")
        record(phase=phase, mysqlUtcNow=now, storedExpiresAt=expires)
        read(ports, sample, status)
        avatar_read(ports)
    unchanged(defaults | short | restored, "controlled-clock")
    record(result="pass", ordinaryRows=6, avatarRowsInAttachmentTable=0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("image", help="local candidate image tag or digest")
    args = parser.parse_args()
    image_id, revision = subprocess.check_output(
        ["docker", "image", "inspect", "--format", '{{.Id}} {{index .Config.Labels "org.opencontainers.image.revision"}}',
         args.image], text=True).split()
    assert re.fullmatch(r"[a-f0-9]{40}", revision), "image requires a full revision label"
    record(image=args.image, imageId=image_id, revision=revision)
    environment = {key: value for key, value in os.environ.items() if not key.startswith(("COMPOSE_", "V2_"))}
    with tempfile.TemporaryDirectory(prefix="v2-attachment-ttl-") as temp:
        directory = Path(temp)
        env_file = directory / "verify.env"
        names = ("DB_PASSWORD", "DB_ROOT_PASSWORD", "PROXY_SECRET", "INTERNAL_SECRET", "STORAGE_SECRET_KEY", "MINIO_ROOT_PASSWORD")
        env_file.write_text("".join(f"V2_{name}={secrets.token_hex(20)}\n" for name in names))
        overlay = directory / "verify.yml"
        base = Path(__file__).resolve().parents[1] / "docker-compose.dev.yml"
        compose = ["docker", "compose", "-p", "v2-ttl-" + secrets.token_hex(8), "--env-file", str(env_file),
                   "-f", str(base), "-f", str(overlay)]
        try:
            verify(compose, environment, overlay, args.image, image_id)
        finally:
            if overlay.exists():
                subprocess.run([*compose, "down", "-v", "--remove-orphans"], env=environment, check=True)


if __name__ == "__main__":
    main()
