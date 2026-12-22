#!/usr/bin/env python3
"""Verify M2 application behavior using fresh accounts on disposable, loopback-only V2 replicas."""
import argparse
import base64
import hashlib
import http.client
import ipaddress
import json
import secrets
import time
import urllib.parse
import uuid

import websocket


def endpoint(url):
    value = urllib.parse.urlsplit(url)
    if value.hostname is None or not ipaddress.ip_address(value.hostname).is_loopback or not value.port:
        raise argparse.ArgumentTypeError("use a literal loopback address and explicit port")
    return url


parser = argparse.ArgumentParser(description=__doc__)
for name in ("edge", "http-a", "http-b", "ws-a", "ws-b"):
    parser.add_argument("--" + name, required=True, type=endpoint)
parser.add_argument("--enabled-aiclaw", help="Active synthetic aiclaw account in the disposable DB")
parser.add_argument("--disabled-aiclaw", help="Disabled synthetic aiclaw account in the disposable DB")
args = parser.parse_args()
batch = secrets.token_hex(6)


def request(method, path, expected, token=None, payload=None, headers=None, root=None, body=None, chunked=False):
    target = urllib.parse.urlsplit(root or args.http_a)
    conn = http.client.HTTPConnection(target.hostname, target.port, timeout=45)
    request_id = secrets.token_hex(12)
    headers = {"X-Request-Id": request_id, **(headers or {})}
    if token:
        headers["Authorization"] = "Bearer " + token
    if payload is not None:
        body = json.dumps(payload).encode()
        headers["Content-Type"] = "application/json"
    conn.request(method, "/api/v2" + path, body, headers, encode_chunked=chunked)
    response = conn.getresponse()
    raw = response.read()
    meta = {name.lower(): value for name, value in response.getheaders()}
    data = json.loads(raw) if raw and "application/json" in meta.get("content-type", "") else raw
    conn.close()
    status, _, code = str(expected).partition(":")
    print(json.dumps({"batch": batch, "direction": "http", "method": method, "route": path.split("?")[0],
                      "status": response.status, "requestId": request_id, "podUid": meta.get("x-aichat-instance"),
                      "errorCode": data.get("error", {}).get("code") if isinstance(data, dict) else None}), flush=True)
    assert response.status == int(status), (method, path, expected, response.status, data if isinstance(data, dict) else meta)
    assert meta["x-request-id"] == request_id
    if code and method != "HEAD":
        assert data["error"]["code"] == code and data["requestId"] == request_id, data
    return data, meta


def account(label):
    credentials = {"username": f"m2-{batch}-{label}", "password": secrets.token_urlsafe(20)}
    profile, _ = request("POST", "/auth/register", 201, payload={**credentials, "displayName": label})
    token = login(credentials)
    return profile["account"]["id"], token, credentials


def login(credentials):
    data, _ = request("POST", "/auth/login", 200, payload={**credentials, "clientType": "WINDOWS"})
    return data["accessToken"]


def ws(token, address, root):
    ticket, _ = request("POST", "/realtime/tickets", 200, token, {"channel": "chat"}, root=root)
    sock = websocket.create_connection(address, suppress_origin=True, timeout=10)
    sock.send(json.dumps({"v": 2, "type": "ws.auth", "payload": {"ticket": ticket["ticket"]}}))
    ready = json.loads(sock.recv())
    assert ready["type"] == "ws.ready", ready
    return sock


def await_frame(sock, frame, reason=None):
    deadline = time.monotonic() + 12
    while time.monotonic() < deadline:
        msg = json.loads(sock.recv())
        if msg["type"] == frame and (reason is None or msg["payload"].get("reason") == reason):
            print(json.dumps({"batch": batch, "direction": "ws", **msg}), flush=True)
            return msg["payload"]
    raise AssertionError((frame, reason))


def multipart(data, filename="sample.bin"):
    boundary = "m2-" + batch
    prefix = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\n"
              "Content-Type: application/octet-stream\r\n\r\n").encode()
    suffix = f"\r\n--{boundary}--\r\n".encode()
    return prefix, data, suffix, {"Content-Type": f"multipart/form-data; boundary={boundary}"}


def upload(token, path, data, expected=201, root=None, chunked=False, send_body=True):
    prefix, data, suffix, headers = multipart(data)
    if not send_body:
        headers["Content-Length"] = str(len(prefix) + len(data) + len(suffix))
        headers["Expect"] = "100-continue"
        body = None
    elif chunked:
        body = (part for item in (prefix, data, suffix)
                for offset in range(0, len(item), 65536) for part in (item[offset:offset + 65536],))
    else:
        body = prefix + data + suffix
    return request("POST", path, expected, token, headers=headers, root=root, body=body, chunked=chunked)


def main():
    alice_id, alice, credentials = account("a")
    bob_id, bob, _ = account("b")
    cara_id, cara, _ = account("c")
    outsider_id, outsider, _ = account("d")
    alice_second = login(credentials)
    alice_ws = ws(alice_second, args.ws_b, args.http_b)
    bob_ws = ws(bob, args.ws_b, args.http_b)

    group, _ = request("POST", "/rooms/groups", 201, alice, {"name": "m2"})
    room = "/rooms/" + group["roomId"]
    assert group["membershipVersion"] == group["memberEpoch"] == "1"
    assert await_frame(alice_ws, "rooms.changed", "ROOM_CREATED")["roomId"] == group["roomId"]
    request("POST", room + "/leave", "409:GROUP_OWNER_CANNOT_LEAVE", alice, {"memberEpoch": "1"})
    if args.enabled_aiclaw:
        contact, _ = request("POST", "/contact-requests", 200, alice, {"targetUserId": args.enabled_aiclaw})
        assert contact["autoAccepted"] and contact["contact"]["user"]["id"] == args.enabled_aiclaw
        ai, _ = request("POST", room + "/invites", 200, alice, {"targetUserId": args.enabled_aiclaw})
        assert ai["status"] == "JOINED" and ai["memberEpoch"] == "1"
        repeated_ai, _ = request("POST", room + "/invites", 200, alice, {"targetUserId": args.enabled_aiclaw})
        assert repeated_ai["status"] == "ALREADY_MEMBER"
        assert await_frame(alice_ws, "rooms.changed", "MEMBER_JOINED")["membershipVersion"] == "2"
    if args.disabled_aiclaw:
        request("POST", room + "/invites", "404:USER_NOT_FOUND", alice, {"targetUserId": args.disabled_aiclaw})
    request("DELETE", room + "/members/" + alice_id, "409:GROUP_OWNER_CANNOT_LEAVE", alice)
    first, _ = request("POST", room + "/invites", 201, alice, {"targetUserId": bob_id})
    retry, _ = request("POST", room + "/invites", 200, alice, {"targetUserId": bob_id}, root=args.http_b)
    assert first == retry
    notice = await_frame(bob_ws, "notifications.changed")
    assert notice["kind"] == "ROOM_INVITE" and notice["status"] == "PENDING"
    notices, _ = request("GET", "/notifications", 200, bob, root=args.http_b)
    assert notices["items"][0]["subjectId"] == first["inviteId"]
    decision = "/room-invites/" + first["inviteId"] + "/decision"
    request("PUT", decision, "404:INVITE_NOT_FOUND", outsider, {"decision": "accept"})
    request("PUT", decision, 200, bob, {"decision": "accept"}, root=args.http_b)
    assert await_frame(alice_ws, "rooms.changed", "MEMBER_JOINED")["membershipVersion"] == ("3" if args.enabled_aiclaw else "2")
    seen, _ = request("PUT", "/notifications/" + notice["notificationId"] + "/seen", 200, bob)
    assert seen["version"] == "3"
    seen_retry, _ = request("PUT", "/notifications/" + notice["notificationId"] + "/seen", 200, bob, root=args.http_b)
    assert seen == seen_retry

    prefer, _ = request("PATCH", room + "/preferences", 200, alice, {"memberEpoch": "1", "pinned": True})
    assert prefer["pinned"] and not prefer["muted"]
    assert await_frame(alice_ws, "rooms.changed", "SELF_PREFERENCES_CHANGED")["roomId"] == group["roomId"]
    request("PATCH", room + "/members/me", 200, bob, {"memberEpoch": "1", "nicknameInRoom": "b2"})
    groups, _ = request("GET", "/rooms", 200, alice)
    assert groups["items"][0]["name"] == "m2"
    request("PATCH", room, 200, alice, {"name": "renamed"})
    png = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGOoBwAAgQCA05RTSgAAAABJRU5ErkJggg==")
    prefix, image, suffix, headers = multipart(png, filename="pixel.png")
    avatar, _ = request("POST", "/assets/avatars", 201, alice, headers=headers, body=prefix + image + suffix)
    path_to_avatar = avatar["avatarUrl"].removeprefix("/api/v2")
    new_profile, _ = request("PATCH", "/me/profile", 200, alice, avatar)
    assert new_profile["account"]["avatarUrl"] == avatar["avatarUrl"]
    old_profile, _ = request("PATCH", "/me/profile", 200, alice, {"avatarUrl": None})
    assert old_profile["account"]["avatarUrl"] is None
    updated, _ = request("PATCH", room, 200, alice, avatar)
    assert updated["avatarUrl"] == avatar["avatarUrl"]
    downloaded, _ = request("GET", path_to_avatar, 200)
    assert downloaded == png
    pending_c, _ = request("POST", room + "/invites", 201, bob, {"targetUserId": cara_id})
    request("POST", room + "/leave", 200, bob, {"memberEpoch": "1"}, root=args.http_b)
    request("PUT", "/room-invites/" + pending_c["inviteId"] + "/decision", "409:INVITE_EXPIRED", cara,
            {"decision": "accept"})
    request("PUT", decision, 200, bob, {"decision": "accept"})
    request("GET", room + "/members", "404:ROOM_FORBIDDEN", bob)
    new_invite, _ = request("POST", room + "/invites", 201, alice, {"targetUserId": bob_id})
    request("PUT", "/room-invites/" + new_invite["inviteId"] + "/decision", 200, bob, {"decision": "accept"})
    members, _ = request("GET", room + "/members", 200, bob)
    renewed = next(member for member in members["items"] if member["userId"] == bob_id)
    assert renewed["memberEpoch"] == "2" and renewed["nicknameInRoom"] is None
    request("PATCH", room + "/preferences", "409:MEMBER_EPOCH_STALE", bob, {"memberEpoch": "1", "pinned": True})
    request("PUT", "/blocks/" + outsider_id, 200, alice, {"blocked": True})
    request("POST", room + "/invites", "403:USER_BLOCKED", alice, {"targetUserId": outsider_id})

    data = b"0123456789" * 10
    attachment, _ = upload(alice, room + "/attachments", data, root=args.edge, chunked=True)
    assert attachment["sha256"] == hashlib.sha256(data).hexdigest() and attachment["byteSize"] == 100
    path = f"/attachments/{attachment['attachmentId']}/content"
    request("GET", path, "404:ATTACHMENT_NOT_FOUND", bob, headers={"Range": "bytes=-0"})
    head_body, head_error = request("HEAD", path, "404:ATTACHMENT_NOT_FOUND", bob, headers={"Range": "bytes=-0"})
    assert head_body == b"" and "content-range" not in head_error and head_error.get("content-length") != "100"
    request("POST", room + "/messages", "400:INVALID_ARGUMENT", alice, {
        "clientMessageId": str(uuid.uuid4()), "memberEpoch": "1", "kind": "IMAGE",
        "body": {"attachmentId": attachment["attachmentId"]}})
    send = {"clientMessageId": str(uuid.uuid4()), "memberEpoch": "1", "kind": "FILE",
            "body": {"attachmentId": attachment["attachmentId"]}, "mentions": [bob_id, bob_id]}
    first, _ = request("POST", room + "/messages", 201, alice, send, root=args.http_a)
    assert first["message"]["body"] == attachment and first["message"]["mentions"] == [bob_id]
    second, _ = request("POST", room + "/messages", 200, alice, send, root=args.http_b)
    assert first["receipt"] == second["receipt"]
    request("POST", room + "/messages", "409:SEND_KEY_CONFLICT", alice, {**send, "mentions": []})
    request("POST", room + "/messages", "409:ATTACHMENT_ALREADY_BOUND", alice,
            {**send, "clientMessageId": str(uuid.uuid4()), "kind": "IMAGE"})
    assert await_frame(bob_ws, "chat.message")["message"]["messageId"] == first["message"]["messageId"]
    raw, partial = request("GET", path, 206, bob, headers={"Range": "bytes=-10"}, root=args.http_b)
    assert raw == data[-10:] and partial["content-range"] == "bytes 90-99/100"
    for header in ["bytes=-0", "bytes=100-"]:
        _, range_headers = request("GET", path, "416:RANGE_NOT_SATISFIABLE", bob, headers={"Range": header})
        assert range_headers["content-range"] == "bytes */100" and range_headers["cache-control"] == "private, no-store"
        body, head = request("HEAD", path, 200, bob, headers={"Range": header})
        assert body == b"" and head["content-length"] == "100" and "content-range" not in head
    request("PUT", "/blocks/" + bob_id, 200, alice, {"blocked": True})
    _, blocked = request("GET", path, "404:ATTACHMENT_NOT_FOUND", bob, headers={"Range": "bytes=-0"})
    assert "content-range" not in blocked
    history, _ = request("GET", room + "/messages", 200, bob, root=args.http_b)
    assert not history["messages"]
    request("PUT", "/blocks/" + bob_id, 200, alice, {"blocked": False})
    request("DELETE", room + "/members/" + bob_id, 200, alice)
    repeated, _ = request("DELETE", room + "/members/" + bob_id, 200, alice, root=args.http_b)
    request("GET", path, "404:ATTACHMENT_NOT_FOUND", bob, root=args.http_b)

    old_chain, _ = request("GET", "/notifications?limit=1", 200, bob)
    assert old_chain["nextCursor"].startswith("n2.")
    cursor = urllib.parse.quote(old_chain["nextCursor"])
    request("GET", "/notifications?limit=1&cursor=" + cursor, "400:INVALID_ARGUMENT", outsider)
    next_page, _ = request("GET", "/notifications?limit=1&cursor=" + cursor, 200, bob, root=args.http_b)
    assert next_page["items"][0]["notificationId"] != old_chain["items"][0]["notificationId"]
    first_id = min(item["notificationId"] for item in next_page["items"] + old_chain["items"])
    legacy, _ = request("GET", "/notifications?limit=1&cursor=" + first_id, 200, bob, root=args.http_b)
    assert legacy["items"][0]["notificationId"] > first_id

    exact = bytes(50 * 1024 * 1024)
    maximum, _ = upload(alice, room + "/attachments", exact, root=args.edge)
    assert maximum["byteSize"] == len(exact) and maximum["sha256"] == hashlib.sha256(exact).hexdigest()
    over = exact + b"x"
    for root in (args.edge, args.http_b):
        _, app_error = upload(alice, room + "/attachments", over, "413:ATTACHMENT_TOO_LARGE", root=root)
        assert app_error["x-aichat-instance"] in ("a", "b")
    _, edge_error = upload(alice, room + "/attachments", over + bytes(2 * 1024 * 1024),
                           "413:ATTACHMENT_TOO_LARGE", root=args.edge, send_body=False)
    assert "x-aichat-instance" not in edge_error
    print(json.dumps({"batch": batch, "status": "passed", "roomId": group["roomId"], "attachmentId": attachment["attachmentId"],
                      "maxAttachmentId": maximum["attachmentId"], "kickVersion": repeated["membershipVersion"]}), flush=True)
    alice_ws.close()
    bob_ws.close()


if __name__ == "__main__":
    main()
