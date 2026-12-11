#!/usr/bin/env python3
"""Create fresh M1 sample accounts and verify V2 HTTP and directed chat WS."""
import argparse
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
if args.compose_project and not args.compose_project.startswith("v2-537-"):
    parser.error("fault injection requires a disposable project named v2-537-*")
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
        clientType=all_headers.get("X-Sample-Client-Type") or ("WINDOWS" if account else (body or {}).get("clientType")),
        errorCode=data.get("error", {}).get("code"), roomId=room_id,
        clientMessageId=(body or {}).get("clientMessageId"), messageId=message.get("messageId"), seq=message.get("seq"))
    assert response.code == status, (method, path, status, response.code, data.get("error"))
    assert meta["X-Request-Id"] == request_id
    return data, meta


def make_account(label):
    credentials = {"username": "m1-" + run + "-" + label, "password": secrets.token_urlsafe(24)}
    registered, _ = http("POST", "/auth/register", 201, {**credentials, "displayName": "M1 " + label})
    login, _ = http("POST", "/auth/login", body={**credentials, "clientType": "WINDOWS"})
    assert registered["account"]["id"] == login["account"]["id"]
    return credentials, login


def connect(ticket, endpoint, expected=True, origin=None, first="ws.auth"):
    sock = websocket.create_connection(endpoint, timeout=10, suppress_origin=origin is None, origin=origin)
    if first is not None:
        sock.send(json.dumps({"v": 2, "type": first, "payload": {"ticket": ticket}}))
    frame = json.loads(sock.recv())
    event = frame["payload"]
    if expected:
        assert frame["type"] == "ws.ready" and event["actorType"] == "HUMAN"
        log(direction="ws.in", frameType="ws.ready", podUid="a" if endpoint == args.ws_a else "b",
            actorId=event["actorId"], connectionEpoch=event["connectionEpoch"])
        return sock, event
    assert frame["type"] == "ws.error" and event["code"] == "WS_AUTH_FAILED" and event["fatal"]
    close = sock.recv_frame()
    assert close.opcode == websocket.ABNF.OPCODE_CLOSE
    assert struct.unpack("!H", close.data[:2])[0] == 1008
    log(direction="ws.in", frameType="ws.error", errorCode=event["code"], closeCode=1008, fatal=event["fatal"],
        podUid="a" if endpoint == args.ws_a else "b")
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
        log(direction="ws.in", frameType="chat.message", podUid=pod, clientType="WINDOWS", actorId=meta["actorId"],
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


def ready(endpoint):
    try:
        with urllib.request.urlopen(endpoint + "/health/ready", timeout=2) as response:
            return response.status == 200
    except (OSError, urllib.error.URLError):
        return False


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
        row = until(lambda: sql(f"SELECT event_id,status FROM outbox_event "
                                f"WHERE event_id='{event_id}' AND status='CLAIMED';"), seconds=10).split("\t")
        if after_ack:
            until(lambda: any("outbox.broker_ack" in line and event_id in line
                              for line in compose("logs", "--no-color", "replica-a").splitlines()), seconds=20)
        else:
            assert not any("outbox.broker_ack" in line and event_id in line
                           for line in compose("logs", "--no-color", "replica-a").splitlines())
        log(scenario=scenario, boundary="victim", podUid="a", outboxEventId=event_id,
            clientMessageId=payload["clientMessageId"], messageId=stored["messageId"], seq=stored["seq"],
            victimOutboxStatus=row[1], brokerConfirmed=after_ack)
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
for label in ("a1", "a2", "b1", "b2"):
    credentials[label], accounts[label] = make_account(label)
if args.fixtures:
    import os
    fd = os.open(args.fixtures, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w") as output:
        json.dump({"sampleVersion": run, "accounts": credentials}, output)
log(sampleVersion=run, h5Origin=args.edge, replicas=["a", "b"])


def friend(left, right):
    peer = right["account"]["id"]
    request = http("POST", "/contact-requests", 201, {"targetUserId": peer}, left)[0]["contactRequest"]
    http("PUT", "/contact-requests/" + request["requestId"] + "/decision", body={"decision": "accept"}, account=right)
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
ws_a, meta_a = connect(ticket_a, args.ws_a)
ws_b, meta_b = connect(ticket(a2), args.ws_b)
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
first = http("POST", path + "/messages", 201, payload, a1)[0]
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
h5_sock, h5_ws_meta = connect(h5_ticket, args.ws_b, origin=args.edge)
http("POST", "/auth/logout", 204, root=args.http_a, headers=h5_headers)
revoked = json.loads(h5_sock.recv())
assert revoked["type"] == "ws.reconnect" and revoked["payload"]["reason"] == "SESSION_REVOKED"
revoked_close = h5_sock.recv_frame()
assert revoked_close.opcode == websocket.ABNF.OPCODE_CLOSE and struct.unpack("!H", revoked_close.data[:2])[0] == 1008
log(direction="ws.in", frameType="ws.reconnect", actorId=h5_ws_meta["actorId"], podUid="b", clientType="H5",
    connectionEpoch=h5_ws_meta["connectionEpoch"], closeCode=1008, **revoked["payload"])
h5_sock.close()
http("GET", "/auth/session", 401, root=args.edge, headers=cookie)

original_password = credentials["b2"]["password"]
temporary_password = secrets.token_urlsafe(24)
http("PUT", "/me/password", 204, {"oldPassword": original_password, "newPassword": temporary_password}, b2)
http("GET", "/auth/session", 401, account=b2)
b2_new = http("POST", "/auth/login", body={**credentials["b2"], "password": temporary_password,
                                         "clientType": "ANDROID"})[0]
http("PUT", "/me/password", 204, {"oldPassword": temporary_password, "newPassword": original_password}, b2_new)
remaining = 31 - (time.monotonic() - expiry_started)
if remaining > 0:
    time.sleep(remaining)
connect(expiry_ticket, args.ws_a, expected=False)
if args.compose_project:
    event = until(lambda: committed_event("replica-a", first["message"]["messageId"]))
    first_row = outbox_row(first["message"], payload["clientMessageId"], event)
    assert first_row == [event, "PUBLISHED", "1", "86400", "1", "1", "1"]
    log(outboxEventId=event, messageId=first["message"]["messageId"], sqlReceipt=first_row)
    # Dedicated B room keeps A's pagination window at exactly 55.
    b2 = http("POST", "/auth/login", body={**credentials["b2"], "clientType": "WINDOWS"})[0]
    fault_case(False, path_b, b1, b2)
    fault_case(True, path_b, b1, b2)
    sock, meta = connect(ticket(a2), args.ws_a)
    compose("stop", "replica-a")
    try:
        reconnect = json.loads(sock.recv())
        assert reconnect["type"] == "ws.reconnect" and reconnect["payload"]["reason"] == "SERVER_DRAINING"
        close = sock.recv_frame()
        assert close.opcode == websocket.ABNF.OPCODE_CLOSE and struct.unpack("!H", close.data[:2])[0] == 1001
        log(direction="ws.in", frameType="ws.reconnect", actorId=meta["actorId"], podUid="a",
            connectionEpoch=meta["connectionEpoch"], closeCode=1001, **reconnect["payload"])
        replacement = http("POST", "/realtime/tickets", body={"channel": "chat"}, account=a2, root=args.http_b)[0]
        sock_b, replacement_meta = connect(replacement["ticket"], args.ws_b)
        assert replacement_meta["connectionEpoch"] != meta["connectionEpoch"]
        sock_b.close()
    finally:
        sock.close()
        start_service("replica-a")
log(result="PASS", sampleVersion=run, idempotencyMessageId=first["message"]["messageId"],
    idempotencyClientMessageId=payload["clientMessageId"], A=room["roomId"], B=room_b["roomId"])
