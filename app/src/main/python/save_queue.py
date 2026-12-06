import json
import os
import sqlite3
import threading
import uuid
from contextlib import contextmanager

_DB_PATH = None
_PATH_LOCK = threading.RLock()

ALLOWED_KINDS = ("chat_history", "memory")


def configure(data_dir):
    """Configure and initialize the app-private SQLite queue."""
    global _DB_PATH

    if not isinstance(data_dir, str) or not data_dir:
        raise ValueError("Invalid data directory")

    os.makedirs(data_dir, mode=0o700, exist_ok=True)
    path = os.path.join(data_dir, "jannat_pending_saves.db")

    with _PATH_LOCK:
        _DB_PATH = path
        with _connect() as connection:
            connection.execute("""
                CREATE TABLE IF NOT EXISTS pending_saves (
                    id TEXT PRIMARY KEY,
                    kind TEXT NOT NULL
                        CHECK(kind IN ('chat_history', 'memory')),
                    user_id TEXT NOT NULL,
                    payload_json TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT NOT NULL DEFAULT ''
                )
            """)
            connection.execute("""
                CREATE INDEX IF NOT EXISTS idx_pending_saves_order
                ON pending_saves(created_at, id)
            """)
        _secure_file(path)

    return path


def _require_path():
    if not _DB_PATH:
        raise RuntimeError("Save queue is not configured")
    return _DB_PATH


def _secure_file(path):
    try:
        if os.path.isfile(path):
            os.chmod(path, 0o600)
    except OSError:
        pass


@contextmanager
def _connect():
    path = _require_path()
    connection = sqlite3.connect(path, timeout=15)
    connection.row_factory = sqlite3.Row

    try:
        connection.execute("PRAGMA busy_timeout = 15000")
        connection.execute("PRAGMA synchronous = FULL")
        yield connection
        connection.commit()
    except Exception:
        connection.rollback()
        raise
    finally:
        connection.close()
        _secure_file(path)


def enqueue(kind, user_id, payload, entry_id=None, created_at=None):
    """Persist one item before attempting its network upload."""
    if kind not in ALLOWED_KINDS:
        raise ValueError("Invalid queue item kind")

    if not isinstance(user_id, str) or not user_id.strip():
        raise ValueError("Invalid user ID")

    if not isinstance(payload, dict):
        raise ValueError("Payload must be a dictionary")

    item_id = entry_id or uuid.uuid4().hex

    if not isinstance(item_id, str) or not item_id:
        raise ValueError("Invalid queue item ID")

    payload_json = json.dumps(
        payload,
        ensure_ascii=False,
        separators=(",", ":")
    )

    import time
    timestamp = int(created_at if created_at is not None
                    else time.time() * 1000)

    with _connect() as connection:
        connection.execute("""
            INSERT INTO pending_saves
            (id, kind, user_id, payload_json, created_at)
            VALUES (?, ?, ?, ?, ?)
        """, (item_id, kind, user_id, payload_json, timestamp))

    return item_id


def enqueue_many(items):
    """Atomically persist multiple queue items in one SQLite transaction."""
    import time

    if not isinstance(items, (list, tuple)) or not items:
        raise ValueError("Queue items must be a non-empty list")

    prepared = []
    seen_ids = set()

    for item in items:
        if not isinstance(item, dict):
            raise ValueError("Invalid queue item")

        kind = item.get("kind")
        user_id = item.get("user_id")
        payload = item.get("payload")

        if kind not in ALLOWED_KINDS:
            raise ValueError("Invalid queue item kind")
        if not isinstance(user_id, str) or not user_id.strip():
            raise ValueError("Invalid user ID")
        if not isinstance(payload, dict):
            raise ValueError("Payload must be a dictionary")

        item_id = item.get("entry_id") or uuid.uuid4().hex
        if not isinstance(item_id, str) or not item_id:
            raise ValueError("Invalid queue item ID")
        if item_id in seen_ids:
            raise ValueError("Duplicate queue item ID")
        seen_ids.add(item_id)

        payload_json = json.dumps(
            payload, ensure_ascii=False, separators=(",", ":")
        )
        created_at = int(
            item.get("created_at")
            if item.get("created_at") is not None
            else time.time() * 1000
        )

        prepared.append((
            item_id, kind, user_id, payload_json, created_at
        ))

    with _connect() as connection:
        connection.executemany("""
            INSERT INTO pending_saves
            (id, kind, user_id, payload_json, created_at)
            VALUES (?, ?, ?, ?, ?)
        """, prepared)

    return [item[0] for item in prepared]


def update_payload(entry_id, payload):
    """Update a pending item's payload without changing its stable ID."""
    if not isinstance(entry_id, str) or not entry_id:
        raise ValueError("Invalid queue item ID")
    if not isinstance(payload, dict):
        raise ValueError("Payload must be a dictionary")

    payload_json = json.dumps(
        payload, ensure_ascii=False, separators=(",", ":")
    )

    with _connect() as connection:
        cursor = connection.execute("""
            UPDATE pending_saves
            SET payload_json = ?
            WHERE id = ?
        """, (payload_json, entry_id))
        return cursor.rowcount > 0


def get_pending(limit=20, user_id=None):
    """Return pending entries in creation order, optionally for one user."""
    limit = max(1, min(int(limit), 500))

    with _connect() as connection:
        if user_id is not None:
            if not isinstance(user_id, str) or not user_id.strip():
                raise ValueError("Invalid user ID")

            rows = connection.execute("""
                SELECT id, kind, user_id, payload_json,
                       created_at, attempts, last_error
                FROM pending_saves
                WHERE user_id = ?
                ORDER BY created_at ASC, id ASC
                LIMIT ?
            """, (user_id, limit)).fetchall()
        else:
            rows = connection.execute("""
                SELECT id, kind, user_id, payload_json,
                       created_at, attempts, last_error
                FROM pending_saves
                ORDER BY created_at ASC, id ASC
                LIMIT ?
            """, (limit,)).fetchall()

    result = []
    for row in rows:
        item = dict(row)
        item["payload"] = json.loads(item.pop("payload_json"))
        result.append(item)

    return result


def mark_done(entry_id):
    """Remove an item only after confirmed remote success."""
    with _connect() as connection:
        cursor = connection.execute(
            "DELETE FROM pending_saves WHERE id = ?",
            (entry_id,)
        )
        return cursor.rowcount > 0


def record_attempt(entry_id, error):
    """Keep failed items and record a short diagnostic."""
    error_text = str(error)[:300]

    with _connect() as connection:
        cursor = connection.execute("""
            UPDATE pending_saves
            SET attempts = attempts + 1,
                last_error = ?
            WHERE id = ?
        """, (error_text, entry_id))
        return cursor.rowcount > 0


def cancel_memory(user_id, document_id):
    """Cancel one queued memory using its stable document ID."""
    with _connect() as connection:
        cursor = connection.execute("""
            DELETE FROM pending_saves
            WHERE kind = 'memory'
              AND user_id = ?
              AND id = ?
        """, (user_id, document_id))
        return cursor.rowcount > 0


def cancel_all_memories(user_id):
    """Cancel all queued memory items belonging to one user."""
    with _connect() as connection:
        cursor = connection.execute("""
            DELETE FROM pending_saves
            WHERE kind = 'memory' AND user_id = ?
        """, (user_id,))
        return cursor.rowcount


def get_stats():
    """Return queue counts without exposing saved message contents."""
    with _connect() as connection:
        rows = connection.execute("""
            SELECT kind, COUNT(*) AS total
            FROM pending_saves
            GROUP BY kind
        """).fetchall()

    counts = {"chat_history": 0, "memory": 0}
    for row in rows:
        counts[row["kind"]] = row["total"]

    return counts
