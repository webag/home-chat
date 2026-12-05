"""Home Chat API: file storage, push notifications, member list.

Messages themselves live in Firestore; this service only handles what the
free Firebase plan can't: storing attachments and sending FCM pushes.
"""
import os
import re
import secrets
import shutil
import threading
import time
from pathlib import Path
from urllib.parse import quote

import firebase_admin
from fastapi import FastAPI, Header, HTTPException, Request
from fastapi.concurrency import run_in_threadpool
from firebase_admin import auth, credentials, firestore, messaging
from pydantic import BaseModel

FILES_DIR = Path(os.environ.get("FILES_DIR", "/data/files"))
MAX_FILE_BYTES = int(os.environ.get("MAX_FILE_MB", "50")) * 1024 * 1024
MAX_TOTAL_BYTES = int(os.environ.get("MAX_TOTAL_MB", "3072")) * 1024 * 1024
MIN_DISK_FREE_BYTES = 500 * 1024 * 1024
# Avatars live apart from attachments so the quota cleanup never deletes them.
AVATARS_DIR = FILES_DIR / "avatars"
MAX_AVATAR_BYTES = 2 * 1024 * 1024
PHOTO_THUMBNAILS_DIR = FILES_DIR / "photo-thumbnails"
MAX_PHOTO_THUMBNAIL_BYTES = 256 * 1024
MAX_PHOTO_THUMBNAILS_BYTES = 128 * 1024 * 1024
MAX_PHOTO_THUMBNAILS = 8192

FILES_DIR.mkdir(parents=True, exist_ok=True)
firebase_admin.initialize_app(credentials.Certificate(os.environ.get("SA_PATH", "/app/service-account.json")))
db = firestore.client()
app = FastAPI(docs_url=None, redoc_url=None)
quota_lock = threading.Lock()


def require_member(authorization: str | None) -> dict:
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(401, "no token")
    try:
        token = auth.verify_id_token(authorization[7:])
    except Exception:
        raise HTTPException(401, "bad token")
    if not token.get("family"):
        raise HTTPException(403, "not a family member")
    return token


@app.get("/health")
def health():
    return {"ok": True}


@app.get("/members")
def members():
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
        name = (stem[: 90] + dot + ext[:9]) if dot else name[:100]
    return name


def enforce_quota():
    """Delete oldest uploads once total size exceeds the limit (down to 90%)."""
    with quota_lock:
        entries = []
        total = 0
        for d in FILES_DIR.iterdir():
            if not d.is_dir() or d in (AVATARS_DIR, PHOTO_THUMBNAILS_DIR):
                continue
            size = sum(f.stat().st_size for f in d.iterdir() if f.is_file())
            entries.append((d.stat().st_mtime, size, d))
            total += size
        if total <= MAX_TOTAL_BYTES:
            return
        entries.sort()
        target = MAX_TOTAL_BYTES * 0.9
        for _, size, d in entries:
            if total <= target:
                break
            shutil.rmtree(d, ignore_errors=True)
            total -= size


def store_photo_thumbnail(data: bytearray) -> dict:
    if len(data) < 20 or data[:4] != b"RIFF" or data[8:12] != b"WEBP":
        raise HTTPException(415, "photo thumbnail must be webp")
    fname = secrets.token_urlsafe(16) + ".webp"
    path = PHOTO_THUMBNAILS_DIR / fname
    with quota_lock:
        PHOTO_THUMBNAILS_DIR.mkdir(exist_ok=True)
        entries = []
        total = len(data)
        for existing in PHOTO_THUMBNAILS_DIR.iterdir():
            if existing.is_file():
                stat = existing.stat()
                entries.append((stat.st_mtime_ns, stat.st_size, existing))
                total += stat.st_size
        count = len(entries) + 1
        if total > MAX_PHOTO_THUMBNAILS_BYTES or count > MAX_PHOTO_THUMBNAILS:
            entries.sort()
            for _, size, existing in entries:
                existing.unlink()
                total -= size
                count -= 1
                if total <= MAX_PHOTO_THUMBNAILS_BYTES and count <= MAX_PHOTO_THUMBNAILS:
                    break
        try:
            path.write_bytes(data)
        except OSError:
            path.unlink(missing_ok=True)
            raise
    return {"path": f"{PHOTO_THUMBNAILS_DIR.name}/{fname}", "name": fname, "size": len(data)}


@app.post("/upload")
async def upload(
    request: Request,
    name: str,
    authorization: str | None = Header(None),
    photo_thumbnail: bool = False,
):
    await run_in_threadpool(require_member, authorization)
    if shutil.disk_usage(FILES_DIR).free < MIN_DISK_FREE_BYTES:
        raise HTTPException(507, "server disk is full")

    if photo_thumbnail:
        data = bytearray()
        async for chunk in request.stream():
            if len(data) + len(chunk) > MAX_PHOTO_THUMBNAIL_BYTES:
                raise HTTPException(413, "photo thumbnail too large")
            data.extend(chunk)
        return await run_in_threadpool(store_photo_thumbnail, data)

    file_id = secrets.token_urlsafe(16)
    fname = safe_name(name)
    folder = FILES_DIR / file_id
    folder.mkdir()
    path = folder / fname
    size = 0
    try:
        with open(path, "wb") as f:
            async for chunk in request.stream():
                size += len(chunk)
                if size > MAX_FILE_BYTES:
                    raise HTTPException(413, "file too large")
                f.write(chunk)
    except BaseException:
        shutil.rmtree(folder, ignore_errors=True)
        raise
    await run_in_threadpool(enforce_quota)
    return {"path": f"{file_id}/{quote(fname)}", "name": fname, "size": size}


# ---------- avatars ----------

@app.post("/avatar")
async def set_avatar(request: Request, authorization: str | None = Header(None)):
    """Stores the caller's avatar (square WebP made by the app) and points users/{uid}.avatar at it."""
    uid = (await run_in_threadpool(require_member, authorization))["uid"]
    data = bytearray()
    async for chunk in request.stream():
        data += chunk
        if len(data) > MAX_AVATAR_BYTES:
            raise HTTPException(413, "avatar too large")
    if data[:4] != b"RIFF" or data[8:12] != b"WEBP":
        raise HTTPException(415, "avatar must be webp")

    folder = AVATARS_DIR / uid
    shutil.rmtree(folder, ignore_errors=True)  # keep only the current one
    folder.mkdir(parents=True)
    # A new random name each time, so cached copies of the old avatar never show up.
    name = secrets.token_urlsafe(12) + ".webp"
    (folder / name).write_bytes(data)
    path = f"avatars/{uid}/{name}"
    await run_in_threadpool(lambda: db.collection("users").document(uid).update({"avatar": path}))
    return {"path": path}


@app.delete("/avatar")
def delete_avatar(authorization: str | None = Header(None)):
    uid = require_member(authorization)["uid"]
    shutil.rmtree(AVATARS_DIR / uid, ignore_errors=True)
    db.collection("users").document(uid).update({"avatar": firestore.DELETE_FIELD})
    return {"ok": True}


# ---------- push ----------

class NotifyIn(BaseModel):
    chatId: str
    messageId: str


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


@app.post("/notify")
def notify(body: NotifyIn, authorization: str | None = Header(None)):
    token = require_member(authorization)
    uid = token["uid"]
    chat_ref = db.collection("chats").document(body.chatId)
    chat = chat_ref.get()
    if not chat.exists or uid not in chat.get("members"):
        raise HTTPException(403, "not in chat")
    msg = chat_ref.collection("messages").document(body.messageId).get()
    if not msg.exists or msg.get("senderId") != uid:
        raise HTTPException(404, "message not found")
    chat_d, msg_d = chat.to_dict(), msg.to_dict()

    user_refs = [db.collection("users").document(m) for m in chat_d["members"]]
    users = {u.id: u.to_dict() for u in db.get_all(user_refs) if u.exists}
    sender_name = users.get(uid, {}).get("name", "")
    is_group = chat_d.get("type") == "group"

    targets = []  # (token, owner uid)
    for m, u in users.items():
        if m != uid:
            targets += [(t, m) for t in u.get("fcmTokens", [])]
    if not targets:
        return {"sent": 0}

    data = {
        "chatId": body.chatId,
        "messageId": body.messageId,
        "title": chat_d.get("title", "Семья") if is_group else sender_name,
        "sender": sender_name,
        "senderId": uid,
        "body": preview(msg_d),
        "group": "1" if is_group else "0",
    }
    resp = messaging.send_each_for_multicast(messaging.MulticastMessage(
        tokens=[t for t, _ in targets],
        data=data,
        android=messaging.AndroidConfig(priority="high", ttl=7 * 24 * 3600),
    ))

    # Drop tokens of uninstalled apps / reset devices.
    for (tok, owner), r in zip(targets, resp.responses):
        if not r.success and isinstance(r.exception, (messaging.UnregisteredError, messaging.SenderIdMismatchError)):
            db.collection("users").document(owner).update({"fcmTokens": firestore.ArrayRemove([tok])})
    return {"sent": resp.success_count}
