#!/usr/bin/env python3
"""Replay M3 against the disposable v2-m3-544 Compose project and frozen plugins-mock."""
import argparse
import asyncio
import concurrent.futures
import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import signal
import subprocess
import tempfile
import time
import threading
import uuid

import pymysql
import requests
from redis import Redis
import websocket
from websockets.asyncio.client import connect
from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

A, B = [f"http://127.0.0.1:{port}" for port in (30480, 30481)]
MOCK = Path(os.environ["V2_M3_MOCK"]).resolve()
APP_B = "v2-m3-544-replica-b-1"
BATCH = secrets.token_hex(4)
TARGET = 30483
API_TARGET = B
DROP = set()
DROP_RECEIPT_EPOCHS = set()
FAULTS = {}
CONTROL = {}
LOOP = None
PEERS = {}
FRAMES = []
EVIDENCE_LOCK = threading.Lock()


def evidence(**event):
    now = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="milliseconds")
    with EVIDENCE_LOCK:
        print(json.dumps({"utc": now, "batch": BATCH, **event}, ensure_ascii=False), flush=True)


def request(method, path, expected=200, *, root=A, token=None, data=None, **kwargs):
    headers = {"X-Request-Id": secrets.token_hex(8), **kwargs.pop("headers", {})}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    payload = None if data is None else json.dumps(data, ensure_ascii=False).encode()
    if payload is not None:
        headers["Content-Type"] = "application/json"
    response = requests.request(method, root + path, data=payload, headers=headers, timeout=25, **kwargs)
    body = response.json() if response.content and "application/json" in response.headers.get("content-type", "") else response.content
    error = body.get("error", {}) if isinstance(body, dict) else None
    evidence(kind="http", method=method, path=path.split("?")[0], status=response.status_code,
             pod=response.headers.get("X-Aichat-Instance"), code=error.get("code") if isinstance(error, dict) else error,
             requestId=response.headers.get("X-Request-Id"))
    allowed = expected if isinstance(expected, tuple) else (expected,)
    assert response.status_code in allowed, (method, path, response.status_code, allowed, error)
    return body


def api(method, path, expected=200, **kwargs):
    return request(method, "/api/v2" + path, expected, **kwargs)


def control(actor, method, path, expected=200, data=None):
    return request(method, f"/instances/{actor}{path}", expected, root=CONTROL["url"], data=data)


def bridge_address(service):
    return subprocess.check_output(["docker", "inspect", f"v2-m3-544-{service}-1", "--format",
                                    "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}"],
                                   text=True, timeout=15).strip()


MYSQL = bridge_address("mysql")
REDIS = Redis(host=bridge_address("redis"), decode_responses=True, socket_timeout=8)


def sql(query):
    with pymysql.connect(host=MYSQL, user="aichat_v2", password=os.environ["V2_DB_PASSWORD"],
                         database="aichat_v2", connect_timeout=5, read_timeout=8, autocommit=True) as db:
        with db.cursor() as cursor:
            cursor.execute(query)
            return "\n".join("\t".join(str(value) for value in row) for row in cursor.fetchall())


def redis(*args):
    value = REDIS.execute_command(*args)
    return "" if value is None else str(value)


def account(name):
    data = {"username": f"m3-{BATCH}-{name}", "password": secrets.token_urlsafe(18), "displayName": name}
    identity = api("POST", "/auth/register", 201, data=data)["account"]["id"]
    token = api("POST", "/auth/login", data={**data, "clientType": "WINDOWS"})["accessToken"]
    return identity, token


def instance(token, name):
    row = api("POST", "/aiclaw/instances", 201, token=token, data={"displayName": name, "persona": "fixture"})
    return {key: row[key] for key in ("aiclawId", "instanceSecret")}


def wait_until(fetch, accepted=bool, timeout=40):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        found = fetch()
        if accepted(found):
            return found
        time.sleep(.4)
    raise AssertionError(f"timed out at {found!r}")


class MockHttpProxy(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        pass

    def handle(self):
        try:
            super().handle()
        except (BrokenPipeError, ConnectionResetError):
            pass

    def forward(self):
        if not self.path.startswith("/api/v2/"):
            self.send_error(404)
            return
        payload = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        upstream = API_TARGET
        headers = {name: self.headers[name] for name in ("Authorization", "Content-Type", "Range") if name in self.headers}
        headers["Accept-Encoding"] = "identity"
        try:
            response = requests.request(self.command, upstream + self.path, data=payload, headers=headers, timeout=7)
        except requests.RequestException:
            self.send_error(502)
            return
        self.send_response(response.status_code)
        for name in ("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "X-Request-Id", "Cache-Control"):
            if name in response.headers:
                self.send_header(name, response.headers[name])
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(response.content)
        evidence(kind="plugin-http", method=self.command, path=self.path.split("?")[0], status=response.status_code,
                 pod=response.headers.get("X-Aichat-Instance"), requestId=response.headers.get("X-Request-Id"))

    do_POST = do_GET = do_HEAD = forward


async def proxy(client):
    target = TARGET
    async with connect(f"ws://127.0.0.1:{target}/ws/plugin", proxy=None, max_size=3_000_000) as upstream:
        state = {}
        async def pipe(source, destination, down):
            async for raw in source:
                frame = json.loads(raw)
                typ, data = frame["type"], frame.get("payload", {})
                if down and typ == "ws.ready":
                    state["actor"] = data["actorId"]
                    state["epoch"] = data["connectionEpoch"]
                    PEERS[state["actor"]] = (client, data["connectionEpoch"], upstream)
                if down and typ == "aiclaw.trigger":
                    actor, delivery = data["targetAiclawId"], data["deliveryId"]
                    label = data["message"].get("body", {}).get("text", "attachment")
                    fault = FAULTS.pop(label, None)
                    if fault is not None:
                        await asyncio.to_thread(control, actor, "POST", f"/deliveries/{delivery}/fault", 200, fault)
                if typ not in {"ws.ping", "ws.pong", "ws.auth"}:
                    event = {"kind": "frame", "direction": "down" if down else "up", "type": typ,
                             "actor": state.get("actor"), "pod": "a" if target == 30482 else "b",
                             "connectionEpoch": state.get("epoch"), "handoverDeadline": data.get("handoverDeadline"),
                             "deliveryId": data.get("deliveryId"), "runId": data.get("runId"),
                             "state": data.get("state"), "requestId": frame.get("requestId")}
                    FRAMES.append(event)
                    evidence(**event)
                dropped_receipt = typ == "aiclaw.receipt" and state.get("epoch") in DROP_RECEIPT_EPOCHS
                if typ not in DROP and not dropped_receipt:
                    await destination.send(raw)
        tasks = [asyncio.create_task(pipe(client, upstream, False)),
                 asyncio.create_task(pipe(upstream, client, True))]
        try:
            done, pending = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            for task in pending:
                task.cancel()
            for task in done:
                try:
                    task.result()
                except ConnectionClosed:
                    pass
        finally:
            if state.get("actor") in PEERS and PEERS[state["actor"]][0] is client:
                del PEERS[state["actor"]]


def start_mock(config, folder):
    config_file = folder / "config.json"
    config_file.write_text(json.dumps(config))
    config_file.chmod(0o600)
    log = folder / ("mock-" + secrets.token_hex(3) + ".jsonl")
    with log.open("w") as output:
        process = subprocess.Popen(["npm", "start", "--", str(config_file)], cwd=MOCK,
                                   stdout=output, stderr=subprocess.STDOUT, start_new_session=True)
    def control_url():
        for line in log.read_text().splitlines():
            if '"control_listening"' in line:
                return f"http://127.0.0.1:{json.loads(line)['address']['port']}"
        if process.poll() is not None:
            raise AssertionError(log.read_text())
    CONTROL["url"] = wait_until(control_url)
    return process


def stop_mock(process):
    if process.poll() is None:
        os.killpg(process.pid, signal.SIGTERM)
        try:
            process.wait(timeout=25)
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait(timeout=15)


def send(token, room, label, actors, epoch="1", kind="TEXT", body=None):
    return api("POST", f"/rooms/{room}/messages", 201, token=token,
               data={"clientMessageId": str(uuid.uuid4()), "memberEpoch": epoch, "kind": kind,
                     "body": body if body is not None else {"text": label}, "mentions": actors})


def run_row(delivery):
    row = sql(f"SELECT IFNULL(run_id,''),state FROM aiclaw_task WHERE delivery_id='{delivery}'")
    return row.split("\t")


def result(text):
    return {"state": "COMPLETED", "result": {"kind": "TEXT", "body": {"text": text}}}


def assert_count(actor, delivery, starts, state, reply_count):
    samples = control(actor, "GET", "/metrics")
    samples = samples.get("deliveries", samples)
    item = samples.get(delivery, {})
    counts = {key: item.get(key, 0) for key in ("triggerReceivedCount", "frameworkStartCount", "resultSubmittedCount")}
    run, actual = run_row(delivery)
    replies = int(sql(f"SELECT COUNT(*) FROM chat_message WHERE source_run_id='{run}'")) if run else 0
    assert actual == state and counts["frameworkStartCount"] == starts and replies == reply_count, (actual, counts, replies)
    evidence(kind="counts", deliveryId=delivery, runId=run or None, state=actual, replyRows=replies, **counts)


def online(actor):
    status = request("GET", "/status", root=CONTROL["url"])["instances"]
    return next(row for row in status if row["aiclawId"] == actor)


def delivery(token, room, actor, label, fault=None, epoch="1"):
    if fault:
        FAULTS[label] = fault
    return send(token, room, label, [actor], epoch)["deliveries"][0]["deliveryId"]


def await_state(delivery_id, state, timeout=40):
    return wait_until(lambda: run_row(delivery_id), lambda row: row[1] == state, timeout)[0]


def t05(owner, room, alpha, beta, gamma):
    control(beta, "POST", "/disconnect", data={})
    control(gamma, "POST", "/disconnect", data={})
    wait_until(lambda: all(not redis("GET", f"aichat:v2:pconn:{actor}") for actor in (beta, gamma)))
    redis("SET", f"aichat:v2:pconn:{gamma}", '{"connectionEpoch":"ambiguous","podUid":"b"}', "EX", "40")
    FAULTS["three-targets"] = {"dropReceipt": True, "hold": True}
    tasks = send(owner, room, "three-targets", [alpha, beta, gamma])["deliveries"]
    by_actor = {task["targetAiclawId"]: task["deliveryId"] for task in tasks}
    online_delivery = by_actor[alpha]
    await_state(online_delivery, "QUEUED")
    wait_until(lambda: control(alpha, "GET", "/metrics").get(online_delivery, {}).get("frameworkStartCount") == 1)
    assert_count(alpha, online_delivery, 1, "QUEUED", 0)
    assert_count(beta, by_actor[beta], 0, "OFFLINE", 0)
    assert_count(gamma, by_actor[gamma], 0, "ROUTE_UNCERTAIN", 0)
    redis("DEL", f"aichat:v2:pconn:{gamma}")

    no_ack = delivery(owner, room, alpha, "drop-ack", {"dropAck": True})
    wait_until(lambda: any(f["deliveryId"] == no_ack and f["type"] == "aiclaw.receipt.query" for f in FRAMES))
    moved_epoch = PEERS[alpha][1]
    control(alpha, "POST", "/reconnect", data={})
    wait_until(lambda: alpha in PEERS and PEERS[alpha][1] != moved_epoch)
    _, epoch, upstream = PEERS[alpha]
    asyncio.run_coroutine_threadsafe(upstream.send(json.dumps({
        "v": 2, "type": "aiclaw.received", "requestId": "test-rebound-ack",
        "payload": {"deliveryId": no_ack, "connectionEpoch": epoch},
    })), LOOP).result(timeout=10)
    wait_until(lambda: any(f["deliveryId"] == no_ack and f["state"] == "NOT_FOUND"
                           and f["requestId"] == "test-rebound-ack" for f in FRAMES))
    assert_count(alpha, no_ack, 0, "PENDING_HANDOVER", 0)
    lost_epoch = PEERS[alpha][1]
    DROP_RECEIPT_EPOCHS.add(lost_epoch)
    reattach = delivery(owner, room, alpha, "reconnect-receipt", {"hold": True})
    await_state(reattach, "QUEUED")
    wait_until(lambda: any(f["deliveryId"] == reattach and f["type"] == "aiclaw.receipt" for f in FRAMES))
    control(alpha, "POST", "/reconnect", data={})
    wait_until(lambda: alpha in PEERS and PEERS[alpha][1] != lost_epoch)
    DROP_RECEIPT_EPOCHS.remove(lost_epoch)
    wait_until(lambda: any(f["deliveryId"] == reattach and f["type"] == "aiclaw.receipt.query"
                           and f["connectionEpoch"] != lost_epoch for f in FRAMES))
    wait_until(lambda: control(alpha, "GET", "/metrics").get(reattach, {}).get("frameworkStartCount") == 1)
    assert_count(alpha, reattach, 1, "QUEUED", 0)
    late = delivery(owner, room, alpha, "late-ack", {"ackDelayMs": 70000})
    wait_until(lambda: any(f["deliveryId"] == late and f["type"] == "aiclaw.trigger" for f in FRAMES))
    DROP.add("aiclaw.trigger")
    lost = delivery(owner, room, alpha, "lost-frames")
    wait_until(lambda: any(f["deliveryId"] == lost and f["type"] == "aiclaw.trigger" for f in FRAMES))
    DROP.remove("aiclaw.trigger")
    assert_count(alpha, no_ack, 0, "PENDING_HANDOVER", 0)
    assert_count(alpha, lost, 0, "PENDING_HANDOVER", 0)
    for current in (late, no_ack, lost):
        await_state(current, "DELIVERY_EXPIRED", 130)
        assert_count(alpha, current, 0, "DELIVERY_EXPIRED", 0)

    for current in (online_delivery, reattach):
        control(alpha, "POST", f"/deliveries/{current}/finish", data={"state": "NO_REPLY"})
        await_state(current, "NO_REPLY")
    evidence(kind="pass", case="T05")


def t06(owner, room, alpha, credential):
    control(alpha, "POST", "/drop-config-update", data={})
    profile = api("PATCH", f"/aiclaw/instances/{alpha}", token=owner, data={"persona": "updated fixture"})
    run_delivery = delivery(owner, room, alpha, "long", {"queued": True, "hold": True})
    run = await_state(run_delivery, "QUEUED")
    wait_until(lambda: online(alpha).get("configVersion") == profile["configVersion"])
    control(alpha, "POST", f"/deliveries/{run_delivery}/run", data={})
    request("POST", "/advance", root=CONTROL["url"], data={"ms": 14400000})
    await_state(run_delivery, "RUNNING")
    key = f"aichat:v2:runhb:{run}"
    control(alpha, "POST", f"/deliveries/{run_delivery}/fault", data={"pauseHeartbeat": True})
    wait_until(lambda: int(redis("HGET", key, "progressSeq") or 0) >= 240, timeout=55)
    evidence(kind="heartbeat-count", runId=run, accepted=int(redis("HGET", key, "progressSeq")))
    status_path = f"/rooms/{room}/aiclaw-tasks/status"
    message_id = sql(f"SELECT message_id FROM aiclaw_task WHERE delivery_id='{run_delivery}'")
    def state():
        return api("POST", status_path, token=owner, data={"messageIds": [message_id]})["items"][0]
    old = datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(seconds=181)
    redis("HSET", key, "lastHeartbeatAt", old.isoformat())
    assert state()["awaitingConfirmation"]
    control(alpha, "POST", f"/deliveries/{run_delivery}/fault", data={"pauseHeartbeat": False})
    request("POST", "/advance", root=CONTROL["url"], data={"ms": 60000})
    wait_until(state, lambda task: not task["awaitingConfirmation"])
    inline = "界" * 87381 + "x"
    plugin_token = api("POST", "/plugin/session", root=B, data=credential)["accessToken"]
    oversized = api("POST", f"/plugin/runs/{run}/result", 400, root=B, token=plugin_token,
                    data={**result(inline + "x"), "connectionEpoch": PEERS[alpha][1]})
    assert oversized["error"]["code"] == "INVALID_ARGUMENT"
    control(alpha, "POST", f"/deliveries/{run_delivery}/finish", data=result(inline))
    await_state(run_delivery, "COMPLETED")
    size = int(sql("SELECT OCTET_LENGTH(JSON_UNQUOTE(JSON_EXTRACT(body_json,'$.text'))) "
                   f"FROM chat_message WHERE source_run_id='{run}'"))
    assert size == 262144
    evidence(kind="inline-bytes", runId=run, bytes=size)
    assert_count(alpha, run_delivery, 1, "COMPLETED", 1)
    for payload in ({"state": "FAILED", "failureCode": "FIXTURE_FAILURE"}, {"state": "CANCELLED"}):
        current = delivery(owner, room, alpha, payload["state"], {"outcome": payload})
        await_state(current, payload["state"])
        assert_count(alpha, current, 1, payload["state"], 0)
    evidence(kind="pass", case="T06-heartbeat-profile-terminal")


def chat_connect(token):
    ticket = api("POST", "/realtime/tickets", root=B, token=token, data={"channel": "chat"})["ticket"]
    socket = websocket.create_connection("ws://127.0.0.1:30483/ws/chat", timeout=12, suppress_origin=True)
    socket.send(json.dumps({"v": 2, "type": "ws.auth", "payload": {"ticket": ticket}}))
    assert json.loads(socket.recv())["type"] == "ws.ready"
    return socket


def public_status(socket, message, expected):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        frame = json.loads(socket.recv())
        data = frame["payload"]
        assert frame["type"] != "chat.task.updated"
        if frame["type"] != "chat.run.status" or data["messageId"] != message:
            continue
        assert data["state"] == expected and "runId" not in data and "deliveryId" not in data
        evidence(kind="human-frame", type=frame["type"], messageId=message, state=expected, version=data["version"])
        return
    raise AssertionError(f"missing public status {expected}")


def t07(owner, outsider, room, alpha, credential, observer):
    current = delivery(owner, room, alpha, "race", {"hold": True, "holdResult": True})
    run = await_state(current, "QUEUED")
    message = sql(f"SELECT message_id FROM aiclaw_task WHERE delivery_id='{current}'")
    public_status(observer, message, "BUSY")
    outcome = result("result-race")
    control(alpha, "POST", f"/deliveries/{current}/finish", data=outcome)
    refresh = f"/rooms/{room}/runs/{run}/refresh"
    api("POST", refresh, 404, token=outsider, data={})
    prior = int(sql(f"SELECT last_seq FROM room WHERE id='{room}'"))
    with concurrent.futures.ThreadPoolExecutor() as pool:
        other = pool.submit(api, "POST", refresh, token=owner, data={})
        wait_until(lambda: any(f["type"] == "run.query" and f["runId"] == run for f in FRAMES), timeout=7)
        control(alpha, "POST", f"/deliveries/{current}/flush", data={})
        reply = other.result()
    assert reply["state"] == "COMPLETED"
    assert int(reply["replySeq"]) == prior + 1
    assert int(sql(f"SELECT last_seq FROM room WHERE id='{room}'")) == prior + 1
    assert_count(alpha, current, 1, "COMPLETED", 1)
    public_status(observer, message, "DONE")
    token = api("POST", "/plugin/session", root=B, data=credential)["accessToken"]
    path = f"/plugin/runs/{run}/result"
    epoch = PEERS[alpha][1]
    assert api("POST", path, root=B, token=token, data={**outcome, "connectionEpoch": epoch})["replyMessageId"] == reply["replyMessageId"]
    conflict = api("POST", path, 409, root=B, token=token, data={**result("different"), "connectionEpoch": epoch})
    assert conflict["error"]["code"] == "RUN_RESULT_CONFLICT"
    path = f"/aiclaw/{alpha}/history/sessions"
    control(alpha, "POST", "/history", data={"roomId": "archived-room", "runId": "archived-run",
                                           "outcome": result("archived fixture")})
    sessions = api("GET", path, token=owner)["items"]
    records = [record for session in sessions for record in
               api("GET", f"{path}/{session['sessionRef']}/records", token=owner)["items"]]
    assert any(record["runId"] == "archived-run" and record["text"] == "[REDACTED]" for record in records)
    api("GET", path, 404, token=outsider)
    DROP.add("history.sessions.result")
    try:
        before = time.monotonic()
        err = api("GET", path, 504, token=owner)
        assert err["error"]["code"] == "HISTORY_QUERY_TIMEOUT" and 7.5 <= time.monotonic() - before <= 10
    finally:
        DROP.remove("history.sessions.result")
    control(alpha, "POST", "/disconnect", data={})
    wait_until(lambda: not online(alpha)["connected"])
    wait_until(lambda: not redis("GET", f"aichat:v2:pconn:{alpha}"))
    assert api("GET", path, 503, token=owner)["error"]["code"] == "AICLAW_OFFLINE"
    control(alpha, "POST", "/reconnect", data={})
    wait_until(lambda: online(alpha)["connected"])
    evidence(kind="pass", case="T07")
    return current, run, reply["replyMessageId"]


def group_member(owner, user, token, room):
    invite = api("POST", f"/rooms/{room}/invites", 201, token=owner, data={"targetUserId": user})
    api("PUT", "/room-invites/" + invite["inviteId"] + "/decision", token=token, data={"decision": "accept"})


def t10(owner, member_id, member, room, alpha, credential, completed, attachment_ref):
    current = delivery(member, room, alpha, "revoke", {"hold": True})
    run = await_state(current, "QUEUED")
    wait_until(lambda: control(alpha, "GET", "/metrics").get(current, {}).get("frameworkStartCount") == 1)
    request("POST", "/advance", root=CONTROL["url"], data={"ms": 7200000})
    await_state(current, "RUNNING")
    api("DELETE", f"/rooms/{room}/members/{member_id}", token=owner)
    group_member(owner, member_id, member, room)
    control(alpha, "POST", f"/deliveries/{current}/finish", data=result("revoked"))
    await_state(current, "REJECTED_PERMISSION")
    api("POST", f"/rooms/{room}/runs/{run}/refresh", 404, token=member, data={})
    assert_count(alpha, current, 1, "REJECTED_PERMISSION", 0)
    api("DELETE", f"/rooms/{room}/members/{alpha}", token=owner)
    rejoined = api("POST", f"/rooms/{room}/invites", token=owner, data={"targetUserId": alpha})
    assert rejoined["memberEpoch"] == "2"
    delivery_id, attachment_id = attachment_ref
    control(alpha, "GET", f"/attachments/{delivery_id}/{attachment_id}", expected=404)
    done_delivery, done_run, reply = completed
    client_id = sql("SELECT r.client_message_id FROM client_send_receipt r JOIN aiclaw_task t "
                    f"ON r.message_id=t.message_id WHERE t.delivery_id='{done_delivery}'")
    replay = api("POST", f"/rooms/{room}/messages", token=owner,
                 data={"clientMessageId": client_id, "memberEpoch": "1", "kind": "TEXT",
                       "body": {"text": "race"}, "mentions": [alpha]})
    assert replay["deliveries"] == []
    api("POST", f"/rooms/{room}/runs/{done_run}/refresh", 404, token=owner, data={})
    token = api("POST", "/plugin/session", root=B, data=credential)["accessToken"]
    api("POST", f"/plugin/runs/{done_run}/result", 404, root=B, token=token,
        data={**result("result-race"), "connectionEpoch": PEERS[alpha][1]})
    assert sql(f"SELECT reply_message_id FROM aiclaw_task WHERE run_id='{done_run}'") == reply
    assert_count(alpha, done_delivery, 1, "COMPLETED", 1)
    evidence(kind="pass", case="T10-revocation")


def failover(owner, room, actor):
    global TARGET, API_TARGET
    current = delivery(owner, room, actor, "failover", {"hold": True})
    await_state(current, "QUEUED")
    wait_until(lambda: control(actor, "GET", "/metrics").get(current, {}).get("frameworkStartCount") == 1)
    before = PEERS[actor][1]
    TARGET, API_TARGET = 30482, A
    killer = subprocess.Popen(["docker", "kill", APP_B], stdout=subprocess.DEVNULL)
    try:
        wait_until(lambda: actor not in PEERS or PEERS[actor][1] != before, timeout=180)
        if not online(actor)["connected"]:
            control(actor, "POST", "/reconnect", data={})
        wait_until(lambda: actor in PEERS and PEERS[actor][1] != before, timeout=60)
        assert json.loads(redis("GET", f"aichat:v2:pconn:{actor}"))["podUid"] == "a"
        control(actor, "POST", f"/deliveries/{current}/finish", data=result("after replica failure"))
        await_state(current, "COMPLETED")
        assert_count(actor, current, 1, "COMPLETED", 1)
        def killed():
            try:
                value = subprocess.check_output(
                    ["docker", "inspect", APP_B, "--format", "{{.State.Running}} {{.State.OOMKilled}} {{.State.ExitCode}}"],
                    text=True, timeout=10)
                return value.strip() == "false false 137"
            except (subprocess.TimeoutExpired, subprocess.CalledProcessError):
                return False
        wait_until(killed, timeout=300)
        evidence(kind="pass", case="T06-replica-failover", killedPod="b", replacementPod="a", exitCode=137)
    finally:
        try:
            killer.wait(timeout=180)
        except subprocess.TimeoutExpired:
            killer.terminate()
        subprocess.run(["docker", "start", APP_B], check=True, capture_output=True, timeout=240)
        def ready():
            try:
                return requests.get(B + "/health/ready", timeout=3).ok
            except requests.RequestException:
                return False
        wait_until(ready, timeout=360)
        TARGET, API_TARGET = 30483, B
    control(actor, "POST", "/reconnect", data={})
    wait_until(lambda: (route := redis("GET", f"aichat:v2:pconn:{actor}")) and json.loads(route)["podUid"] == "b")


def attachment(owner, room, actor):
    resource = api("POST", f"/rooms/{room}/attachments", 201, token=owner,
                   files={"file": ("fixture.txt", b"0123456789", "text/plain")})
    attachment_id = resource["attachmentId"]
    expires = datetime.datetime.fromisoformat(resource["expiresAt"])
    assert 71.9 < (expires - datetime.datetime.now(datetime.timezone.utc)).total_seconds() / 3600 <= 72.1
    sent = send(owner, room, "attachment", [actor], kind="FILE", body={"attachmentId": attachment_id})
    delivery_id = sent["deliveries"][0]["deliveryId"]
    await_state(delivery_id, "NO_REPLY")
    endpoint = f"/instances/{actor}/attachments/{delivery_id}/{attachment_id}"
    assert request("GET", endpoint, 206, root=CONTROL["url"], headers={"Range": "bytes=2-4"}) == b"234"
    request("HEAD", endpoint, root=CONTROL["url"], headers={"Range": "bytes=2-4"})
    control(actor, "GET", f"/attachments/unknown-delivery/{attachment_id}", expected=404)
    sql(f"UPDATE attachment SET expires_at=UTC_TIMESTAMP(3) WHERE id='{attachment_id}'")
    control(actor, "GET", f"/attachments/{delivery_id}/{attachment_id}", expected=410)
    evidence(kind="pass", case="plugin-attachment-permission-range-ttl")
    return delivery_id, attachment_id


def restart_case(owner, room, alpha, config, folder, process):
    current = delivery(owner, room, alpha, "restart", {"crashBeforeStart": True})
    run = await_state(current, "QUEUED")
    wait_until(lambda: any("start_held_for_restart" in p.read_text() for p in folder.glob("mock-*.jsonl")))
    stop_mock(process)
    restarted = start_mock(config, folder)
    try:
        await_state(current, "UNKNOWN_AFTER_RESTART")
        assert_count(alpha, current, 0, "UNKNOWN_AFTER_RESTART", 0)
        control(alpha, "POST", f"/deliveries/{current}/recover", data=result("recovered"))
        await_state(current, "COMPLETED")
        assert_count(alpha, current, 0, "COMPLETED", 1)
        evidence(kind="pass", case="T06-restart", runId=run)
        return restarted
    except BaseException:
        stop_mock(restarted)
        raise


def lifecycle(owner, credential):
    actor = credential["aiclawId"]
    path = f"/aiclaw/instances/{actor}"
    token = api("POST", "/plugin/session", data=credential)["accessToken"]
    rotated = api("POST", path + "/rotate-secret", token=owner)
    wait_until(lambda: actor not in PEERS)
    api("GET", "/plugin/profile", 401, token=token)
    api("POST", "/plugin/session", 401, data=credential)
    token = api("POST", "/plugin/session", data=rotated)["accessToken"]
    api("GET", "/plugin/profile", token=token)
    api("PATCH", path, token=owner, data={"enabled": False})
    api("GET", "/plugin/profile", 401, token=token)
    api("POST", "/plugin/session", 401, data=rotated)
    api("PATCH", path, token=owner, data={"enabled": True})
    token = api("POST", "/plugin/session", data=rotated)["accessToken"]
    api("DELETE", path, 204, token=owner)
    api("GET", "/plugin/profile", 401, token=token)
    api("GET", path, 404, token=owner)
    assert actor not in {row["aiclawId"] for row in api("GET", "/aiclaw/instances", token=owner)["items"]}
    evidence(kind="pass", case="instance-lifecycle")


def direct_cases(owner, alpha, group):
    def direct(peer):
        return api("POST", "/rooms/direct", 201, token=owner, data={"peerUserId": peer})["roomId"]

    def contact(peer):
        api("POST", "/contact-requests", token=owner, data={"targetUserId": peer})

    def payload(label):
        return {"clientMessageId": str(uuid.uuid4()), "memberEpoch": "1", "kind": "TEXT",
                "body": {"text": label}}

    def post(room, data, expected, root=A):
        return api("POST", f"/rooms/{room}/messages", expected, token=owner, root=root, data=data)

    def counts(room):
        return sql(f"""SELECT last_seq,
            (SELECT COUNT(*) FROM chat_message WHERE room_id=r.id),
            (SELECT COUNT(*) FROM client_send_receipt WHERE room_id=r.id),
            (SELECT COUNT(*) FROM aiclaw_task WHERE room_id=r.id),
            (SELECT COUNT(*) FROM outbox_event WHERE sharding_key=r.id)
            FROM room r WHERE r.id='{room}'""")

    contact(alpha)
    room = direct(alpha)
    online_message = payload("direct-online")
    FAULTS["direct-online"] = {"outcome": result("direct-reply")}
    first = post(room, online_message, 201)
    assert first["message"]["mentions"] == []
    assert json.loads(sql(f"SELECT mentions_json FROM chat_message WHERE id='{first['message']['messageId']}'")) == []
    assert len(first["deliveries"]) == 1
    delivery_id = first["deliveries"][0]["deliveryId"]
    await_state(delivery_id, "COMPLETED")
    before = counts(room)
    retry = post(room, online_message, 200, root=B)
    assert retry["receipt"] == first["receipt"]
    assert [task["deliveryId"] for task in retry["deliveries"]] == [delivery_id]
    assert counts(room) == before
    assert_count(alpha, delivery_id, 1, "COMPLETED", 1)
    assert post(room, {**online_message, "mentions": [alpha]}, 409)["error"]["code"] == "SEND_KEY_CONFLICT"
    assert post(room, {**payload("direct-mention"), "mentions": [alpha]}, 400)["error"]["code"] == "INVALID_ARGUMENT"
    assert counts(room) == before

    control(alpha, "POST", "/disconnect", data={})
    wait_until(lambda: not redis("GET", f"aichat:v2:pconn:{alpha}"))
    offline = post(room, payload("direct-offline"), 201)["deliveries"][0]
    assert offline["state"] == "OFFLINE"
    control(alpha, "POST", "/reconnect", data={})
    wait_until(lambda: online(alpha)["connected"] and alpha in PEERS)
    FAULTS["direct-revoked"] = {"hold": True}
    pending = post(room, payload("direct-revoked"), 201)["deliveries"][0]["deliveryId"]
    run = await_state(pending, "QUEUED")
    wait_until(lambda: control(alpha, "GET", "/metrics").get(pending, {}).get("frameworkStartCount") == 1)
    assert_count(alpha, offline["deliveryId"], 0, "OFFLINE", 0)
    api("PUT", f"/blocks/{alpha}", token=owner, data={"blocked": True})
    assert post(room, payload("blocked-direct"), 403)["error"]["code"] == "USER_BLOCKED"
    assert api("POST", f"/rooms/{room}/runs/{run}/refresh", 404, token=owner, data={})["error"]["code"] == "RUN_NOT_FOUND"
    control(alpha, "POST", f"/deliveries/{pending}/finish", data=result("revoked"))
    await_state(pending, "REJECTED_PERMISSION")
    assert_count(alpha, pending, 1, "REJECTED_PERMISSION", 0)
    api("PUT", f"/blocks/{alpha}", token=owner, data={"blocked": False})

    for action in ("disable", "delete"):
        peer = instance(owner, "direct-" + action)["aiclawId"]
        contact(peer)
        prior_room = direct(peer)
        prior = payload(action + "-original")
        saved = post(prior_room, prior, 201)
        assert saved["deliveries"][0]["state"] == "OFFLINE"
        path = f"/aiclaw/instances/{peer}"
        if action == "disable":
            api("PATCH", path, token=owner, data={"enabled": False})
        else:
            api("DELETE", path, 204, token=owner)
        before = counts(prior_room)
        for key, attempted in (("new", payload(action + "-new")), ("replay", prior)):
            denied = post(prior_room, attempted, 404, root=B)
            assert denied["error"]["code"] == "USER_NOT_FOUND" and denied["requestId"]
            assert counts(prior_room) == before
            evidence(kind="direct-rejected", action=action, key=key, counts=before.split("\t"))
        history = api("GET", f"/rooms/{prior_room}/messages", token=owner)["messages"]
        assert any(message["messageId"] == saved["message"]["messageId"] for message in history)

    human_id, human = account("direct-human")
    invite = api("POST", "/contact-requests", 201, token=owner, data={"targetUserId": human_id})["contactRequest"]
    api("PUT", f"/contact-requests/{invite['requestId']}/decision", token=human, data={"decision": "accept"})
    human_room = direct(human_id)
    assert post(human_room, payload("human-direct"), 201)["deliveries"] == []
    assert post(human_room, {**payload("human-mention"), "mentions": [human_id]}, 400)["error"]["code"] == "INVALID_ARGUMENT"

    assert post(group, payload("group-without-mention"), 201)["deliveries"] == []
    group_delivery = delivery(owner, group, alpha, "group-with-mention")
    await_state(group_delivery, "NO_REPLY")
    assert_count(alpha, group_delivery, 1, "NO_REPLY", 0)
    evidence(kind="pass", case="DIRECT-and-group-trigger")



def run(folder, direct_only):
    _, owner = account("owner")
    member_id, member = account("member")
    room = api("POST", "/rooms/groups", 201, token=owner, data={"name": "M3 isolation"})["roomId"]
    group_member(owner, member_id, member, room)
    credentials = [instance(owner, name) for name in ("alpha", "beta", "gamma")]
    alpha, beta, gamma = [entry["aiclawId"] for entry in credentials]
    for actor in (alpha, beta, gamma):
        api("POST", f"/rooms/{room}/invites", token=owner, data={"targetUserId": actor})
    config = {"apiUrl": "http://127.0.0.1:30484", "wsUrl": "ws://127.0.0.1:30485/ws/plugin", "controlPort": 0,
              "dataDir": str(folder / "mock-data"), "instances": credentials}
    fixture = start_mock(config, folder)
    try:
        wait_until(lambda: all(actor in PEERS and online(actor)["connected"] for actor in (alpha, beta, gamma)),
                   timeout=75)
        direct_cases(owner, alpha, room)
        if direct_only:
            return
        t05(owner, room, alpha, beta, gamma)
        t06(owner, room, alpha, credentials[0])
        fixture = restart_case(owner, room, alpha, config, folder, fixture)
        attachment_ref = attachment(owner, room, alpha)
        observer = chat_connect(member)
        try:
            completed = t07(owner, member, room, alpha, credentials[0], observer)
        finally:
            observer.close()
        t10(owner, member_id, member, room, alpha, credentials[0], completed, attachment_ref)
        wait_until(lambda: beta in PEERS)
        lifecycle(owner, credentials[1])
        failover(owner, room, alpha)
    finally:
        stop_mock(fixture)
    evidence(kind="pass", case="M3")


async def main(direct_only):
    global LOOP
    LOOP = asyncio.get_running_loop()
    with ThreadingHTTPServer(("127.0.0.1", 30484), MockHttpProxy) as gateway:
        thread = threading.Thread(target=gateway.serve_forever, daemon=True)
        thread.start()
        try:
            with tempfile.TemporaryDirectory(prefix="v2-m3-fixture-") as folder:
                async with serve(proxy, "127.0.0.1", 30485, max_size=3_000_000):
                    await asyncio.to_thread(run, Path(folder), direct_only)
        finally:
            gateway.shutdown()
            thread.join()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--direct-only", action="store_true")
    asyncio.run(main(parser.parse_args().direct_only))
