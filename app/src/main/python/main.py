import threading
import time
import urllib.request
import jannat_web

_server_thread = None

def start(data_dir):
    global _server_thread

    jannat_web.configure_storage(data_dir)

    if _server_thread and _server_thread.is_alive():
        return "already_started"

    _server_thread = threading.Thread(
        target=lambda: jannat_web.app.run(
            host="127.0.0.1",
            port=5001,
            debug=False,
            use_reloader=False,
            threaded=True
        ),
        daemon=True
    )
    _server_thread.start()

    for _ in range(50):
        try:
            urllib.request.urlopen(
                "http://127.0.0.1:5001/",
                timeout=1
            ).close()
            return "ready"
        except Exception:
            time.sleep(0.2)

    raise RuntimeError("Jannat server did not start")
