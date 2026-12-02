import json
import os
import sys
import time
from datetime import datetime, timezone
from typing import Any, Dict, List

import requests
from google.cloud import firestore
from google.oauth2 import service_account

PROJECT_ID = os.environ.get("GCP_PROJECT_ID", "").strip()
DATABASE_ID = os.environ.get(
    "FIRESTORE_DATABASE",
    "ai-studio-android-macrocen-af822a8a-d28c-4eeb-b4fb-58fe5b42f429",
).strip()
COLLECTION = os.environ.get("FIRESTORE_COLLECTION", "master_catalog").strip()
GEMINI_API_KEY = os.environ.get("GEMINI_API_KEY", "").strip()
GEMINI_MODEL = os.environ.get("GEMINI_MODEL", "gemini-2.5-flash").strip()
BATCH_SIZE = int(os.environ.get("BATCH_SIZE", "40"))
MAX_DOCS = int(os.environ.get("MAX_DOCS", "0"))
DRY_RUN = os.environ.get("DRY_RUN", "false").lower() == "true"
OVERWRITE_ORIGINAL = os.environ.get("OVERWRITE_ORIGINAL", "false").lower() == "true"


def build_firestore_client() -> firestore.Client:
    sa_json = os.environ.get("GCP_SA_KEY", "").strip()
    if sa_json:
        info = json.loads(sa_json)
        creds = service_account.Credentials.from_service_account_info(info)
        return firestore.Client(
            project=PROJECT_ID or info.get("project_id"),
            database=DATABASE_ID,
            credentials=creds,
        )
    return firestore.Client(project=PROJECT_ID or None, database=DATABASE_ID)


def translate_batch_gemini(items: List[Dict[str, str]]) -> Dict[str, Dict[str, str]]:
    url = (
        f"https://generativelanguage.googleapis.com/v1beta/models/"
        f"{GEMINI_MODEL}:generateContent?key={GEMINI_API_KEY}"
    )
    prompt = (
        "You are a Turkish grocery catalog translator. Translate each item's `name` and `category` "
        "into natural Turkish grocery terminology. Preserve brand names, weights, and units. "
        "If already natural Turkish or empty, return unchanged. "
        "Return ONLY a JSON array of objects with keys: id, name_tr, category_tr.\n\n"
        f"Input:\n{json.dumps(items, ensure_ascii=False)}"
    )
    payload = {
        "contents": [{"parts": [{"text": prompt}]}],
        "generationConfig": {"temperature": 0.1, "responseMimeType": "application/json"},
    }
    for attempt in range(1, 5):
        resp = requests.post(url, json=payload, timeout=90)
        if resp.status_code == 200:
            raw_text = resp.json()["candidates"][0]["content"]["parts"][0]["text"]
            parsed = json.loads(raw_text)
            return {
                str(row["id"]): {
                    "name_tr": (row.get("name_tr") or "").strip(),
                    "category_tr": (row.get("category_tr") or "").strip(),
                }
                for row in parsed
                if "id" in row
            }
        if resp.status_code in (429, 500, 502, 503, 504):
            time.sleep(2**attempt)
            continue
        raise RuntimeError(f"Gemini API error ({resp.status_code}): {resp.text[:300]}")
    raise RuntimeError("Gemini API max retries exceeded.")


def translate_batch_fallback(items: List[Dict[str, str]]) -> Dict[str, Dict[str, str]]:
    from deep_translator import GoogleTranslator

    translator = GoogleTranslator(source="auto", target="tr")
    result: Dict[str, Dict[str, str]] = {}
    for item in items:
        name = item["name"]
        cat = item["category"]
        name_tr = translator.translate(name) if name else ""
        cat_tr = translator.translate(cat) if cat else ""
        result[item["id"]] = {
            "name_tr": (name_tr or name).strip(),
            "category_tr": (cat_tr or cat).strip(),
        }
    return result


def translate_batch(items: List[Dict[str, str]]) -> Dict[str, Dict[str, str]]:
    if GEMINI_API_KEY:
        return translate_batch_gemini(items)
    return translate_batch_fallback(items)


def commit_updates(
    db: firestore.Client,
    docs: List[firestore.DocumentSnapshot],
    translated: Dict[str, Dict[str, str]],
) -> int:
    now_iso = datetime.now(timezone.utc).isoformat()
    batch = db.batch()
    updated = 0
    for doc in docs:
        res = translated.get(doc.id)
        if not res:
            continue
        cur: Dict[str, Any] = doc.to_dict() or {}
        fields: Dict[str, Any] = {
            "name_tr": res["name_tr"] or cur.get("name", ""),
            "category_tr": res["category_tr"] or cur.get("category", ""),
            "trTranslated": True,
            "trTranslatedAt": now_iso,
        }
        if OVERWRITE_ORIGINAL:
            if cur.get("name") and "name_original" not in cur:
                fields["name_original"] = cur["name"]
            if cur.get("category") and "category_original" not in cur:
                fields["category_original"] = cur["category"]
            if res["name_tr"]:
                fields["name"] = res["name_tr"]
            if res["category_tr"]:
                fields["category"] = res["category_tr"]
        if not DRY_RUN:
            batch.set(doc.reference, fields, merge=True)
        updated += 1
    if not DRY_RUN and updated > 0:
        batch.commit()
    return updated


def flush_batch(
    db: firestore.Client,
    docs: List[firestore.DocumentSnapshot],
    total_updated: int,
    total_errors: int,
) -> tuple[int, int]:
    payload = [
        {
            "id": d.id,
            "name": str((d.to_dict() or {}).get("name") or "").strip(),
            "category": str((d.to_dict() or {}).get("category") or "").strip(),
        }
        for d in docs
    ]
    try:
        translated = translate_batch(payload)
        count = commit_updates(db, docs, translated)
        total_updated += count
        print(f"[INFO] Batch processed: +{count} (total={total_updated})")
    except Exception as exc:
        total_errors += len(docs)
        print(f"[ERROR] Batch failed ({len(docs)} docs): {exc}", file=sys.stderr)
    return total_updated, total_errors


def main() -> None:
    mode = f"gemini:{GEMINI_MODEL}" if GEMINI_API_KEY else "deep-translator:google"
    print(
        f"[INFO] Starting: project={PROJECT_ID} db={DATABASE_ID} col={COLLECTION} "
        f"mode={mode} batch={BATCH_SIZE} max_docs={MAX_DOCS or 'ALL'} "
        f"overwrite={OVERWRITE_ORIGINAL} dry_run={DRY_RUN}"
    )
    db = build_firestore_client()
    pending: List[firestore.DocumentSnapshot] = []
    skipped = total_updated = total_errors = 0

    for doc in db.collection(COLLECTION).stream():
        data = doc.to_dict() or {}
        if data.get("trTranslated") is True:
            skipped += 1
            continue
        if not str(data.get("name") or "").strip() and not str(data.get("category") or "").strip():
            skipped += 1
            continue
        pending.append(doc)
        if MAX_DOCS > 0 and (total_updated + len(pending)) >= MAX_DOCS:
            break
        if len(pending) >= BATCH_SIZE:
            total_updated, total_errors = flush_batch(db, pending, total_updated, total_errors)
            pending = []

    if pending:
        total_updated, total_errors = flush_batch(db, pending, total_updated, total_errors)

    print(f"[DONE] updated={total_updated} skipped={skipped} errors={total_errors} dry_run={DRY_RUN}")
    if total_errors > 0:
        sys.exit(1)


if __name__ == "__main__":
    main()
