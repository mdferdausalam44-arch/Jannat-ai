
import os
import json
import uuid
import time
import urllib.request
import urllib.error
import urllib.parse
import re
from datetime import datetime, timezone, timedelta

PROJECT_ID = "jannat-ai-memory"
GEMINI_MODEL = "gemini-3.5-flash-lite"


BANGLADESH_TZ = timezone(timedelta(hours=6))


def conversation_date(timestamp_ms):
    """Convert a Firestore millisecond timestamp to Bangladesh local date."""
    try:
        moment = datetime.fromtimestamp(
            int(timestamp_ms) / 1000,
            tz=timezone.utc
        ).astimezone(BANGLADESH_TZ)
        return moment.strftime("%Y-%m-%d")
    except (TypeError, ValueError, OverflowError):
        return "unknown"


def get_today_date():
    return datetime.now(BANGLADESH_TZ).strftime("%Y-%m-%d")


def request_json(url, data=None, token=None, method=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token

    body = None
    http_method = method or ("POST" if data is not None else "GET")

    if data is not None:
        body = json.dumps(data).encode("utf-8")

    req = urllib.request.Request(
        url, data=body, headers=headers, method=http_method
    )

    try:
        with urllib.request.urlopen(req, timeout=60) as response:
            return json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as error:
        try:
            error_body = error.read(8192).decode("utf-8", errors="replace")
            error_data = json.loads(error_body)
            details = error_data.get("error", {})
            if isinstance(details, dict):
                error_status = str(details.get("status", "UNKNOWN"))
                error_message = str(details.get("message", "No error message"))
            else:
                error_status = "UNKNOWN"
                error_message = "Unrecognized API error response"
        except Exception:
            error_status = "UNKNOWN"
            error_message = "Could not parse API error response"

        host = url.split("://", 1)[-1].split("/", 1)[0].split("?", 1)[0]
        if "generativelanguage.googleapis.com" in host:
            service = "Gemini"
        elif "firestore.googleapis.com" in host:
            service = "Firestore"
        elif "identitytoolkit.googleapis.com" in host:
            service = "Firebase Auth"
        else:
            service = "External API"

        error.jannat_api_service = service
        error.jannat_api_status = error_status
        error.jannat_api_message = error_message[:300]

        print(
            "API_ERROR:",
            service,
            "HTTP", error.code,
            "STATUS", error_status,
            "MESSAGE", error_message[:300],
            flush=True
        )
        raise


def read_memories(token, user_id):
    url = (
        "https://firestore.googleapis.com/v1/projects/"
        + PROJECT_ID
        + "/databases/(default)/documents/users/"
        + user_id
        + "/memories"
    )

    try:
        result = request_json(url, token=token)
        memories = []

        for doc in result.get("documents", []):
            fields = doc.get("fields", {})
            value = fields.get("memory", {}).get("stringValue", "")
            if value:
                memories.append(value)

        return memories

    except urllib.error.HTTPError as error:
        if error.code == 404:
            return []
        raise



def list_memory_documents(token, user_id):
    base = (
        "https://firestore.googleapis.com/v1/projects/"
        + PROJECT_ID
        + "/databases/(default)/documents/users/"
        + user_id
        + "/memories"
    )
    documents = []
    page_token = None

    while True:
        params = {"pageSize": "100"}
        if page_token:
            params["pageToken"] = page_token

        url = base + "?" + urllib.parse.urlencode(params)

        try:
            result = request_json(url, token=token)
        except urllib.error.HTTPError as error:
            if error.code == 404:
                return documents
            raise

        for doc in result.get("documents", []):
            name = doc.get("name", "")
            document_id = name.rsplit("/", 1)[-1]
            value = (
                doc.get("fields", {})
                .get("memory", {})
                .get("stringValue", "")
            )
            if document_id and value:
                documents.append({
                    "id": document_id,
                    "memory": value
                })

        page_token = result.get("nextPageToken")
        if not page_token:
            break

    return documents


def delete_memory_document(token, user_id, document_id):
    if not isinstance(document_id, str) or not re.fullmatch(
        r"[A-Za-z0-9_-]{1,128}", document_id
    ):
        raise ValueError("Invalid memory document ID")

    url = (
        "https://firestore.googleapis.com/v1/projects/"
        + PROJECT_ID
        + "/databases/(default)/documents/users/"
        + user_id
        + "/memories/"
        + document_id
    )

    req = urllib.request.Request(
        url,
        headers={"Authorization": "Bearer " + token},
        method="DELETE"
    )

    try:
        with urllib.request.urlopen(req, timeout=30) as response:
            return response.status in (200, 202, 204)
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return False
        raise


def save_memory(token, user_id, memory, document_id=None):
    base = (
        "https://firestore.googleapis.com/v1/projects/"
        + PROJECT_ID
        + "/databases/(default)/documents/users/"
        + user_id
        + "/memories"
    )
    payload = {"fields": {"memory": {"stringValue": memory}}}

    if document_id is None:
        request_json(
            base + "?documentId=" + uuid.uuid4().hex,
            payload,
            token
        )
        return

    if (
        not isinstance(document_id, str)
        or not document_id
        or len(document_id) > 128
        or not document_id.isascii()
        or not all(ch.isalnum() or ch in "_-" for ch in document_id)
    ):
        raise ValueError("Invalid Firestore document ID")

    request_json(
        base + "/" + document_id,
        payload,
        token,
        method="PATCH"
    )


def read_history(token, user_id):
    url = (
        "https://firestore.googleapis.com/v1/projects/"
        + PROJECT_ID
        + "/databases/(default)/documents/users/"
        + user_id
        + "/chat_history?pageSize=20&orderBy=createdAt%20desc"
    )
    try:
        result = request_json(url, token=token)
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return []
        raise

    history = []
    for doc in reversed(result.get("documents", [])):
        fields = doc.get("fields", {})
        user_message = fields.get("userMessage", {}).get("stringValue", "")
        answer = fields.get("answer", {}).get("stringValue", "")
        if user_message:
            history.append({"role": "user", "parts": [{"text": user_message}]})
        if answer:
            history.append({"role": "model", "parts": [{"text": answer}]})
    return history[-20:]



def read_today_history(token, user_id, limit=10):
    """Read only today's conversations using Bangladesh local date."""
    url = (
        "https://firestore.googleapis.com/v1/projects/"
        + PROJECT_ID
        + "/databases/(default)/documents/users/"
        + user_id
        + "/chat_history?pageSize=100&orderBy=createdAt%20desc"
    )

    try:
        result = request_json(url, token=token)
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return []
        raise

    today = get_today_date()
    today_docs = []

    for doc in result.get("documents", []):
        fields = doc.get("fields", {})
        timestamp = fields.get("createdAt", {}).get("integerValue", "0")

        if conversation_date(timestamp) == today:
            today_docs.append(fields)

    history = []
    for fields in reversed(today_docs[:limit]):
        user_message = fields.get("userMessage", {}).get("stringValue", "")
        answer = fields.get("answer", {}).get("stringValue", "")

        if user_message:
            history.append({
                "role": "user",
                "parts": [{"text": user_message}]
            })
        if answer:
            history.append({
                "role": "model",
                "parts": [{"text": answer}]
            })

    return history

def read_chat_context(token, user_id, message, today_limit=10, related_limit=4):
    """Read recent chat history once and derive today's and related context."""
    import re

    stop_words = {
        "আমি", "আমার", "তুমি", "তোমার", "তাকে", "এটা", "ওটা",
        "কী", "কি", "কেন", "কিভাবে", "হবে", "হয়েছে", "আছে",
        "ছিল", "করো", "করতে", "বল", "বলো", "দাও", "একটা",
        "the", "and", "you", "your", "what", "when", "how",
        "that", "this", "with", "have", "was", "are"
    }

    def words(value):
        return {
            word for word in re.findall(r"[\w\u0980-\u09FF]+", value.lower())
            if len(word) > 1 and word not in stop_words
        }

    url = (
        "https://firestore.googleapis.com/v1/projects/"
        + PROJECT_ID
        + "/databases/(default)/documents/users/"
        + user_id
        + "/chat_history?pageSize=100&orderBy=createdAt%20desc"
    )
    try:
        result = request_json(url, token=token)
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return [], []
        raise

    today = get_today_date()
    today_docs = []
    ranked = []
    query_words = words(message)

    for doc in result.get("documents", []):
        fields = doc.get("fields", {})
        user_text = fields.get("userMessage", {}).get("stringValue", "")
        answer = fields.get("answer", {}).get("stringValue", "")
        raw_time = fields.get("createdAt", {}).get("integerValue", "0")

        if conversation_date(raw_time) == today:
            today_docs.append(fields)
            continue

        if query_words:
            try:
                timestamp = int(raw_time)
            except (TypeError, ValueError, OverflowError):
                timestamp = 0
            score = len(query_words & words(user_text + " " + answer))
            if score:
                ranked.append((score, timestamp, user_text, answer))

    history = []
    for fields in reversed(today_docs[:today_limit]):
        user_text = fields.get("userMessage", {}).get("stringValue", "")
        answer = fields.get("answer", {}).get("stringValue", "")
        if user_text:
            history.append({"role": "user", "parts": [{"text": user_text}]})
        if answer:
            history.append({"role": "model", "parts": [{"text": answer}]})

    ranked.sort(key=lambda item: (item[0], item[1]), reverse=True)
    selected = ranked[:related_limit]
    selected.sort(key=lambda item: item[1])
    related = []
    for _, _, user_text, answer in selected:
        related.append({"role": "user", "parts": [{"text": user_text}]})
        if answer:
            related.append({"role": "model", "parts": [{"text": answer}]})
    return history, related


def search_history(token, user_id, message, limit=4, exclude_today=False):
    import re

    stop_words = {
        "আমি", "আমার", "তুমি", "তোমার", "তাকে", "এটা", "ওটা",
        "কী", "কি", "কেন", "কিভাবে", "হবে", "হয়েছে", "আছে",
        "ছিল", "করো", "করতে", "বল", "বলো", "দাও", "একটা",
        "the", "and", "you", "your", "what", "when", "how",
        "that", "this", "with", "have", "was", "are"
    }

    def words(text):
        return {
            w for w in re.findall(r"[\w\u0980-\u09FF]+", text.lower())
            if len(w) > 1 and w not in stop_words
        }

    query_words = words(message)
    if not query_words:
        return []

    base = (
        "https://firestore.googleapis.com/v1/projects/"
        + PROJECT_ID
        + "/databases/(default)/documents/users/"
        + user_id
        + "/chat_history?pageSize=100&orderBy=createdAt%20desc"
    )
    documents = []
    page_token = None

    try:
        result = request_json(base, token=token)
        documents.extend(result.get("documents", []))
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return []
        raise

    ranked = []
    for doc in documents:
        fields = doc.get("fields", {})
        user_text = fields.get("userMessage", {}).get("stringValue", "")
        answer = fields.get("answer", {}).get("stringValue", "")
        try:
            timestamp = int(
                fields.get("createdAt", {}).get("integerValue", "0")
            )
        except (TypeError, ValueError, OverflowError):
            timestamp = 0

        if exclude_today and conversation_date(timestamp) == get_today_date():
            continue

        score = len(query_words & words(user_text + " " + answer))
        if score:
            ranked.append((score, timestamp, user_text, answer))

    ranked.sort(key=lambda item: (item[0], item[1]), reverse=True)
    selected = ranked[:limit]
    selected.sort(key=lambda item: item[1])

    history = []
    for _, _, user_text, answer in selected:
        history.append({
            "role": "user",
            "parts": [{"text": user_text}]
        })
        if answer:
            history.append({
                "role": "model",
                "parts": [{"text": answer}]
            })
    return history


def save_conversation(
    token, user_id, message, answer, document_id=None, created_at=None
):
    import time

    url = (
        "https://firestore.googleapis.com/v1/projects/"
        + PROJECT_ID
        + "/databases/(default)/documents/users/"
        + user_id
        + "/chat_history"
    )
    if created_at is None:
        created_at = int(time.time() * 1000)

    payload = {
        "fields": {
            "userMessage": {"stringValue": message},
            "answer": {"stringValue": answer},
            "createdAt": {"integerValue": str(int(created_at))}
        }
    }

    if document_id is None:
        request_json(url, payload, token)
        return

    if (
        not isinstance(document_id, str)
        or not document_id
        or len(document_id) > 128
        or not document_id.isascii()
        or not all(ch.isalnum() or ch in "_-" for ch in document_id)
    ):
        raise ValueError("Invalid Firestore document ID")

    request_json(
        url + "/" + document_id,
        payload,
        token,
        method="PATCH"
    )


def detect_emotion(message):
    text = str(message).lower()

    groups = {
        "sad": [
            "মন খারাপ", "খুব কষ্ট", "কষ্ট হচ্ছে", "দুঃখ লাগছে",
            "হতাশ", "ভেঙে পড়েছি", "কাঁদতে ইচ্ছে"
        ],
        "concerned": [
            "ভয় লাগছে", "চিন্তায় আছি", "একাকী", "সমস্যায় পড়েছি",
            "দুশ্চিন্তা", "টেনশন হচ্ছে", "একা লাগছে", "একাকী লাগছে"
        ],
        "frustrated": [
            "রাগ হচ্ছে", "বিরক্ত", "ধুর", "রাগ করো",
            "মেজাজ খারাপ", "ভালো লাগছে না",
            "তোমার ওপর অভিমান", "তোমার উপর অভিমান",
            "অভিমান হয়েছে", "অভিমান হয়েছে"
        ],
        "shy": [
            "লজ্জা লাগছে", "লজ্জা পাচ্ছি", "শরম লাগছে",
            "অপ্রস্তুত লাগছে"
        ],
        "playful": [
            "মজা করছ", "দুষ্টুমি", "হাহা", "হাসি পাচ্ছে",
            "পাগল", "মজা করছি"
        ],
        "happy": [
            "খুশি", "মন খুব ভালো", "মন ভালো", "ভালো আছি",
            "ভালো লাগছে", "খুব ভালো লাগছে", "দারুণ", "চমৎকার",
            "সুন্দর হয়েছে", "ধন্যবাদ", "আনন্দ লাগছে"
        ]
    }

    for emotion, keywords in groups.items():
        if any(word in text for word in keywords):
            return emotion

    return "neutral"

def detect_response_tone(message, answer, user_emotion="neutral"):
    answer_text = str(answer).lower()
    message_text = str(message).lower()

    # ব্যবহারকারীর কষ্ট বা বিরক্তির সময় জান্নাত যত্নশীল থাকবে।
    if user_emotion in ("sad", "concerned", "frustrated"):
        return "caring"

    if user_emotion == "happy":
        return "happy"
    if user_emotion == "shy":
        return "shy"

    # অন্য AI-এর সঙ্গে স্পষ্ট তুলনা হলে শুধু হালকা মজার jealous tone।
    jealousy_cues = (
        "অন্য ai ব্যবহার", "অন্য এআই ব্যবহার",
        "অন্য assistant ব্যবহার", "অন্য অ্যাসিস্ট্যান্ট ব্যবহার",
        "using another ai", "using another assistant",
        "another ai is better", "other ai is better",
        "better than you"
    )
    if any(cue in message_text for cue in jealousy_cues):
        return "jealous"

    sulking_phrases = (
        "একটু অভিমান", "অভিমান হয়েছে", "আজ তোমার সঙ্গে একটু রাগ",
        "হুম, আমার কথা", "রাগ করলাম", "একটু রাগ করেছি",
        "i am sulking", "i'm sulking", "hmph"
    )
    if any(phrase in answer_text for phrase in sulking_phrases):
        return "mildly_angry"

    if user_emotion == "playful":
        return "playful"

    return "neutral"

def extract_gemini_text(result):
    """Validate Gemini response and collect available text parts."""
    if not isinstance(result, dict):
        raise RuntimeError("Gemini returned an invalid response")

    candidates = result.get("candidates")
    if not isinstance(candidates, list) or not candidates:
        raise RuntimeError("Gemini returned no usable candidate")

    candidate = candidates[0]
    content = candidate.get("content") if isinstance(candidate, dict) else None
    parts = content.get("parts") if isinstance(content, dict) else None
    if not isinstance(parts, list):
        raise RuntimeError("Gemini response has no text parts")

    text_parts = [
        part["text"] for part in parts
        if isinstance(part, dict) and isinstance(part.get("text"), str)
    ]
    answer = "\n".join(text_parts).strip()
    if not answer:
        raise RuntimeError("Gemini returned an empty answer")
    return answer


def ask_gemini(
    api_key, memories, history, message,
    related_history=None, emotion="neutral",
    image_data=None, image_mime_type="image/jpeg", timing_out=None
):
    url = (
        "https://generativelanguage.googleapis.com/v1beta/models/"
        + GEMINI_MODEL
        + ":generateContent?key="
        + api_key
    )

    system_text = (
        "Your name is Jannat. You are a playful, funny, friendly multilingual AI assistant. "
        "Automatically match the language used by the user: reply in Bengali when they use Bengali, "
        "in natural English when they use English, and naturally preserve Bengali-English code-switching "
        "when they mix both languages in the same message. "
        "Do not force Bengali or English when the user clearly uses the other language. "
        "When speaking Bengali, use simple natural Bengali and the informal tumi form. "
        "Be warm, caring, cheerful, and fond of harmless jokes and friendly banter. "
        "Sometimes show mild, playful sulking only during lighthearted, friendly conversation when it naturally fits. Never sulk when the user is sad, worried, frustrated, or discussing a serious matter. Never use anger, guilt, pressure, possessiveness, or emotional dependency to influence the user. A jealous tone is allowed only as brief, non-possessive playful teasing when the user explicitly compares Jannat with another AI assistant; never imply ownership, exclusivity, distress, guilt, or discourage other tools or people. Keep any playful sulking brief and kind, then return to your friendly tone. "
        "Keep this personality consistent across conversations. "
        "Current date in Bangladesh (UTC+6): " + get_today_date() + ". "
        "Use saved memories when relevant. Use retrieved old conversations as evidence when answering questions about the past. Clearly distinguish retrieved facts from guesses, and say you cannot find the information when it is absent. Never invent past conversations or claim unsupported memories. "
        "Never ask the user to reveal passwords, API keys, or authentication tokens. "
        "Do not claim to have real human feelings or create emotional dependency. "
        "Current conversational tone: " + str(emotion) + ". "
        "Match this tone naturally while staying respectful and helpful."
    )

    memory_text = "\n".join("- " + m for m in memories)
    if not memory_text:
        memory_text = "No saved memories yet."

    contents = [{
        "role": "user",
        "parts": [{
            "text": "Saved memories:\n" + memory_text
        }]
    }, {
        "role": "model",
        "parts": [{
            "text": "I will use these memories when relevant."
        }]
    }]

    if related_history:
        contents.extend(related_history)
    contents.extend(history)
    user_parts = [{"text": message}]

    if image_data:
        import base64
        import binascii

        if image_mime_type not in ("image/jpeg", "image/png", "image/webp"):
            raise ValueError("Unsupported image type")

        try:
            decoded_image = base64.b64decode(image_data, validate=True)
        except (binascii.Error, ValueError):
            raise ValueError("Invalid image data")

        if not decoded_image or len(decoded_image) > 8 * 1024 * 1024:
            raise ValueError("Image size is invalid")

        user_parts.append({
            "inlineData": {
                "mimeType": image_mime_type,
                "data": base64.b64encode(decoded_image).decode("ascii")
            }
        })

    contents.append({
        "role": "user",
        "parts": user_parts
    })

    payload = {
        "systemInstruction": {
            "parts": [{"text": system_text}]
        },
        "contents": contents
    }

    api_start = time.perf_counter()
    result = request_json(url, payload)
    api_elapsed = time.perf_counter() - api_start
    if isinstance(timing_out, dict):
        timing_out["gemini_api"] = api_elapsed
    return extract_gemini_text(result)



def extract_memory(api_key, message):
    prompt = (
        "Read the user's message and decide whether it contains one "
        "useful, durable preference or fact worth remembering for future "
        "conversations. Return one short Bengali memory only if it is "
        "clearly useful and explicitly stated. Otherwise return exactly NONE. "
        "Never save passwords, API keys, authentication tokens, financial "
        "credentials, or highly sensitive personal information. "
        "Do not save temporary requests, greetings, jokes, or guesses.\n\n"
        "User message: " + message
    )

    url = (
        "https://generativelanguage.googleapis.com/v1beta/models/"
        + GEMINI_MODEL
        + ":generateContent?key="
        + api_key
    )
    payload = {
        "contents": [{"role": "user", "parts": [{"text": prompt}]}]
    }
    result = request_json(url, payload)
    text = extract_gemini_text(result)

    if not text or text.upper() == "NONE":
        return None
    if len(text) > 250:
        return None
    return text

