"""Home Chat backend as one Yandex Cloud Function: file uploads, avatars, push notifications, member list.

Messages live in Firestore; files live in an Object Storage bucket and are read from it directly.
The function URL has no sub-paths, so the action comes in ?do=. Yandex Cloud strips the Authorization
header, so the Firebase ID token comes in X-Firebase-Token.

  GET    ?do=members
  POST   ?do=upload   {"name", "size", "mime", "kind": "file" | "photo_thumbnail"} -> presigned form
  POST   ?do=avatar   <webp bytes>
  DELETE ?do=avatar
  POST   ?do=notify   {"chatId", "messageId"}
"""
import base64
import json
import re
import secrets
from pathlib import Path
from urllib.parse import quote

import boto3
import firebase_admin
from botocore.config import Config
from firebase_admin import auth, credentials, firestore, messaging

HERE = Path(__file__).parent
MB = 1024 * 1024

# Free tier: 1 GB stored. The bucket itself refuses anything above 1 GB (max-size, see cloud/deploy.ps1);
# the cleanup below keeps it well under that.
CLEANUP_ABOVE = 850 * MB
CLEANUP_TARGET = 750 * MB
THUMBNAILS_TOTAL = 100 * MB
MAX_SIZE = {"file": 50 * MB, "photo_thumbnail": 256 * 1024}
MAX_AVATAR = 2 * MB
UPLOAD_URL_TTL = 3600

AVATARS = "avatars"
THUMBNAILS = "photo-thumbnails"
CACHE_FOREVER = "public, max-age=31536000, immutable"

storage = json.loads((HERE / "storage.json").read_text(encoding="utf-8"))
BUCKET = storage["bucket"]
s3 = boto3.client(
    "s3",
    endpoint_url="https://storage.yandexcloud.net",
    region_name="ru-central1",
    aws_access_key_id=storage["key_id"],
    aws_secret_access_key=storage["secret"],
    config=Config(signature_version="s3v4", s3={"addressing_style": "path"},
                  request_checksum_calculation="when_required", response_checksum_validation="when_required"),
)
firebase_admin.initialize_app(credentials.Certificate(str(HERE / "service-account.json")))
db = firestore.client()


class HttpError(Exception):
    def __init__(self, code: int, message: str):
        super().__init__(message)
        self.code = code


def require_member(headers: dict) -> str:
    """Returns the caller's uid."""
    token = headers.get("x-firebase-token")
    if not token:
        raise HttpError(401, "no token")
    try:
        claims = auth.verify_id_token(token)
    except auth.CertificateFetchError:
        raise HttpError(503, "cannot check the token now")
    except Exception:
        raise HttpError(401, "bad token")
    if not claims.get("family"):
        raise HttpError(403, "not a family member")
    return claims["uid"]


def parse_json(body: bytes) -> dict:
    try:
        data = json.loads(body)
    except ValueError:
        data = None
    if not isinstance(data, dict):
        raise HttpError(400, "bad json")
    return data


def members() -> list:
    """Public list for the login screen: who can sign in and with which email."""
    out = []
    for doc in db.collection("users").stream():
        d = doc.to_dict()
        out.append({"uid": doc.id, "name": d.get("name"), "email": d.get("email"),
                    "color": d.get("color"), "avatar": d.get("avatar"), "order": d.get("order", 0)})
    return sorted(out, key=lambda m: m["order"])


# ---------- files ----------

def safe_name(name: str) -> str:
    name = re.sub(r"[^\w.\- ()]+", "_", name).strip(" .") or "file"
    if len(name) > 100:
        stem, dot, ext = name.rpartition(".")
        name = (stem[:90] + dot + ext[:9]) if dot else name[:100]
    return name


def list_objects(prefix: str = "") -> list:
    pages = s3.get_paginator("list_objects_v2").paginate(Bucket=BUCKET, Prefix=prefix)
    return [o for page in pages for o in page.get("Contents", [])]


def delete_keys(keys: list):
    for key in keys:
        s3.delete_object(Bucket=BUCKET, Key=key)


def keys_to_delete(objects: list, incoming: int) -> list:
    """Oldest attachments first once the bucket gets too full. Avatars are never deleted, photo
    thumbnails have their own limit so that previews outlive the full-size photos."""
    total = sum(o["Size"] for o in objects) + incoming
    doomed = []

    thumbnails = sorted((o for o in objects if o["Key"].startswith(THUMBNAILS + "/")), key=lambda o: o["LastModified"])
    thumbnails_total = sum(o["Size"] for o in thumbnails)
    for o in thumbnails:
        if thumbnails_total <= THUMBNAILS_TOTAL:
            break
        doomed.append(o["Key"])
        thumbnails_total -= o["Size"]
        total -= o["Size"]

    if total > CLEANUP_ABOVE:
        files = sorted((o for o in objects if o["Key"].split("/")[0] not in (AVATARS, THUMBNAILS)),
                       key=lambda o: o["LastModified"])
        for o in files:
            if total <= CLEANUP_TARGET:
                break
            doomed.append(o["Key"])
            total -= o["Size"]
    return doomed


def create_upload(body: bytes) -> dict:
    """Checks the file and returns a form the phone posts it with, straight to the bucket."""
    req = parse_json(body)
    kind, size, name, mime = req.get("kind", "file"), req.get("size"), req.get("name"), req.get("mime")
    if kind not in MAX_SIZE or type(size) is not int or size < 0 or not isinstance(name, str):
        raise HttpError(400, "bad upload request")
    if size > MAX_SIZE[kind]:
        raise HttpError(413, "file too large")

    if kind == "photo_thumbnail":
        mime = "image/webp"
        key = f"{THUMBNAILS}/{secrets.token_urlsafe(16)}.webp"
    else:
        if not isinstance(mime, str) or not re.fullmatch(r"[\w.+-]{1,60}/[\w.+-]{1,60}", mime, re.ASCII):
            mime = "application/octet-stream"
        key = f"{secrets.token_urlsafe(16)}/{safe_name(name)}"
        delete_keys(keys_to_delete(list_objects(), size))

    form = s3.generate_presigned_post(
        BUCKET, key, Fields={"Content-Type": mime, "Cache-Control": CACHE_FOREVER},
        # starts-with: Yandex Cloud rejects an exact match on a value with commas.
        Conditions=[{"Content-Type": mime}, ["starts-with", "$Cache-Control", "public"],
                    ["content-length-range", size, size]],
        ExpiresIn=UPLOAD_URL_TTL,
    )
    return {"path": quote(key), "url": form["url"], "fields": form["fields"]}


# ---------- avatars ----------

def set_avatar(uid: str, data: bytes) -> dict:
    """Stores the caller's avatar (square WebP made by the app) and points users/{uid}.avatar at it."""
    if len(data) > MAX_AVATAR:
        raise HttpError(413, "avatar too large")
    if data[:4] != b"RIFF" or data[8:12] != b"WEBP":
        raise HttpError(415, "avatar must be webp")
    old = [o["Key"] for o in list_objects(f"{AVATARS}/{uid}/")]
    # A new random name each time, so cached copies of the old avatar never show up.
    path = f"{AVATARS}/{uid}/{secrets.token_urlsafe(12)}.webp"
    s3.put_object(Bucket=BUCKET, Key=path, Body=data, ContentType="image/webp", CacheControl=CACHE_FOREVER)
    db.collection("users").document(uid).update({"avatar": path})
    delete_keys(old)
    return {"path": path}


def delete_avatar(uid: str) -> dict:
    db.collection("users").document(uid).update({"avatar": firestore.DELETE_FIELD})
    delete_keys([o["Key"] for o in list_objects(f"{AVATARS}/{uid}/")])
    return {"ok": True}


# ---------- push ----------

def preview(msg: dict) -> str:
    kind = msg.get("type", "text")
    text = (msg.get("text") or "").strip()
    if kind == "image":
        return "📷 " + (text or "Фото")
    if kind == "video":
        return "🎬 " + (text or "Видео")
    if kind == "file":
        return "📎 " + (msg.get("file", {}).get("name") or "Файл")
    return text[:300]


def notify(uid: str, body: bytes) -> dict:
    req = parse_json(body)
    chat_id, message_id = req.get("chatId"), req.get("messageId")
    if not all(isinstance(i, str) and i and "/" not in i for i in (chat_id, message_id)):
        raise HttpError(400, "bad notify request")
    chat_ref = db.collection("chats").document(chat_id)
    chat = chat_ref.get()
    if not chat.exists or uid not in chat.get("members"):
        raise HttpError(403, "not in chat")
    msg = chat_ref.collection("messages").document(message_id).get()
    if not msg.exists or msg.get("senderId") != uid:
        raise HttpError(404, "message not found")
    chat_d, msg_d = chat.to_dict(), msg.to_dict()

    user_refs = [db.collection("users").document(m) for m in chat_d["members"]]
    users = {u.id: u.to_dict() for u in db.get_all(user_refs) if u.exists}
    sender_name = users.get(uid, {}).get("name", "")
    is_group = chat_d.get("type") == "group"

    targets = [(t, m) for m, u in users.items() if m != uid for t in u.get("fcmTokens", [])]
    if not targets:
        return {"sent": 0}

    resp = messaging.send_each_for_multicast(messaging.MulticastMessage(
        tokens=[t for t, _ in targets],
        data={
            "chatId": chat_id,
            "messageId": message_id,
            "title": chat_d.get("title", "Семья") if is_group else sender_name,
            "sender": sender_name,
            "senderId": uid,
            "body": preview(msg_d),
            "group": "1" if is_group else "0",
        },
        android=messaging.AndroidConfig(priority="high", ttl=7 * 24 * 3600),
    ))

    # Drop tokens of uninstalled apps / reset devices.
    for (tok, owner), r in zip(targets, resp.responses):
        if not r.success and isinstance(r.exception, (messaging.UnregisteredError, messaging.SenderIdMismatchError)):
            db.collection("users").document(owner).update({"fcmTokens": firestore.ArrayRemove([tok])})
    return {"sent": resp.success_count}


# ---------- entry point ----------

def route(event: dict):
    method = event.get("httpMethod", "GET")
    action = (event.get("queryStringParameters") or {}).get("do", "")
    headers = {k.lower(): v for k, v in (event.get("headers") or {}).items()}
    body = event.get("body") or ""
    body = base64.b64decode(body) if event.get("isBase64Encoded") else body.encode()

    match (method, action):
        case ("GET", "health"):
            return {"ok": True}
        case ("GET", "members"):
            return members()
        case ("POST", "upload"):
            require_member(headers)
            return create_upload(body)
        case ("POST", "avatar"):
            return set_avatar(require_member(headers), body)
        case ("DELETE", "avatar"):
            return delete_avatar(require_member(headers))
        case ("POST", "notify"):
            return notify(require_member(headers), body)
    raise HttpError(404, "unknown action")


def handler(event, context):
    try:
        code, result = 200, route(event)
    except HttpError as e:
        code, result = e.code, {"detail": str(e)}
    return {"statusCode": code, "headers": {"Content-Type": "application/json; charset=utf-8"},
            "body": json.dumps(result, ensure_ascii=False)}
