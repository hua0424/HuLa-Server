#!/usr/bin/env python3
"""Create fresh M1 sample accounts and verify V2 HTTP and directed chat WS."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import ipaddress
import datetime as dt
import json
import subprocess
from pathlib import Path
import secrets
import struct
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

import websocket

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--edge", default="http://127.0.0.1:28086")
parser.add_argument("--http-a", default="http://127.0.0.1:28180")
parser.add_argument("--http-b", default="http://127.0.0.1:28181")
parser.add_argument("--ws-a", default="ws://127.0.0.1:29182/ws/chat")
parser.add_argument("--ws-b", default="ws://127.0.0.1:29183/ws/chat")
parser.add_argument("--fixtures", help="Optional new owner-only JSON file for local credentials")
parser.add_argument("--development-http", action="store_true")
parser.add_argument("--compose-project", help="Disposable Compose project for the two destructive fault cases")
parser.add_argument("--compose-env", help="Compose environment file for the disposable project")
args = parser.parse_args()
if bool(args.compose_project) != bool(args.compose_env):
    parser.error("specify both --compose-project and --compose-env")
if args.compose_project:
    if not args.compose_project.startswith("v2-537-"):
        parser.error("fault injection requires a disposable project named v2-537-*")
    for target in (args.edge, args.http_a, args.http_b, args.ws_a, args.ws_b):
        endpoint = urllib.parse.urlsplit(target)
        try:
            loopback = ipaddress.ip_address(endpoint.hostname or "").is_loopback
        except ValueError:
            loopback = False
        if not loopback or endpoint.port is None:
            parser.error("fault injection requires literal loopback endpoints with local published ports")
run = secrets.token_hex(5)


def log(**entry):
    print(json.dumps({"utc": dt.datetime.now(dt.timezone.utc).isoformat(timespec="milliseconds"), **entry}), flush=True)


def http(method, path, status=200, body=None, account=None, root=None, headers=None):
    root = root or args.http_a
    request_id = secrets.token_hex(12)
    all_headers = {"X-Request-Id": request_id}
    if account and account.get("accessToken"):
        all_headers["Authorization"] = "Bearer " + account["accessToken"]
    if body is not None:
        all_headers["Content-Type"] = "application/json"
    all_headers.update(headers or {})
    request = urllib.request.Request(root + "/api/v2" + path,
                                     None if body is None else json.dumps(body).encode(),
                                     all_headers, method=method)
    try:
        response = urllib.request.urlopen(request, timeout=15)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        raw = response.read()
        data = json.loads(raw) if raw else {}
        meta = response.headers
    room_id = path.split("/")[2] if path.startswith("/rooms/r_") else data.get("roomId")
    message = data.get("message") or {}
    log(direction="http", method=method, path=path.split("?")[0], status=response.code, requestId=request_id,
        podUid=meta.get("X-Aichat-Instance"), accountId=(account or data).get("account", {}).get("id"),
        clientType=all_headers.get("X-Sample-Client-Type") or (account.get("sampleClientType", "WINDOWS") if account else (body or {}).get("clientType")),
        errorCode=data.get("error", {}).get("code"), roomId=room_id, origin=all_headers.get("Origin"),
        clientMessageId=(body or {}).get("clientMessageId"), messageId=message.get("messageId"), seq=message.get("seq"))
    allowed = (status,) if isinstance(status, int) else status
    assert response.code in allowed, (method, path, status, response.code, data.get("error"))
    assert meta["X-Request-Id"] == request_id
    meta.sample_status = response.code
    return data, meta


def make_account(label, client_type="WINDOWS", origin=None):
    credentials = {"username": "m1-" + run + "-" + label, "password": secrets.token_urlsafe(24)}
    data = {**credentials, "displayName": "M1 " + label}
    headers = {} if origin is None else {"Origin": origin, "Sec-Fetch-Site": "same-site"}
    if origin is not None:
        data["clientType"] = client_type
    registered, _ = http("POST", "/auth/register", 201, data, headers=headers)
    login, _ = http("POST", "/auth/login", body={**credentials, "clientType": client_type}, headers=headers)
    login["sampleClientType"] = client_type
    assert registered["account"]["id"] == login["account"]["id"]
    return credentials, login


def connect(ticket, endpoint, expected=True, origin=None, first="ws.auth", client_type="WINDOWS"):
    sock = websocket.create_connection(endpoint, timeout=10, suppress_origin=origin is None, origin=origin)
    if first is not None:
        sock.send(json.dumps({"v": 2, "type": first, "payload": {"ticket": ticket}}))
    frame = json.loads(sock.recv())
    event = frame["payload"]
    if expected:
        assert frame["type"] == "ws.ready" and event["actorType"] == "HUMAN"
        event["sampleClientType"] = client_type
        log(direction="ws.in", frameType="ws.ready", podUid="a" if endpoint == args.ws_a else "b",
            actorId=event["actorId"], connectionEpoch=event["connectionEpoch"], clientType=client_type, origin=origin)
        return sock, event
    assert frame["type"] == "ws.error" and event["code"] == "WS_AUTH_FAILED" and event["fatal"]
    close = sock.recv_frame()
    assert close.opcode == websocket.ABNF.OPCODE_CLOSE
    assert struct.unpack("!H", close.data[:2])[0] == 1008
    log(direction="ws.in", frameType="ws.error", errorCode=event["code"], closeCode=1008, fatal=event["fatal"],
        podUid="a" if endpoint == args.ws_a else "b", origin=origin, clientType=client_type)
    sock.close()


def assert_revoked(sock, meta, client_type):
    frame = json.loads(sock.recv())
    assert frame["type"] == "ws.reconnect" and frame["payload"]["reason"] == "SESSION_REVOKED"
    close = sock.recv_frame()
    assert close.opcode == websocket.ABNF.OPCODE_CLOSE and struct.unpack("!H", close.data[:2])[0] == 1008
    log(direction="ws.in", frameType="ws.reconnect", actorId=meta["actorId"], podUid="b", clientType=client_type,
        connectionEpoch=meta["connectionEpoch"], closeCode=1008, **frame["payload"])
    sock.close()


def ticket(account):
    return http("POST", "/realtime/tickets", body={"channel": "chat"}, account=account)[0]["ticket"]


def chat_message(sock, meta, received, allow_client_id, pod):
    while True:
        frame = json.loads(sock.recv())
        if frame["type"] != "chat.message":
            continue
        payload = frame["payload"]
        message = payload["message"]
        log(direction="ws.in", frameType="chat.message", podUid=pod, clientType=meta["sampleClientType"], actorId=meta["actorId"],
            connectionEpoch=meta["connectionEpoch"], roomId=payload["roomId"],
            messageId=message["messageId"], seq=message["seq"], clientMessageId=message.get("clientMessageId"))
        if message["messageId"] == received["messageId"]:
            assert message["seq"] == received["seq"]
            assert ("clientMessageId" in message) == allow_client_id
            return


def compose(*command, input_sql=None):
    base = Path(__file__).resolve().parent.parent
    result = subprocess.run(["docker", "compose", "--project-name", args.compose_project,
                           "--env-file", args.compose_env, "-f", str(base / "docker-compose.dev.yml"), *command],
                          input=input_sql, text=True, capture_output=True)
    if result.returncode != 0:
        raise RuntimeError(f"Compose command {command[0]} failed: {result.stderr.strip()}")
    return result.stdout


def start_service(service):
    # Start only the selected container, preserving its identity and existing dependencies.
    container = compose("ps", "-q", "--all", service).strip()
    if not container or "\n" in container:
        raise AssertionError(f"expected exactly one {service} container")
    subprocess.run(["docker", "start", container], check=True, stdout=subprocess.DEVNULL)


def sql(query):
    return compose("exec", "-T", "mysql", "sh", "-c",
                   'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -NB "$MYSQL_DATABASE"', input_sql=query).strip()


def until(probe, seconds=60):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = probe()
        if result:
            return result
        time.sleep(0.2)
    raise AssertionError("timed out waiting for fault-test gate")


def readiness_status(endpoint):
    try:
        with urllib.request.urlopen(endpoint + "/health/ready", timeout=2) as response:
            return response.status
    except urllib.error.HTTPError as error:
        with error:
            return error.code
    except OSError:
        return None


def ready(endpoint):
    return readiness_status(endpoint) == 200


def verify_redis_route(sock, meta, pod):
    actor, epoch = meta["actorId"], meta["connectionEpoch"]
    connection_key = f"aichat:v2:conn:{actor}:{epoch}"

    def redis(*options):
        return compose("exec", "-T", "redis", "redis-cli", "--raw", *options).strip()

    route = json.loads(redis("GET", connection_key))
    route.pop("sessionId", None)
    assert route["podUid"] == pod
    assert redis("SISMEMBER", f"aichat:v2:uconns:{actor}", epoch) == "1"
    time.sleep(1.3)
    ttl_before = int(redis("TTL", connection_key))
    sock.send(json.dumps({"v": 2, "type": "ws.ping", "payload": {}}))
    reply = json.loads(sock.recv())
    ttl_after = int(redis("TTL", connection_key))
    assert reply["type"] == "ws.pong" and ttl_after > ttl_before
    log(direction="ws.in", frameType="ws.pong", podUid=pod, actorId=actor,
        connectionEpoch=epoch, clientType=route["clientType"], redisPrefix="aichat:v2:",
        setContains=True, ttlBefore=ttl_before, ttlAfter=ttl_after,
        podTtl=int(redis("TTL", f"aichat:v2:pod:{pod}")))


def outbox_row(message, client_id, event_id):
    message_id = message["messageId"]
    assert str(uuid.UUID(client_id)) == client_id and message_id.startswith("m_") and "'" not in message_id
    assert event_id.startswith("ev_") and "'" not in event_id
    row = sql(f"""
        SELECT e.event_id,e.status,e.payload_json IS NULL,
            TIMESTAMPDIFF(SECOND,r.committed_at,r.expires_at),
            (SELECT COUNT(*) FROM chat_message WHERE room_id=r.room_id AND seq=r.seq),
            (SELECT COUNT(*) FROM client_send_receipt WHERE actor_id=r.actor_id AND client_message_id=r.client_message_id),
            (SELECT COUNT(*) FROM outbox_event WHERE tag='chat.message.committed' AND
              (id=e.id OR CONVERT(JSON_UNQUOTE(JSON_EXTRACT(payload_json, '$.message.messageId')) USING ascii)=r.message_id))
        FROM client_send_receipt r JOIN outbox_event e ON e.event_id='{event_id}'
        WHERE r.client_message_id='{client_id}' AND r.message_id='{message_id}' AND e.tag='chat.message.committed';
        """)
    return row.split("\t") if row else []


def committed_event(replica, message_id):
    for line in compose("logs", "--no-color", replica).splitlines():
        if "outbox.committed " in line and f"messageId={message_id} " in line:
            return line.split("eventId=", 1)[1].split()[0]
    return None


def fault_case(after_ack, path, actor, peer):
    scenario = "after_broker_ack" if after_ack else "before_broker_send"
    compose("stop", "replica-b")
    stored = None
    broker_stopped = False
    trigger_created = False
    try:
        if not after_ack:
            compose("stop", "broker")
            broker_stopped = True
        fenced_status = "PUBLISHED" if after_ack else "PENDING"
        sql(f"""
            DELIMITER $$
            CREATE TRIGGER m1_fence_publish BEFORE UPDATE ON outbox_event FOR EACH ROW
            BEGIN
              IF NEW.status='{fenced_status}' AND OLD.status='CLAIMED' THEN
                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='M1 fault leaves the claim in place';
              END IF;
            END$$
            DELIMITER ;
            """)
        trigger_created = True
        payload = {"memberEpoch": "1", "kind": "TEXT", "body": {"text": scenario},
                   "clientMessageId": str(uuid.uuid4())}
        stored = http("POST", path + "/messages", 201, payload, actor)[0]["message"]
        event_id = until(lambda: committed_event("replica-a", stored["messageId"]), seconds=10)
        row = until(lambda: sql("SELECT event_id,status,sharding_key,retry_count,created_at,finished_at,error_code "
                                f"FROM outbox_event WHERE event_id='{event_id}' AND status='CLAIMED';"),
                    seconds=10).split("\t")
        if after_ack:
            until(lambda: any("outbox.broker_ack" in line and event_id in line
                              for line in compose("logs", "--no-color", "replica-a").splitlines()), seconds=20)
        else:
            assert not any("outbox.broker_ack" in line and event_id in line
                           for line in compose("logs", "--no-color", "replica-a").splitlines())
        log(scenario=scenario, boundary="victim", podUid="a", outboxEventId=event_id,
            clientMessageId=payload["clientMessageId"], messageId=stored["messageId"], seq=stored["seq"],
            victimOutboxStatus=row[1], brokerConfirmed=after_ack, shardingKey=row[2], retryCount=int(row[3]),
            createdAtUtc=row[4], finishedAtUtc=row[5], outboxErrorCode=row[6])
        compose("kill", "-s", "SIGKILL", "replica-a")
    finally:
        try:
            if trigger_created:
                sql("DROP TRIGGER IF EXISTS m1_fence_publish;")
        finally:
            if broker_stopped:
                start_service("broker")
            start_service("replica-b")

    until(lambda: ready(args.http_b))
    ws_b, b_meta = connect(http("POST", "/realtime/tickets", body={"channel": "chat"}, account=peer,
                                root=args.http_b)[0]["ticket"], args.ws_b)
    try:
        # The relay publishes the claimed event once its 30-second lease expires.
        ws_b.settimeout(50)
        chat_message(ws_b, b_meta, stored, False, "b")
        until(lambda: any("outbox.broker_ack" in line and event_id in line
                          for line in compose("logs", "--no-color", "replica-b").splitlines()), seconds=15)
        published = until(lambda: sql(f"SELECT event_id,status,payload_json IS NULL FROM outbox_event "
                                      f"WHERE event_id='{event_id}' AND status='PUBLISHED';"), seconds=15)
        row = outbox_row(stored, payload["clientMessageId"], event_id)
        assert published.split("\t") == [event_id, "PUBLISHED", "1"] and row[3:] == ["86400", "1", "1", "1"]
        replay = http("POST", path + "/messages", body=payload, account=actor, root=args.http_b)[0]["message"]
        assert replay["messageId"] == stored["messageId"] and replay["seq"] == stored["seq"]
        log(scenario=scenario, boundary="takeover", podUid="b", outboxEventId=event_id,
            sqlPublished=published.split("\t"), receiptSeconds=int(row[3]), singleRows=row[4:])
    finally:
        ws_b.close()
        start_service("replica-a")
        until(lambda: ready(args.http_a))


credentials = {}
accounts = {}
for label, client_type, origin in (("a1", "WINDOWS", "https://tauri.localhost"),
        ("a2", "ANDROID", "tauri://localhost"), ("b1", "WINDOWS", None), ("b2", "WINDOWS", None)):
    credentials[label], accounts[label] = make_account(label, client_type, origin)
if args.fixtures:
    import os
    fd = os.open(args.fixtures, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w") as output:
        json.dump({"sampleVersion": run, "accounts": credentials}, output)
log(sampleVersion=run, h5Origin=args.edge, replicas=["a", "b"])


def friend(left, right):
    peer = right["account"]["id"]
    request = http("POST", "/contact-requests", 201, {"targetUserId": peer}, left)[0]["contactRequest"]
    notice = http("GET", "/notifications", account=right)[0]["items"][0]
    assert notice["subjectId"] == request["requestId"] and notice["status"] == "PENDING"
    http("PUT", "/contact-requests/" + request["requestId"] + "/decision", body={"decision": "accept"}, account=right)
    accepted = http("GET", "/notifications", account=right)[0]["items"][0]
    assert accepted["notificationId"] == notice["notificationId"] and accepted["status"] == "ACCEPTED"
    seen = http("PUT", "/notifications/" + notice["notificationId"] + "/seen", body={}, account=right)[0]
    assert seen["seenAt"] and int(seen["version"]) > int(accepted["version"])
    return http("POST", "/rooms/direct", 201, {"peerUserId": peer}, left)[0]


a1, a2, b1, b2 = (accounts[key] for key in credentials)
room = friend(a1, a2)
room_b = friend(b1, b2)
path = "/rooms/" + room["roomId"]
path_b = "/rooms/" + room_b["roomId"]
needle = a2["account"]["username"]
assert http("GET", "/users/search?q=" + needle, account=a1)[0]["items"][0]["id"] == a2["account"]["id"]
assert a2["account"]["id"] in http("POST", "/users/batch", body={"userIds": [a2["account"]["id"]]}, account=a1)[0]["users"]
http("PATCH", "/contacts/" + a2["account"]["id"] + "/remark", body={"remark": "A1 private"}, account=a1)
assert http("GET", "/contacts", account=a1)[0]["items"][0]["remark"] == "A1 private"
assert http("GET", "/contacts", account=a2)[0]["items"][0]["remark"] is None

ticket_a = ticket(a1)
ws_a, meta_a = connect(ticket_a, args.ws_a, origin="https://tauri.localhost")
ws_b, meta_b = connect(ticket(a2), args.ws_b, origin="tauri://localhost", client_type="ANDROID")
if args.compose_project:
    verify_redis_route(ws_a, meta_a, "a")
    verify_redis_route(ws_b, meta_b, "b")
connect(ticket_a, args.ws_b, expected=False)
connect(ticket(a1), args.ws_a, expected=False, first="ws.ping")
connect("", args.ws_a, expected=False, first=None)
expiry_ticket = ticket(a1)
expiry_started = time.monotonic()
payload = {"clientMessageId": str(uuid.uuid4()), "kind": "TEXT", "memberEpoch": room["memberEpoch"],
           "body": {"text": "M1 sequence 01"}}
with ThreadPoolExecutor(max_workers=2) as pool:
    results = list(pool.map(lambda root: http("POST", path + "/messages", (200, 201), payload, a1, root=root),
                            (args.http_a, args.http_b)))
first = results[0][0]
assert first == results[1][0]
# The dedicated 201 response is the transaction that also signalled the Outbox.
assert sorted(meta.sample_status for _, meta in results) == [200, 201]
first_replica = next(meta["X-Aichat-Instance"] for _, meta in results if meta.sample_status == 201)

replay = http("POST", path + "/messages", body=payload, account=a1, root=args.http_b)[0]
assert first == replay
assert http("POST", path + "/messages", 409, {**payload, "body": {"text": "conflict"}},
            a1)[0]["error"]["code"] == "SEND_KEY_CONFLICT"
chat_message(ws_a, meta_a, first["message"], True, "a")
chat_message(ws_b, meta_b, first["message"], False, "b")
ws_a.close()
ws_b.close()

for number in range(2, 56):
    http("POST", path + "/messages", 201, {**payload, "clientMessageId": str(uuid.uuid4()),
                                          "body": {"text": f"M1 sequence {number:02}"}}, a1)
latest = http("GET", path + "/messages?limit=50", account=a2)[0]
earliest = http("GET", path + "/messages?beforeSeq=" + latest["messages"][0]["seq"], account=a2)[0]
assert latest["hasMore"] and not earliest["hasMore"]
history = earliest["messages"] + latest["messages"]
assert len(latest["messages"]) == 50 and len(earliest["messages"]) == 5
assert [entry["seq"] for entry in history] == [str(index) for index in range(1, 56)]
assert len({entry["messageId"] for entry in history if isinstance(entry["messageId"], str)}) == 55
assert all("clientMessageId" not in entry for entry in history)
for requested, actual in [("42", "42"), ("3", "42"), ("999", "55")]:
    assert http("PUT", path + "/read-position", body={"throughSeq": requested, "memberEpoch": "1"},
                account=a2)[0]["readSeq"] == actual

for path_cross, intruder in [(path, b1), (path_b, a1)]:
    http("GET", path_cross + "/messages", 404, account=intruder)
    http("POST", path_cross + "/messages", 404, payload, intruder)
    http("PUT", path_cross + "/read-position", 404, {"memberEpoch": "1", "throughSeq": "1"}, intruder)

def find_room(account, room_id):
    return next((item for item in http("GET", "/rooms", account=account)[0]["items"]
                 if item["roomId"] == room_id), None)


assert find_room(a1, room["roomId"])["remark"] == "A1 private"
assert find_room(a2, room["roomId"])["remark"] is None
http("PATCH", path + "/preferences", body={"memberEpoch": "1", "pinned": True, "muted": True}, account=a1)
assert find_room(a1, room["roomId"])["pinned"] and find_room(a1, room["roomId"])["muted"]
assert not find_room(a2, room["roomId"])["pinned"]
assert http("PUT", path + "/read-position", 409, {"memberEpoch": "2", "throughSeq": "1"}, a2)[0]["error"]["code"] == "MEMBER_EPOCH_STALE"
assert http("POST", path + "/messages", 409, {**payload, "memberEpoch": "2"}, a1)[0]["error"]["code"] == "MEMBER_EPOCH_STALE"
block_path = "/blocks/" + a2["account"]["id"]
http("PUT", block_path, body={"blocked": True}, account=a1)
assert http("GET", "/blocks", account=a1)[0]["items"] == [{"userId": a2["account"]["id"], "blocked": True}]
assert find_room(a2, room["roomId"]) is None
assert http("POST", path + "/messages", 403, payload, a2)[0]["error"]["code"] == "USER_BLOCKED"
http("GET", path + "/messages", 404, account=a2)
http("PUT", block_path, body={"blocked": False}, account=a1)
http("DELETE", "/contacts/" + a2["account"]["id"], 204, account=a1)
assert http("GET", "/contacts", account=a1)[0]["items"] == []
assert http("GET", "/contacts", account=a2)[0]["items"] == []
assert find_room(a1, room["roomId"])["remark"] is None

h5_registration = {"username": "m1-" + run + "-h5", "password": secrets.token_urlsafe(24),
                   "displayName": "H5 register", "clientType": "H5"}
for blocked_origin in ({}, {"Origin": "null"}, {"Origin": "https://untrusted.invalid"},
                       {"Origin": "tauri://localhost"}):
    assert http("POST", "/auth/register", 403, h5_registration, root=args.edge,
                headers=blocked_origin)[0]["error"]["code"] == "ORIGIN_FORBIDDEN"
http("POST", "/auth/register", 201, h5_registration, root=args.edge, headers={"Origin": args.edge})
http("POST", "/auth/register", 403, {key: value for key, value in h5_registration.items() if key != "clientType"},
     root=args.edge, headers={"Origin": "https://untrusted.invalid", "Sec-Fetch-Site": "cross-site"})

h5_body = {**credentials["b1"], "clientType": "H5"}
for origin in ({}, {"Origin": "null"}, {"Origin": "https://untrusted.invalid"}):
    assert http("POST", "/auth/login", 403, h5_body, root=args.edge, headers=origin)[0]["error"]["code"] == "ORIGIN_FORBIDDEN"
origin = {"Origin": args.edge}
h5a, _ = http("POST", "/auth/login", body={**credentials["a1"], "clientType": "H5"}, root=args.edge, headers=origin)
h5b, b_meta = http("POST", "/auth/login", body=h5_body, root=args.edge, headers=origin)
attributes = b_meta["Set-Cookie"].lower().split("; ")
assert "httponly" in attributes and "samesite=lax" in attributes and "path=/api/v2" in attributes
assert ("secure" in attributes) != args.development_http and not any(x.startswith("domain=") for x in attributes)
assert "accessToken" not in h5b
log(podUid=b_meta.get("X-Aichat-Instance"), clientType="H5", cookieHttpOnly=True, cookieSameSite="Lax",
    cookiePath="/api/v2", cookieSecure="secure" in attributes, cookieDomainPresent=False)
cookie = {"Cookie": b_meta["Set-Cookie"].split(";")[0], "X-Sample-Client-Type": "H5"}
assert http("GET", "/auth/session", root=args.edge, headers=cookie)[0]["account"]["id"] == b1["account"]["id"]
assert http("GET", "/auth/session", root=args.edge, headers=cookie)[0]["csrfToken"] == h5b["csrfToken"]
http("GET", path + "/messages", 404, root=args.edge, headers=cookie)
assert http("PATCH", "/me/profile", 403, {"displayName": "wrong"}, root=args.edge,
            headers={**cookie, **origin, "X-CSRF-Token": h5a["csrfToken"]})[0]["error"]["code"] == "CSRF_INVALID"
assert http("PATCH", "/me/profile", 403, {"displayName": "wrong"}, root=args.edge,
            headers={**cookie, "X-CSRF-Token": h5b["csrfToken"]})[0]["error"]["code"] == "ORIGIN_FORBIDDEN"
assert http("GET", "/auth/session", root=args.edge, headers=cookie)[0]["account"]["displayName"] == "M1 b1"
h5_headers = {**cookie, **origin, "X-CSRF-Token": h5b["csrfToken"]}
http("PATCH", "/me/profile", body={"displayName": "M1 b1 updated"}, root=args.edge, headers=h5_headers)
h5_ticket = http("POST", "/realtime/tickets", body={"channel": "chat"}, root=args.http_a, headers=h5_headers)[0]["ticket"]
for unauthorized_origin in (None, "null", "https://untrusted.invalid"):
    bad_ticket = http("POST", "/realtime/tickets", body={"channel": "chat"}, root=args.http_a,
                      headers=h5_headers)[0]["ticket"]
    connect(bad_ticket, args.ws_b, expected=False, origin=unauthorized_origin, client_type="H5")
http("GET", "/auth/session", 401, headers={"Cookie": "aichat_v2_session=" + a1["accessToken"]})
http("GET", "/auth/session", 401, headers={"Authorization": "Bearer " + cookie["Cookie"].split("=", 1)[1]})
h5_sock, h5_ws_meta = connect(h5_ticket, args.ws_b, origin=args.edge, client_type="H5")
http("POST", "/auth/logout", 204, root=args.http_a, headers=h5_headers)
assert_revoked(h5_sock, h5_ws_meta, "H5")
http("GET", "/auth/session", 401, root=args.edge, headers=cookie)

bad_sock, bad_meta = connect(ticket(a1), args.ws_a, origin="https://tauri.localhost")
bad_sock.send("not json")
bad_frame = json.loads(bad_sock.recv())
assert bad_frame["type"] == "ws.error" and bad_frame["payload"]["code"] == "INVALID_ARGUMENT"
assert struct.unpack("!H", bad_sock.recv_frame().data[:2])[0] == 1008
bad_sock.close()
log(frameType="ws.error", errorCode="INVALID_ARGUMENT", closeCode=1008,
    connectionEpoch=bad_meta["connectionEpoch"], actorId=bad_meta["actorId"])

original_password = credentials["b2"]["password"]
temporary_password = secrets.token_urlsafe(24)
password_sock, password_meta = connect(ticket(b2), args.ws_b)
http("PUT", "/me/password", 204, {"oldPassword": original_password, "newPassword": temporary_password}, b2)
assert_revoked(password_sock, password_meta, "WINDOWS")
http("GET", "/auth/session", 401, account=b2)
b2_new = http("POST", "/auth/login", body={**credentials["b2"], "password": temporary_password,
                                         "clientType": "ANDROID"})[0]
http("PUT", "/me/password", 204, {"oldPassword": temporary_password, "newPassword": original_password}, b2_new)
remaining = 31 - (time.monotonic() - expiry_started)
if remaining > 0:
    time.sleep(remaining)
connect(expiry_ticket, args.ws_a, expected=False)
if args.compose_project:
    event = until(lambda: committed_event("replica-" + first_replica, first["message"]["messageId"]))
    first_row = outbox_row(first["message"], payload["clientMessageId"], event)
    assert first_row == [event, "PUBLISHED", "1", "86400", "1", "1", "1"]
    log(outboxEventId=event, messageId=first["message"]["messageId"], sqlReceipt=first_row)
    # Dedicated B room keeps A's pagination window at exactly 55.
    b2 = http("POST", "/auth/login", body={**credentials["b2"], "clientType": "WINDOWS"})[0]
    _, racer = make_account("race-sender")
    _, peer_a = make_account("race-peer-a")
    _, peer_b = make_account("race-peer-b")
    race_rooms = [friend(racer, peer_a)["roomId"], friend(racer, peer_b)["roomId"]]
    first_room_page = http("GET", "/rooms?limit=1", account=racer)[0]
    room_cursor = urllib.parse.quote(first_room_page["nextCursor"], safe="")
    last_room_page = http("GET", "/rooms?limit=1&cursor=" + room_cursor, account=racer)[0]
    assert not last_room_page["nextCursor"]
    assert {room["roomId"] for room in first_room_page["items"] + last_room_page["items"]} == set(race_rooms)
    race_key = str(uuid.uuid4())
    race_payload = {**payload, "clientMessageId": race_key, "body": {"text": "Cross-room key race"}}
    with ThreadPoolExecutor(max_workers=2) as pool:
        race = list(pool.map(lambda target: http("POST", "/rooms/" + target[0] + "/messages",
                                                 (201, 409), race_payload, racer, root=target[1]),
                             zip(race_rooms, (args.http_a, args.http_b))))
    assert sorted(meta.sample_status for _, meta in race) == [201, 409]
    assert next(result["error"]["code"] for result, meta in race if meta.sample_status == 409) == "SEND_KEY_CONFLICT"
    winning = next(result["message"] for result, meta in race if meta.sample_status == 201)
    winning_replica = next(meta["X-Aichat-Instance"] for _, meta in race if meta.sample_status == 201)
    event = until(lambda: committed_event("replica-" + winning_replica, winning["messageId"]))
    row = until(lambda: outbox_row(winning, race_key, event))
    assert row[3:] == ["86400", "1", "1", "1"]
    assert sum(len(http("GET", "/rooms/" + room_id + "/messages", account=racer)[0]["messages"])
               for room_id in race_rooms) == 1
    log(scenario="cross_room_send_race", outboxEventId=event, messageId=winning["messageId"], sqlReceipt=row)
    for root in (args.http_a, args.edge):
        fake_ip = "198.51.100.73"
        http("POST", "/auth/login", body={**credentials["b1"], "clientType": "WINDOWS"}, root=root,
             headers={"X-Forwarded-For": fake_ip, "X-Aichat-Client-IP": fake_ip, "X-Aichat-Proxy-Secret": "forged"})
        forged_key = "aichat:v2:rl:login:" + hashlib.sha256(fake_ip.encode()).hexdigest()
        assert compose("exec", "-T", "redis", "redis-cli", "EXISTS", forged_key).strip() == "0"
    edge_loopback_key = "aichat:v2:rl:login:" + hashlib.sha256(b"127.0.0.1").hexdigest()
    before_edge = int(compose("exec", "-T", "redis", "redis-cli", "GET", edge_loopback_key).strip() or "0")
    probe_body = json.dumps({"username": "m1-nonexistent-" + run, "password": "synthetic-not-a-credential",
                             "clientType": "WINDOWS"})
    compose("exec", "-T", "nginx", "sh", "-c",
            'wget -q -O /dev/null --header="Content-Type: application/json" --post-data="$1" '
            'http://127.0.0.1:8088/api/v2/auth/login || test "$?" = 1', "probe", probe_body)
    after_edge = int(compose("exec", "-T", "redis", "redis-cli", "GET", edge_loopback_key).strip() or "0")
    assert after_edge == before_edge + 1
    log(scenario="proxy_rate_limit", edgeAddress="127.0.0.1", trustedAddressUsed=True, directSpoofAccepted=False)
    for internal, body in (("deliver-batch", {"items": []}), ("kick", {"actorId": a1["account"]["id"]})):
        for authorization in ({}, {"X-Aichat-Internal": "forged"}):
            request = urllib.request.Request(args.http_a + "/internal/v2/ws/" + internal, json.dumps(body).encode(),
                                             {"Content-Type": "application/json", **authorization})
            try:
                urllib.request.urlopen(request, timeout=10)
                raise AssertionError("unauthenticated internal request accepted")
            except urllib.error.HTTPError as rejected:
                with rejected:
                    assert rejected.code == 403 and json.load(rejected)["error"]["code"] == "INTERNAL_FORBIDDEN"
            log(path="/internal/v2/ws/" + internal, status=403, errorCode="INTERNAL_FORBIDDEN",
                credentialPresent=bool(authorization))

    outage_sock, outage_meta = connect(ticket(b1), args.ws_a)
    compose("stop", "redis")
    try:
        down_payload = {**payload, "clientMessageId": str(uuid.uuid4()), "body": {"text": "M1 Redis outage"}}
        down = http("POST", path_b + "/messages", 201, down_payload, b1)[0]["message"]
        assert down["messageId"] in {message["messageId"] for message in
                                     http("GET", path_b + "/messages", account=b2)[0]["messages"]}
        assert http("POST", "/realtime/tickets", 503, {"channel": "chat"}, b1)[0]["error"]["code"] == "ROUTE_UNCERTAIN"
        outage_sock.send(json.dumps({"v": 2, "type": "ws.ping", "payload": {}}))
        fault = json.loads(outage_sock.recv())
        assert fault["type"] == "ws.error" and fault["payload"]["code"] == "ROUTE_UNCERTAIN"
        assert struct.unpack("!H", outage_sock.recv_frame().data[:2])[0] == 1011
        log(frameType="ws.error", errorCode="ROUTE_UNCERTAIN", closeCode=1011, podUid="a",
            connectionEpoch=outage_meta["connectionEpoch"], actorId=outage_meta["actorId"])
    finally:
        outage_sock.close()
        start_service("redis")
    until(lambda: compose("exec", "-T", "redis", "redis-cli", "PING").strip() == "PONG")
    until(lambda: compose("exec", "-T", "redis", "redis-cli", "EXISTS", "aichat:v2:pod:a").strip() == "1")
    outage_event = until(lambda: committed_event("replica-a", down["messageId"]))
    log(scenario="redis_outage", outboxEventId=outage_event, messageId=down["messageId"], seq=down["seq"])
    fault_case(False, path_b, b1, b2)
    fault_case(True, path_b, b1, b2)
    sock, meta = connect(ticket(a2), args.ws_a, client_type="ANDROID")
    # Hold Redis writes briefly so readiness can be observed while the pod route is being withdrawn.
    compose("exec", "-T", "redis", "redis-cli", "CLIENT", "PAUSE", "1800", "WRITE")
    try:
        with ThreadPoolExecutor(max_workers=1) as pool:
            stopped = pool.submit(compose, "stop", "replica-a")
            until(lambda: readiness_status(args.http_a) == 503, seconds=5)
            log(podUid="a", method="GET", path="/health/ready", status=503, event="drain-started")
            stopped.result(timeout=15)
        reconnect = json.loads(sock.recv())
        assert reconnect["type"] == "ws.reconnect" and reconnect["payload"]["reason"] == "SERVER_DRAINING"
        close = sock.recv_frame()
        assert close.opcode == websocket.ABNF.OPCODE_CLOSE and struct.unpack("!H", close.data[:2])[0] == 1001
        log(direction="ws.in", frameType="ws.reconnect", actorId=meta["actorId"], podUid="a",
            connectionEpoch=meta["connectionEpoch"], closeCode=1001, **reconnect["payload"])
        assert compose("exec", "-T", "redis", "redis-cli", "EXISTS", "aichat:v2:pod:a").strip() == "0"
        assert not ready(args.http_a)
        log(podUid="a", readiness=False, podRouteExists=False, event="shutdown")
        replacement = http("POST", "/realtime/tickets", body={"channel": "chat"}, account=a2, root=args.http_b)[0]
        sock_b, replacement_meta = connect(replacement["ticket"], args.ws_b, client_type="ANDROID")
        assert replacement_meta["connectionEpoch"] != meta["connectionEpoch"]
        sock_b.close()
    finally:
        sock.close()
        start_service("replica-a")
log(result="PASS", sampleVersion=run, idempotencyMessageId=first["message"]["messageId"],
    idempotencyClientMessageId=payload["clientMessageId"], A=room["roomId"], B=room_b["roomId"])
