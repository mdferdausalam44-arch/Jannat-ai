import os
import base64
import time
import tempfile
import threading
from concurrent.futures import ThreadPoolExecutor
import json
import urllib.parse
import urllib.request
import urllib.error
from flask import Flask, request, jsonify, render_template_string, send_from_directory, Response
import bot_memory as brain
import save_queue as pending_saves

app = Flask(__name__, static_folder=None)
SESSION_PATH = ""
WEB_ROOT = os.path.expanduser("~/Jannat-ai-github")
GEMINI_KEY = os.getenv("GEMINI_API_KEY", "")

_queue_worker_lock = threading.Lock()
_queue_state_lock = threading.Lock()
_firebase_session_lock = threading.Lock()
_queue_worker_running = False


def configure_storage(data_dir):
    global WEB_ROOT, SESSION_PATH, GEMINI_KEY
    WEB_ROOT = os.path.join(data_dir, "www")
    SESSION_PATH = os.path.join(data_dir, "jannat_firebase_session.json")
    pending_saves.configure(data_dir)
    config_path = os.path.join(data_dir, "gemini_config.json")
    try:
        with open(config_path, "r", encoding="utf-8") as f:
            GEMINI_KEY = json.load(f).get("gemini_api_key", "")
    except (OSError, ValueError):
        GEMINI_KEY = os.getenv("GEMINI_API_KEY", "")



def _find_pending_queue_item(entry_id, user_id, kind):
    for item in pending_saves.get_pending(500, user_id=user_id):
        if (
            item["id"] == entry_id
            and item["user_id"] == user_id
            and item["kind"] == kind
        ):
            return item
    return None


def start_queue_worker():
    global _queue_worker_running

    with _queue_state_lock:
        if _queue_worker_running:
            return False

        _queue_worker_running = True
        worker = threading.Thread(
            target=_run_queue_worker,
            name="JannatSaveQueue",
            daemon=True
        )

        try:
            worker.start()
        except Exception:
            _queue_worker_running = False
            raise

    return True


def _run_queue_worker():
    global _queue_worker_running

    failed = False
    active_user_id = None
    current_item_id = None

    try:
        token, active_user_id = get_firebase_session()
        items = pending_saves.get_pending(500, user_id=active_user_id)

        for item in items:
            if item["user_id"] != active_user_id:
                continue

            current_item_id = item["id"]
            kind = item["kind"]
            payload = item["payload"]

            if kind == "chat_history":
                with _queue_worker_lock:
                    current = _find_pending_queue_item(
                        current_item_id, active_user_id, "chat_history"
                    )
                    if current is None:
                        continue

                    data = current["payload"]
                    brain.save_conversation(
                        token,
                        active_user_id,
                        data["message"],
                        data["answer"],
                        document_id=current_item_id,
                        created_at=data.get("created_at")
                    )
                    pending_saves.mark_done(current_item_id)

            elif kind == "memory":
                if payload.get("intent") is True:
                    if not is_memory_saving_enabled():
                        with _queue_worker_lock:
                            current = _find_pending_queue_item(
                                current_item_id, active_user_id, "memory"
                            )
                            if current is not None:
                                pending_saves.mark_done(current_item_id)
                        continue

                    memory = brain.extract_memory(
                        GEMINI_KEY, payload.get("message", "")
                    )

                    if not isinstance(memory, str) or not memory.strip():
                        with _queue_worker_lock:
                            current = _find_pending_queue_item(
                                current_item_id, active_user_id, "memory"
                            )
                            if current is not None:
                                pending_saves.mark_done(current_item_id)
                        continue

                    memory = memory.strip()

                    with _queue_worker_lock:
                        current = _find_pending_queue_item(
                            current_item_id, active_user_id, "memory"
                        )
                        if current is None:
                            continue

                        existing_memories = brain.read_memories(
                            token, active_user_id
                        )

                        if memory in existing_memories:
                            pending_saves.mark_done(current_item_id)
                            continue

                        pending_saves.update_payload(
                            current_item_id, {"memory": memory}
                        )

                        brain.save_memory(
                            token,
                            active_user_id,
                            memory,
                            document_id=current_item_id
                        )
                        pending_saves.mark_done(current_item_id)

                else:
                    memory = payload.get("memory")
                    if not isinstance(memory, str) or not memory.strip():
                        raise ValueError("Invalid queued memory payload")

                    with _queue_worker_lock:
                        current = _find_pending_queue_item(
                            current_item_id, active_user_id, "memory"
                        )
                        if current is None:
                            continue

                        brain.save_memory(
                            token,
                            active_user_id,
                            memory,
                            document_id=current_item_id
                        )
                        pending_saves.mark_done(current_item_id)

        print("SAVE_QUEUE_PASS_COMPLETE", flush=True)

    except Exception as queue_error:
        failed = True

        if current_item_id:
            try:
                pending_saves.record_attempt(
                    current_item_id, type(queue_error).__name__
                )
            except Exception:
                pass

        print(
            "SAVE_QUEUE_WORKER_ERROR:",
            type(queue_error).__name__,
            flush=True
        )

    finally:
        with _queue_state_lock:
            _queue_worker_running = False

        if not failed and active_user_id:
            try:
                remaining = pending_saves.get_pending(500, user_id=active_user_id)
                if any(
                    item["user_id"] == active_user_id
                    for item in remaining
                ):
                    start_queue_worker()
            except Exception as queue_error:
                print(
                    "SAVE_QUEUE_RESTART_CHECK_ERROR:",
                    type(queue_error).__name__,
                    flush=True
                )


def memory_settings_path():
    return os.path.join(
        os.path.dirname(SESSION_PATH),
        "jannat_memory_settings.json"
    )


def is_memory_saving_enabled():
    try:
        with open(memory_settings_path(), "r", encoding="utf-8") as f:
            settings = json.load(f)
        return settings.get("memory_saving_enabled") is not False
    except (OSError, ValueError, TypeError):
        return True


def save_memory_saving_setting(enabled):
    path = memory_settings_path()
    os.makedirs(os.path.dirname(path), exist_ok=True)
    temp_path = path + ".tmp"

    with open(temp_path, "w", encoding="utf-8") as f:
        json.dump({"memory_saving_enabled": bool(enabled)}, f)

    os.chmod(temp_path, 0o600)
    os.replace(temp_path, path)
    os.chmod(path, 0o600)


PAGE = r"""
<!DOCTYPE html>
<html lang="bn">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Jannat AI</title>
<style>
*{box-sizing:border-box}
body{margin:0;background:#10131c;color:#f7f4ff;font-family:Arial,sans-serif}
header{padding:18px;text-align:center;background:#191d2a;border-bottom:1px solid #303548}
header h2{margin:0;color:#e7c7ff}
header p{margin:7px 0 0;color:#b8b6c9;font-size:13px}
#chat{max-width:700px;margin:auto;padding:18px 14px 180px}
.msg{padding:12px 15px;margin:12px 0;border-radius:17px;max-width:88%;white-space:pre-wrap;overflow-wrap:anywhere;line-height:1.6}
.me{background:#37365b;margin-left:auto}
.jannat{background:#252a3b;margin-right:auto}
#status{text-align:center;color:#c8b1e8;font-size:13px;margin:12px}
footer{position:fixed;bottom:0;left:0;right:0;background:#191d2a;padding:14px;border-top:1px solid #303548}
#controls{max-width:700px;margin:auto;display:flex;gap:9px;align-items:center}
button{border:0;border-radius:16px;padding:13px 17px;font-size:16px;cursor:pointer}
#mic{background:#b985e8;color:#20132b;font-size:24px;min-width:58px}
#send{background:#6f65b7;color:white}
#text{flex:1;min-width:0;padding:13px;border-radius:14px;border:1px solid #45475e;background:#10131c;color:white;font-size:16px}
.small{text-align:center;color:#aaaabd;font-size:12px;margin-top:10px}
</style>
</head>
<body>
<header>
<h2>🌸 Jannat AI</h2>
<p>তোমার সঙ্গে বাংলায় কথা বলার ছোট্ট সঙ্গী</p>
</header>
<div id="chat">
<div class="msg jannat">আসসালামু আলাইকুম! ❤️ আমি জান্নাত। আমার সঙ্গে কথা বলো।</div>
</div>
<div id="status">তুমি চাইলে লিখতে পারো অথবা 🎙️ বোতামে চাপ দিতে পারো।</div>
<footer>
<div id="controls">
<button id="mic" title="কথা বলো">🎙️</button>
<input id="text" placeholder="এখানে লিখো..." autocomplete="off">
<button id="send">পাঠাও</button>
</div>
<div class="small">ভয়েসের সুবিধা ফোনের ব্রাউজারের সমর্থনের ওপর নির্ভর করে।</div>
</footer>
<script>
const chat=document.getElementById('chat');
const input=document.getElementById('text');
const statusBox=document.getElementById('status');
const mic=document.getElementById('mic');
let busy=false;

function bubble(text,who){
  const el=document.createElement('div');
  el.className='msg '+who;
  el.textContent=text;
  chat.appendChild(el);
  window.scrollTo(0,document.body.scrollHeight);
  return el;
}
function speak(text){
  if(!('speechSynthesis' in window)) return;
  speechSynthesis.cancel();
  const u=new SpeechSynthesisUtterance(text);
  u.lang='bn-BD';
  u.rate=0.9;
  u.pitch=1.08;
  const voices=speechSynthesis.getVoices();
  const voice=voices.find(v=>/^bn(-|_)/i.test(v.lang));
  if(voice) u.voice=voice;
  speechSynthesis.speak(u);
}
async function sendMessage(text){
  text=(text||'').trim();
  if(!text||busy) return;
  busy=true;
  input.value='';
  bubble(text,'me');
  const waiting=bubble('একটু অপেক্ষা করো, উত্তর তৈরি করছি…','jannat');
  statusBox.textContent='জান্নাত ভাবছে…';
  try{
    const res=await fetch('/api/chat',{
      method:'POST',
      headers:{'Content-Type':'application/json'},
      body:JSON.stringify({message:text})
    });
    const data=await res.json();
    waiting.textContent=data.answer||data.error||'উত্তর পাওয়া যায়নি।';
    statusBox.textContent='জান্নাত উত্তর দিয়েছে ❤️';
    chat.scrollTop=chat.scrollHeight;
    requestAnimationFrame(()=>{
      if(data.answer){
        try { speak(data.answer); }
        catch(e){ console.log('Voice error:',e); }
      }
    });
  }catch(e){
    waiting.textContent='সংযোগে সমস্যা হয়েছে। Termux-এ Jannat চালু আছে কি না দেখো।';
    statusBox.textContent='সংযোগে সমস্যা';
  }finally{busy=false;}
}
document.getElementById('send').onclick=()=>sendMessage(input.value);
input.addEventListener('keydown',e=>{if(e.key==='Enter')sendMessage(input.value)});

const SpeechRecognition=window.SpeechRecognition||window.webkitSpeechRecognition;
if(SpeechRecognition){
  const recognition=new SpeechRecognition();
  recognition.lang='bn-BD';
  recognition.interimResults=false;
  recognition.maxAlternatives=1;
  recognition.onstart=()=>{mic.textContent='⏹️';statusBox.textContent='শুনছি… এখন কথা বলো';};
  recognition.onresult=e=>{
    const text=e.results[0][0].transcript;
    input.value=text;
    sendMessage(text);
  };
  recognition.onerror=e=>{
    statusBox.textContent='কথা শোনা যায়নি: '+e.error+'. চাইলে লিখে পাঠাও।';
  };
  recognition.onend=()=>{mic.textContent='🎙️';};
  mic.onclick=()=>{
    try{recognition.start();}
    catch(e){statusBox.textContent='একটু অপেক্ষা করে আবার মাইক্রোফোন চাপ দাও।';}
  };
}else{
  mic.onclick=()=>{
    statusBox.textContent='এই ব্রাউজারে ভয়েস ইনপুট নেই। Chrome-এ চেষ্টা করো অথবা লিখে পাঠাও।';
  };
}
if('speechSynthesis' in window) speechSynthesis.getVoices();
</script>
</body>
</html>
"""

def _write_json_atomic(path, data):
    directory = os.path.dirname(path) or "."
    fd, temp_path = tempfile.mkstemp(
        prefix=".jannat-session-", suffix=".tmp", dir=directory
    )
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f)
            f.flush()
            os.fsync(f.fileno())
        os.chmod(temp_path, 0o600)
        os.replace(temp_path, path)
    finally:
        if os.path.exists(temp_path):
            os.unlink(temp_path)


def _get_firebase_session_unlocked():
    with open(SESSION_PATH, "r", encoding="utf-8") as f:
        saved = json.load(f)

    if not isinstance(saved, dict) or not all(
        isinstance(saved.get(key), str) and saved[key].strip()
        for key in ("api_key", "refresh_token", "localId")
    ):
        raise ValueError("Firebase session is incomplete")

    url = (
        "https://securetoken.googleapis.com/v1/token?key="
        + urllib.parse.quote(saved["api_key"], safe="")
    )
    data = urllib.parse.urlencode({
        "grant_type": "refresh_token",
        "refresh_token": saved["refresh_token"]
    }).encode()

    req = urllib.request.Request(
        url,
        data=data,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        method="POST"
    )
    with urllib.request.urlopen(req, timeout=30) as response:
        result = json.loads(response.read().decode("utf-8"))

    if not isinstance(result, dict):
        raise ValueError("Invalid Firebase refresh response")

    refreshed_user_id = result.get("user_id")
    id_token = result.get("id_token")
    refreshed_token = result.get("refresh_token")

    if not refreshed_user_id or refreshed_user_id != saved["localId"]:
        raise ValueError("Firebase UID mismatch during token refresh")
    if not isinstance(id_token, str) or not id_token.strip():
        raise ValueError("Firebase refresh returned no ID token")
    if not isinstance(refreshed_token, str) or not refreshed_token.strip():
        raise ValueError("Firebase refresh returned no refresh token")

    saved["refresh_token"] = refreshed_token
    _write_json_atomic(SESSION_PATH, saved)

    return id_token, saved["localId"]



def get_firebase_session():
    with _firebase_session_lock:
        return _get_firebase_session_unlocked()

@app.before_request
def restrict_local_host():
    if request.host != "127.0.0.1:5001":
        return jsonify(error="অননুমোদিত Host।"), 400


@app.route("/")
def home():
    return send_from_directory(WEB_ROOT, "index.html")


@app.route("/jannat-avatar.png")
def jannat_avatar():
    return send_from_directory(WEB_ROOT, "jannat-avatar.png")


@app.route("/static/<path:filename>")
def new_static_files(filename):
    return send_from_directory(os.path.join(WEB_ROOT, "static"), filename)



@app.route("/api/status", methods=["GET"])
def setup_status():
    firebase_configured = False

    try:
        with open(SESSION_PATH, "r", encoding="utf-8") as f:
            session = json.load(f)

        firebase_configured = all(
            isinstance(session.get(key), str) and session[key].strip()
            for key in ("api_key", "refresh_token", "localId")
        )
    except (OSError, ValueError, TypeError):
        firebase_configured = False

    return jsonify(
        gemini_configured=bool(GEMINI_KEY),
        firebase_configured=firebase_configured
    )


@app.route("/api/setup/gemini", methods=["POST"])
def setup_gemini():
    global GEMINI_KEY

    data = request.get_json(silent=True) or {}
    key = str(data.get("api_key", "")).strip()

    if len(key) < 10:
        return jsonify(error="সঠিক Gemini API Key দাও।"), 400

    config_path = os.path.join(
        os.path.dirname(SESSION_PATH), "gemini_config.json"
    )
    os.makedirs(os.path.dirname(config_path), exist_ok=True)

    _write_json_atomic(
        config_path,
        {"gemini_api_key": key}
    )
    GEMINI_KEY = key

    return jsonify(success=True)


@app.route("/api/setup/firebase", methods=["POST"])
def setup_firebase():
    data = request.get_json(silent=True) or {}

    api_key = str(data.get("api_key", "")).strip()
    email = str(data.get("email", "")).strip()
    password = data.get("password", "")

    if not api_key or not email or not isinstance(password, str) or not password:
        return jsonify(error="Firebase-এর সব তথ্য পূরণ করো।"), 400

    url = (
        "https://identitytoolkit.googleapis.com/v1/"
        "accounts:signInWithPassword?key="
        + urllib.parse.quote(api_key, safe="")
    )

    payload = json.dumps({
        "email": email,
        "password": password,
        "returnSecureToken": True
    }).encode("utf-8")

    req = urllib.request.Request(
        url,
        data=payload,
        headers={"Content-Type": "application/json"},
        method="POST"
    )

    try:
        with urllib.request.urlopen(req, timeout=30) as response:
            result = json.loads(response.read().decode("utf-8"))

        if not isinstance(result, dict):
            raise ValueError("Invalid Firebase login response")

        id_token = result.get("idToken")
        refresh_token = result.get("refreshToken")
        local_id = result.get("localId")
        if not all(
            isinstance(value, str) and value.strip()
            for value in (id_token, refresh_token, local_id)
        ):
            raise ValueError("Firebase login response is incomplete")

        session = {
            "api_key": api_key,
            "refresh_token": refresh_token,
            "localId": local_id
        }

        os.makedirs(os.path.dirname(SESSION_PATH), exist_ok=True)
        with _firebase_session_lock:
            _write_json_atomic(SESSION_PATH, session)

        try:
            start_queue_worker()
        except Exception as queue_error:
            print(
                "LOGIN_QUEUE_WORKER_ERROR:",
                type(queue_error).__name__,
                flush=True
            )

        return jsonify(success=True)

    except urllib.error.HTTPError:
        return jsonify(
            error="Firebase Login ব্যর্থ হয়েছে। Email ও Password যাচাই করো।"
        ), 401
    except Exception:
        return jsonify(error="Firebase-এর সঙ্গে সংযোগ করা যায়নি।"), 502



@app.route("/api/memories", methods=["GET"])
def get_saved_memories():
    try:
        if not SESSION_PATH or not os.path.isfile(SESSION_PATH):
            return jsonify(error="আগে Firebase Login করো।"), 401

        token, user_id = get_firebase_session()
        memories = brain.list_memory_documents(token, user_id)
        return jsonify(memories=memories)

    except Exception as error:
        print("MEMORY_LIST_ERROR:", type(error).__name__, flush=True)
        return jsonify(error="Saved Memory লোড করা যায়নি।"), 502


@app.route("/api/memories/<document_id>", methods=["DELETE"])
def delete_saved_memory(document_id):
    try:
        if not SESSION_PATH or not os.path.isfile(SESSION_PATH):
            return jsonify(error="আগে Firebase Login করো।"), 401

        token, user_id = get_firebase_session()

        with _queue_worker_lock:
            pending_saves.cancel_memory(user_id, document_id)
            deleted = brain.delete_memory_document(
                token, user_id, document_id
            )

        return jsonify(success=True, deleted=deleted)

    except ValueError:
        return jsonify(error="Memory ID সঠিক নয়।"), 400
    except Exception as error:
        print("MEMORY_DELETE_ERROR:", type(error).__name__, flush=True)
        return jsonify(error="Memory মুছে ফেলা যায়নি।"), 502


@app.route("/api/memories", methods=["DELETE"])
def delete_all_saved_memories():
    try:
        if not SESSION_PATH or not os.path.isfile(SESSION_PATH):
            return jsonify(error="আগে Firebase Login করো।"), 401

        token, user_id = get_firebase_session()

        with _queue_worker_lock:
            pending_saves.cancel_all_memories(user_id)
            memories = brain.list_memory_documents(token, user_id)

            deleted_count = 0
            for item in memories:
                if brain.delete_memory_document(
                    token, user_id, item["id"]
                ):
                    deleted_count += 1

        return jsonify(success=True, deleted_count=deleted_count)

    except Exception as error:
        print("MEMORY_DELETE_ALL_ERROR:", type(error).__name__, flush=True)
        return jsonify(error="সব Memory মুছে ফেলা যায়নি।"), 502


@app.route("/api/memory-settings", methods=["GET", "POST"])
def memory_settings():
    if request.method == "GET":
        return jsonify(
            memory_saving_enabled=is_memory_saving_enabled()
        )

    data = request.get_json(silent=True) or {}
    enabled = data.get("memory_saving_enabled")

    if not isinstance(enabled, bool):
        return jsonify(error="সঠিক Memory Saving সেটিং দাও।"), 400

    try:
        save_memory_saving_setting(enabled)
        return jsonify(
            success=True,
            memory_saving_enabled=enabled
        )
    except Exception as error:
        print("MEMORY_SETTINGS_ERROR:", type(error).__name__, flush=True)
        return jsonify(error="Memory Saving সেটিং সংরক্ষণ করা যায়নি।"), 500




@app.route("/api/tts", methods=["POST"])
def gemini_tts():
    if request.content_length and request.content_length > 20000:
        return jsonify(error="ভয়েসের অনুরোধটি অনেক বড়।"), 413

    payload = request.get_json(silent=True)
    if not isinstance(payload, dict):
        return jsonify(error="অনুরোধের তথ্য সঠিক নয়।"), 400
    text = payload.get("text")
    emotion = payload.get("emotion", "neutral")

    if not isinstance(text, str) or not text.strip():
        return jsonify(error="ভয়েসের জন্য কোনো লেখা পাওয়া যায়নি।"), 400

    text = text.strip()
    if len(text) > 3000:
        return jsonify(error="ভয়েসের লেখাটি অনেক বড়।"), 413

    allowed_emotions = {
        "neutral", "caring", "happy", "playful",
        "shy", "mildly_angry", "sad", "jealous"
    }
    if not isinstance(emotion, str) or emotion not in allowed_emotions:
        emotion = "neutral"

    if not SESSION_PATH or not os.path.isfile(SESSION_PATH):
        return jsonify(error="আগে Firebase Login করো।"), 401

    if not GEMINI_KEY:
        return jsonify(error="Gemini API Key সেটআপ করা নেই।"), 500

    voice_direction = (
        "Use clear, natural Bengali pronunciation when speaking Bengali, "
        "with accurate vowel and consonant sounds. Keep a calm, steady "
        "conversational pace, natural short pauses, and a soft, warm feminine "
        "tone. Avoid rushed, robotic, exaggerated, or overly breathy delivery. "
        "When the text is English, pronounce it naturally in English."
    )
    styles = {
        "neutral": "Speak gently and naturally, with an even and relaxed delivery.",
        "caring": "Use a warm, reassuring and gentle tone. Speak calmly and clearly.",
        "happy": "Use a cheerful, bright and naturally happy tone without exaggeration.",
        "playful": "Use a lively, friendly and lightly playful tone with natural intonation.",
        "shy": "Use a gentle, slightly bashful and soft tone. Keep it friendly and non-romantic.",
        "mildly_angry": "Use restrained, lightly humorous mock-annoyance. Never sound threatening or aggressive.",
        "sad": "Use a subdued, soft and empathetic tone. Keep the delivery calm and comforting.",
        "jealous": "Use brief, playful, teasing banter. Never sound possessive, controlling, distressed or guilt-inducing."
    }
    styles = {key: voice_direction + " " + value for key, value in styles.items()}

    try:
        get_firebase_session()

        request_body = {
            "model": "gemini-3.8-flash-tts",
            "input": [{
                "type": "user_input",
                "content": [{
                    "type": "text",
                    "text": text,
                    "annotations": [{
                        "type": "speech_metadata",
                        "style": styles[emotion]
                    }]
                }]
            }],
            "response_format": {"type": "audio"},
            "generation_config": {
                "speech_config": [{"voice": "Kore"}]
            }
        }

        req = urllib.request.Request(
            "https://generativelanguage.googleapis.com/v1beta/interactions",
            data=json.dumps(request_body).encode("utf-8"),
            headers={
                "Content-Type": "application/json",
                "x-goog-api-key": GEMINI_KEY
            },
            method="POST"
        )

        with urllib.request.urlopen(req, timeout=60) as response:
            result = json.loads(response.read().decode("utf-8"))

        audio_data = None
        steps = result.get("steps", []) if isinstance(result, dict) else []

        if isinstance(steps, list):
            for step in steps:
                if not isinstance(step, dict):
                    continue
                if step.get("type") != "model_output":
                    continue

                contents = step.get("content", [])
                if not isinstance(contents, list):
                    continue

                for item in contents:
                    if (
                        isinstance(item, dict)
                        and item.get("type") == "audio"
                        and isinstance(item.get("data"), str)
                    ):
                        audio_data = item["data"]
                        break

                if audio_data:
                    break

        if not audio_data:
            raise ValueError("Gemini returned no audio")

        audio_bytes = base64.b64decode(audio_data, validate=True)

        if len(audio_bytes) < 44 or audio_bytes[:4] != b"RIFF":
            raise ValueError("Invalid WAV audio")

        return Response(
            audio_bytes,
            mimetype="audio/wav",
            headers={"Cache-Control": "no-store"}
        )

    except urllib.error.HTTPError as error:
        print("JANNAT_TTS_API_ERROR:", error.code, flush=True)
        return jsonify(error="Gemini ভয়েস তৈরি করতে পারেনি।"), 502

    except Exception as error:
        print("JANNAT_TTS_ERROR:", type(error).__name__, flush=True)
        return jsonify(error="Gemini ভয়েসে সমস্যা হয়েছে।"), 502


@app.route("/api/chat", methods=["POST"])
def chat():
    if request.content_length and request.content_length > 12 * 1024 * 1024:
        return jsonify(error="ছবিটি অনেক বড়। ছোট ছবি দিয়ে আবার চেষ্টা করো।"), 413

    payload = request.get_json(silent=True) or {}
    message = str(payload.get("message", "")).strip()
    image_data = payload.get("image_data")
    image_mime_type = payload.get("image_mime_type", "image/jpeg")

    if image_data is not None and not isinstance(image_data, str):
        return jsonify(error="ছবির তথ্য সঠিক নয়।"), 400

    if image_data and len(image_data) > 11 * 1024 * 1024:
        return jsonify(error="ছবিটি অনেক বড়। ছোট ছবি দিয়ে আবার চেষ্টা করো।"), 413

    if image_data:
        if not isinstance(image_mime_type, str):
            return jsonify(error="ছবির ধরন সঠিক নয়।"), 400
        image_mime_type = image_mime_type.strip().lower()
        if image_mime_type not in ("image/jpeg", "image/png", "image/webp"):
            return jsonify(error="শুধু JPEG, PNG অথবা WebP ছবি ব্যবহার করো।"), 400
    else:
        image_mime_type = "image/jpeg"

    if not message:
        return jsonify(error="আগে কিছু বলো বা লেখো।"), 400

    if not SESSION_PATH or not os.path.isfile(SESSION_PATH):
        return jsonify(error="আগে Firebase Login সম্পন্ন করো।"), 401

    if not GEMINI_KEY:
        return jsonify(error="Gemini API Key সেটআপ করা নেই।"), 500

    try:
        t0 = time.perf_counter()
        token, user_id = get_firebase_session()
        t1 = time.perf_counter()
        with ThreadPoolExecutor(max_workers=2) as executor:
            memory_future = executor.submit(brain.read_memories, token, user_id)
            context_future = executor.submit(
                brain.read_chat_context, token, user_id, message
            )

            try:
                memories = memory_future.result()
            except Exception as memory_error:
                memories = []
                print(
                    "MEMORY_READ_WARNING:",
                    type(memory_error).__name__,
                    flush=True
                )

            try:
                history, related = context_future.result()
            except Exception as context_error:
                history, related = [], []
                print(
                    "HISTORY_READ_WARNING:",
                    type(context_error).__name__,
                    flush=True
                )

        t2 = time.perf_counter()
        emotion_start = time.perf_counter()
        emotion = brain.detect_emotion(message)
        emotion_end = time.perf_counter()

        gemini_timing = {}
        answer = brain.ask_gemini(
            GEMINI_KEY,
            memories,
            history,
            message,
            related,
            emotion,
            image_data=image_data,
            image_mime_type=image_mime_type,
            timing_out=gemini_timing
        )
        t5 = time.perf_counter()

        try:
            queue_timestamp = int(time.time() * 1000)

            queue_items = [
                {
                    "kind": "chat_history",
                    "user_id": user_id,
                    "created_at": queue_timestamp,
                    "payload": {
                        "message": message,
                        "answer": answer,
                        "created_at": queue_timestamp
                    }
                }
            ]

            memory_triggers = (
                "মনে রাখ", "মনে রেখো", "মনে রাখবে",
                "আমার নাম", "আমার পছন্দ", "আমার লক্ষ্য",
                "আমি থাকি", "আমি চাই তুমি", "ভবিষ্যতে"
            )

            if (
                is_memory_saving_enabled()
                and any(trigger in message for trigger in memory_triggers)
            ):
                queue_items.append({
                    "kind": "memory",
                    "user_id": user_id,
                    "created_at": queue_timestamp,
                    "payload": {
                        "intent": True,
                        "message": message
                    }
                })

            pending_saves.enqueue_many(queue_items)
            start_queue_worker()

            print(
                "CHAT_QUEUE_ATOMICALLY_ENQUEUED:",
                len(queue_items),
                flush=True
            )

        except Exception as queue_error:
            print(
                "CHAT_QUEUE_ENQUEUE_ERROR:",
                type(queue_error).__name__,
                flush=True
            )

        tone_start = time.perf_counter()
        assistant_tone = brain.detect_response_tone(message, answer, emotion)
        t6 = time.perf_counter()

        print(
            "TIMING session={:.2f}s context_reads={:.2f}s "
            "emotion={:.2f}s gemini_api={:.2f}s tone={:.2f}s "
            "response_total={:.2f}s".format(
                t1-t0, t2-t1, emotion_end-emotion_start,
                gemini_timing.get("gemini_api", t5-emotion_end),
                t6-tone_start, t6-t0
            ),
            flush=True
        )
        return jsonify(
            answer=answer,
            emotion=emotion,
            assistant_tone=assistant_tone,
            timings={
                "session": round(t1 - t0, 2),
                "context": round(t2 - t1, 2),
                "emotion": round(emotion_end - emotion_start, 2),
                "gemini": round(gemini_timing.get("gemini_api", t5-emotion_end), 2),
                "tone": round(t6 - tone_start, 2),
                "total": round(t6 - t0, 2)
            }
        )

    except urllib.error.HTTPError as e:
        service = getattr(e, "jannat_api_service", "Unknown API")
        status = getattr(e, "jannat_api_status", "UNKNOWN")
        message = getattr(e, "jannat_api_message", "বিস্তারিত error পাওয়া যায়নি।")
        return jsonify(
            error="API ত্রুটি [{} | HTTP {} | {}]: {}".format(
                service, e.code, status, message
            )
        ), 500
    except Exception as e:
        print("JANNAT_CHAT_ERROR:", type(e).__name__, flush=True)
        return jsonify(error="দুঃখিত, Jannat-এর সার্ভারে সমস্যা হয়েছে। সেটআপ পরীক্ষা করে আবার চেষ্টা করো।"), 500
