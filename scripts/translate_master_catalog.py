import json, os, sys, time
from datetime import datetime, timezone
from typing import Any, Dict, List, Optional
import requests
from google.cloud import firestore
from google.cloud.firestore_v1.base_query import FieldFilter
from google.oauth2 import service_account

PROJECT_ID = os.environ.get("GCP_PROJECT_ID", "").strip()
DATABASE_ID = os.environ.get("FIRESTORE_DATABASE", "ai-studio-android-macrocen-af822a8a-d28c-4eeb-b4fb-58fe5b42f429").strip()
COLLECTION = os.environ.get("FIRESTORE_COLLECTION", "master_catalog").strip()
GEMINI_API_KEY = os.environ.get("GEMINI_API_KEY", "").strip()
GEMINI_MODEL = os.environ.get("GEMINI_MODEL", "gemini-3.5-flash-lite").strip()
BATCH_SIZE = int(os.environ.get("BATCH_SIZE", "40"))
MAX_DOCS = int(os.environ.get("MAX_DOCS", "0"))
DRY_RUN = os.environ.get("DRY_RUN", "false").lower() == "true"
OVERWRITE_ORIGINAL = os.environ.get("OVERWRITE_ORIGINAL", "false").lower() == "true"
RESET_CURSOR = os.environ.get("RESET_CURSOR", "false").lower() == "true"
RECHECK_INCOMPLETE = os.environ.get("RECHECK_INCOMPLETE", "false").lower() == "true"
RECENT_HOURS = float(os.environ.get("RECENT_HOURS", "0"))
CURSOR_DOC = "recheck_cursor" if RECHECK_INCOMPLETE else "translation_cursor"
PAGE_LIMIT, MAX_CONSECUTIVE_ERRORS = 200, 5
TR_NATIVE = {"migros", "macrocenter", "sok", "marketfiyati", "a101", "carrefoursa", "filemarket", "hakmar"}
CACHE: Dict[str, str] = {}

def log(m: str) -> None:
    print(m, flush=True)

def build_db() -> firestore.Client:
    sa = os.environ.get("GCP_SA_KEY", "").strip()
    if sa:
        info = json.loads(sa)
        creds = service_account.Credentials.from_service_account_info(info)
        return firestore.Client(project=PROJECT_ID or info.get("project_id"), database=DATABASE_ID, credentials=creds)
    return firestore.Client(project=PROJECT_ID or None, database=DATABASE_ID)

def load_cursor(db: firestore.Client) -> Optional[str]:
    if RESET_CURSOR:
        return None
    snap = db.collection("_meta").document(CURSOR_DOC).get()
    return (str((snap.to_dict() or {}).get("lastDocId") or "").strip() or None) if snap.exists else None

def save_cursor(db: firestore.Client, last_id: str) -> None:
    if not DRY_RUN:
        db.collection("_meta").document(CURSOR_DOC).set(
            {"lastDocId": last_id, "updatedAt": datetime.now(timezone.utc).isoformat()}, merge=True
        )

def translate_gemini(items: List[Dict[str, str]]) -> Dict[str, Dict[str, str]]:
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{GEMINI_MODEL}:generateContent?key={GEMINI_API_KEY}"
    prompt = (
        "You are a Turkish supermarket catalog specialist. For each item (brand, name, category):\n"
        "1. Translate `name` into natural Turkish grocery wording (`name_tr`). Keep ONLY real brand names and weights/units; "
        "MUST translate all foreign descriptors/flavors/pack words (e.g. Maxi Formato->Büyük Boy, Classic->Klasik, Extra Virgin->Natürel Sızma, Sans Sucre->Şekersiz, Dark Chocolate->Bitter Çikolata). "
        "If the name lacks the product type in Turkish (e.g. brand=Lavazza, name=Crema e Gusto Classico Maxi Formato), clarify naturally in Turkish (e.g. Crema e Gusto Klasik Öğütülmüş Kahve Büyük Boy).\n"
        "2. Translate `category` into concise Turkish (`category_tr`). If `category` is empty, MUST infer the best Turkish supermarket category from brand+name (e.g. Kahve, Çikolata, Makarna, İçecek, Atıştırmalık, Süt Ürünleri, Temizlik, Kişisel Bakım).\n"
        "Return ONLY a JSON array: [{id, name_tr, category_tr}].\n"
        + json.dumps(items, ensure_ascii=False)
    )
    body = {"contents": [{"parts": [{"text": prompt}]}], "generationConfig": {"temperature": 0.1, "responseMimeType": "application/json"}}
    for a in range(1, 5):
        r = requests.post(url, json=body, timeout=90)
        if r.status_code == 200:
            rows = json.loads(r.json()["candidates"][0]["content"]["parts"][0]["text"])
            return {str(x["id"]): {"name_tr": (x.get("name_tr") or "").strip(), "category_tr": (x.get("category_tr") or "").strip()} for x in rows if "id" in x}
        if r.status_code in (429, 500, 502, 503, 504):
            time.sleep(2**a)
            continue
        raise RuntimeError(f"Gemini {r.status_code}: {r.text[:200]}")
    raise RuntimeError("Gemini max retries")

def _google_chunk(texts: List[str]) -> List[str]:
    from deep_translator import GoogleTranslator
    tr = GoogleTranslator(source="auto", target="tr")
    cleaned = [t.replace("\n", " ").strip() for t in texts]
    for a in range(1, 5):
        try:
            time.sleep(0.45)
            lines = (tr.translate("\n".join(cleaned)) or "").split("\n")
            if len(lines) == len(cleaned):
                return [l.strip() for l in lines]
            return [(time.sleep(0.35) or (tr.translate(t) or t).strip()) for t in cleaned]
        except Exception as e:
            log(f"[WARN] Google retry {a}: {e}")
            time.sleep(2**a)
    raise RuntimeError("GoogleTranslator max retries")

def translate_fallback(items: List[Dict[str, str]]) -> Dict[str, Dict[str, str]]:
    missing = [t for t in dict.fromkeys(v for i in items for v in (i["name"], i["category"]) if v) if t not in CACHE]
    chunk, clen = [], 0
    for t in missing:
        if chunk and (clen + len(t) + 1 > 3200 or len(chunk) >= 35):
            for s, d in zip(chunk, _google_chunk(chunk)):
                CACHE[s] = d or s
            chunk, clen = [], 0
        chunk.append(t)
        clen += len(t) + 1
    if chunk:
        for s, d in zip(chunk, _google_chunk(chunk)):
            CACHE[s] = d or s
    return {i["id"]: {"name_tr": CACHE.get(i["name"], i["name"]), "category_tr": CACHE.get(i["category"], i["category"])} for i in items}

def commit_docs(db: firestore.Client, docs: List[firestore.DocumentSnapshot], tr: Dict[str, Dict[str, str]]) -> int:
    now_iso, batch, n = datetime.now(timezone.utc).isoformat(), db.batch(), 0
    for doc in docs:
        res = tr.get(doc.id)
        if not res:
            continue
        cur: Dict[str, Any] = doc.to_dict() or {}
        f: Dict[str, Any] = {
            "name_tr": res["name_tr"] or cur.get("name", ""),
            "category_tr": res["category_tr"] or cur.get("category_tr") or cur.get("category", ""),
            "trTranslated": True, "trTranslatedAt": now_iso, "trQualityV2": True,
        }
        if OVERWRITE_ORIGINAL:
            if cur.get("name") and "name_original" not in cur: f["name_original"] = cur["name"]
            if cur.get("category") and "category_original" not in cur: f["category_original"] = cur["category"]
            if res["name_tr"]: f["name"] = res["name_tr"]
            if res["category_tr"]: f["category"] = res["category_tr"]
        if not DRY_RUN:
            batch.set(doc.reference, f, merge=True)
        n += 1
    if not DRY_RUN and n > 0:
        batch.commit()
    return n

def commit_native(db: firestore.Client, docs: List[firestore.DocumentSnapshot]) -> int:
    if not docs:
        return 0
    now_iso, batch = datetime.now(timezone.utc).isoformat(), db.batch()
    for doc in docs:
        cur: Dict[str, Any] = doc.to_dict() or {}
        if not DRY_RUN:
            batch.set(doc.reference, {"name_tr": str(cur.get("name") or "").strip(), "category_tr": str(cur.get("category") or "").strip(), "trTranslated": True, "trTranslatedAt": now_iso}, merge=True)
    if not DRY_RUN:
        batch.commit()
    return len(docs)

def run_batch(db: firestore.Client, pending: List[firestore.DocumentSnapshot]) -> int:
    payload = [
        {
            "id": d.id,
            "brand": str((d.to_dict() or {}).get("brand") or "").strip(),
            "name": str((d.to_dict() or {}).get("name") or "").strip(),
            "category": str((d.to_dict() or {}).get("category") or "").strip(),
        }
        for d in pending
    ]
    res = translate_gemini(payload) if GEMINI_API_KEY else translate_fallback(payload)
    return commit_docs(db, pending, res)

def needs_recheck(data: Dict[str, Any], source: str) -> bool:
    if source in TR_NATIVE or data.get("trQualityV2") is True:
        return False
    if data.get("trTranslated") is not True:
        return True
    name = str(data.get("name") or "").strip()
    name_tr = str(data.get("name_tr") or "").strip()
    cat_tr = str(data.get("category_tr") or "").strip()
    return (not cat_tr) or (bool(name) and name_tr.lower() == name.lower())

def run_recent(db: firestore.Client) -> None:
    cutoff_ms = int((time.time() - RECENT_HOURS * 3600) * 1000)
    mode = f"gemini:{GEMINI_MODEL}" if GEMINI_API_KEY else "deep-translator:google-batched"
    log(f"[INFO] Recent mode: db={DATABASE_ID} col={COLLECTION} mode={mode} hours={RECENT_HOURS} cutoff_ms={cutoff_ms} max_docs={MAX_DOCS or 'ALL'} dry_run={DRY_RUN}")
    q = db.collection(COLLECTION).where(filter=FieldFilter("updatedAt", ">=", cutoff_ms))
    if MAX_DOCS > 0:
        q = q.limit(MAX_DOCS)
    reads = skipped = updated = errors = consec = 0
    native_docs, pending = [], []
    for doc in q.stream():
        reads += 1
        data = doc.to_dict() or {}
        source = str(data.get("source") or "").strip().lower()
        name, cat = str(data.get("name") or "").strip(), str(data.get("category") or "").strip()
        if (not name and not cat) or data.get("trTranslated") is True:
            skipped += 1
            continue
        if source in TR_NATIVE:
            native_docs.append(doc)
            if len(native_docs) >= 350:
                updated += commit_native(db, native_docs)
                native_docs = []
            continue
        pending.append(doc)
        if len(pending) >= BATCH_SIZE:
            try:
                updated += run_batch(db, pending)
                consec = 0
            except Exception as e:
                errors += len(pending)
                consec += 1
                log(f"[ERROR] Batch ({len(pending)}): {e}")
            pending = []
            if consec >= MAX_CONSECUTIVE_ERRORS:
                break
    if native_docs:
        updated += commit_native(db, native_docs)
    if pending and consec < MAX_CONSECUTIVE_ERRORS:
        try:
            updated += run_batch(db, pending)
        except Exception as e:
            errors += len(pending)
            log(f"[ERROR] Tail ({len(pending)}): {e}")
    log(f"[DONE] mode=recent reads={reads} updated={updated} skipped={skipped} errors={errors} dry_run={DRY_RUN}")
    if errors > 0:
        sys.exit(1)

def main() -> None:
    db = build_db()
    if RECENT_HOURS > 0:
        run_recent(db)
        return
    last_id = load_cursor(db) or ""
    mode = f"gemini:{GEMINI_MODEL}" if GEMINI_API_KEY else "deep-translator:google-batched"
    log(f"[INFO] Start: db={DATABASE_ID} col={COLLECTION} mode={mode} recheck={RECHECK_INCOMPLETE} max_docs={MAX_DOCS or 'ALL'} cursor={last_id or 'START'} dry_run={DRY_RUN}")
    col_ref = db.collection(COLLECTION)
    skipped = reads = updated = errors = consec = 0
    reached_end = False

    while True:
        rem = (MAX_DOCS - reads) if MAX_DOCS > 0 else PAGE_LIMIT
        if MAX_DOCS > 0 and rem <= 0:
            break
        fetch_n = min(PAGE_LIMIT, rem) if MAX_DOCS > 0 else PAGE_LIMIT
        q = col_ref.order_by("__name__").limit(fetch_n)
        if last_id:
            q = q.start_after((col_ref.document(last_id),))
        page = list(q.stream())
        if not page:
            reached_end = True
            break
        reads += len(page)
        native_docs, pending = [], []
        for doc in page:
            last_id = doc.id
            data = doc.to_dict() or {}
            source = str(data.get("source") or "").strip().lower()
            name, cat = str(data.get("name") or "").strip(), str(data.get("category") or "").strip()
            if not name and not cat:
                skipped += 1
                continue
            if RECHECK_INCOMPLETE:
                if not needs_recheck(data, source):
                    skipped += 1
                    continue
            else:
                if data.get("trTranslated") is True:
                    skipped += 1
                    continue
                if source in TR_NATIVE:
                    native_docs.append(doc)
                    if len(native_docs) >= 350:
                        updated += commit_native(db, native_docs)
                        native_docs = []
                    continue
            pending.append(doc)
            if len(pending) >= BATCH_SIZE:
                try:
                    updated += run_batch(db, pending)
                    consec = 0
                except Exception as e:
                    errors += len(pending)
                    consec += 1
                    log(f"[ERROR] Batch ({len(pending)}): {e}")
                pending = []
                if consec >= MAX_CONSECUTIVE_ERRORS:
                    break
        if native_docs:
            updated += commit_native(db, native_docs)
        if pending and consec < MAX_CONSECUTIVE_ERRORS:
            try:
                updated += run_batch(db, pending)
                consec = 0
            except Exception as e:
                errors += len(pending)
                consec += 1
                log(f"[ERROR] Tail ({len(pending)}): {e}")
        save_cursor(db, last_id)
        log(f"[INFO] Page: reads={reads} updated={updated} skipped={skipped} cursor={last_id}")
        if consec >= MAX_CONSECUTIVE_ERRORS or len(page) < fetch_n:
            reached_end = len(page) < fetch_n
            break

    if reached_end and consec == 0:
        save_cursor(db, "")
        log("[INFO] Full pass complete; cursor reset.")
    log(f"[DONE] reads={reads} updated={updated} skipped={skipped} errors={errors} dry_run={DRY_RUN}")
    if errors > 0:
        sys.exit(1)

if __name__ == "__main__":
    main()
