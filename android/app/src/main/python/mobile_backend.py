"""Android-compatible OpenJarvis profile. No SDK wheels or native desktop deps."""
import json
import sqlite3
import ssl
from pathlib import Path
from urllib.parse import urlparse, quote
from urllib.request import Request
from urllib.error import HTTPError, URLError
import socket
from openjarvis.core.types import Message, Role
from openjarvis.memory.store import LocalFactStore

DEFAULTS = {
    "provider": "openai", "model": "gpt-4o-mini", "endpoint": "",
    "OPENAI_API_KEY": "", "ANTHROPIC_API_KEY": "", "GEMINI_API_KEY": "",
    "memory": "",
}


def events(lines):
    """Parse SSE data events, including multiline payloads and final EOF."""
    data = []
    for raw in lines:
        line = raw.decode("utf-8").rstrip("\r\n")
        if not line:
            if data:
                yield "\n".join(data)
                data = []
        elif line.startswith("data:"):
            data.append(line[5:].lstrip(" "))
    if data:
        yield "\n".join(data)


def request_spec(config, messages):
    provider = config["provider"]
    if provider not in ("openai", "anthropic", "gemini", "custom"):
        raise ValueError("Unsupported provider")
    endpoint = config.get("endpoint", "").strip().rstrip("/")
    defaults = {"openai": "https://api.openai.com/v1", "anthropic": "https://api.anthropic.com/v1",
                "gemini": "https://generativelanguage.googleapis.com/v1beta"}
    base = endpoint or defaults.get(provider, "")
    parsed = urlparse(base)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment:
        raise ValueError("Endpoint must be an HTTPS API base URL without credentials, query or fragment")
    model = config["model"].strip()
    if not model:
        raise ValueError("Set a model ID in Settings")
    headers = {"Content-Type": "application/json", "Accept": "text/event-stream"}
    if provider == "anthropic":
        key = config.get("ANTHROPIC_API_KEY", "")
        headers.update({"x-api-key": key, "anthropic-version": "2023-06-01"})
        system = "\n".join(m["content"] for m in messages if m["role"] == "system")
        body = {"model": model, "max_tokens": 2048, "stream": True, "system": system,
                "messages": [m for m in messages if m["role"] != "system"]}
        url = base + "/messages"
    elif provider == "gemini":
        key = config.get("GEMINI_API_KEY", "")
        headers["x-goog-api-key"] = key
        body = {"contents": [{"role": "model" if m["role"] == "assistant" else "user",
                              "parts": [{"text": m["content"]}]} for m in messages if m["role"] != "system"]}
        system = "\n".join(m["content"] for m in messages if m["role"] == "system")
        if system:
            body["systemInstruction"] = {"parts": [{"text": system}]}
        url = base + "/models/" + quote(model, safe="") + ":streamGenerateContent?alt=sse"
    else:
        key = config.get("OPENAI_API_KEY", "")
        if key:
            headers["Authorization"] = "Bearer " + key
        body = {"model": model, "messages": messages, "stream": True}
        url = base + "/chat/completions"
    if provider != "custom" and not key:
        raise ValueError("Set the provider API key in Settings")
    return url, headers, body


def delta(provider, payload):
    if "error" in payload:
        raise ValueError("Provider returned a streaming error; check model and quota")
    if provider == "anthropic":
        return payload.get("delta", {}).get("text", "")
    if provider == "gemini":
        return "".join(p.get("text", "") for c in payload.get("candidates", [])
                       for p in c.get("content", {}).get("parts", []))
    return "".join(c.get("delta", {}).get("content") or "" for c in payload.get("choices", []))


def context_window(messages, budget=24000):
    """Bound context by characters, preserving the newest messages."""
    selected = []
    size = 0
    for message in reversed(messages[-40:]):
        if size + len(message["content"]) > budget:
            break
        selected.append(message)
        size += len(message["content"])
    return list(reversed(selected))


def safe_error(error):
    """Never expose remote response bodies, URLs or API keys in the UI."""
    if isinstance(error, HTTPError):
        return {400: "Provider rejected the request. Check model ID and context length.",
                401: "API key rejected. Update the selected provider key in Settings.",
                403: "Access denied. Check key permissions and model availability.",
                404: "Model or API route not found. Check model ID and API base URL.",
                429: "Rate limit or quota reached. Check billing or try again later."}.get(
                    error.code, "Provider unavailable (HTTP %d). Try again later." % error.code)
    if isinstance(error, (TimeoutError, socket.timeout)):
        return "Connection timed out. Check your network and try again."
    if isinstance(error, (URLError, ssl.SSLError, OSError)):
        return "Could not connect securely. Check internet, endpoint and device date."
    if isinstance(error, ValueError):
        # Only app-authored errors may be shown, never JSON decode errors or remote text.
        allowed = ("Set ", "Endpoint must ", "Unsupported provider", "Provider returned ", "Message must ")
        if str(error).startswith(allowed):
            return str(error)
    return "Response interrupted. Partial text is saved; check connection and try again."


class Backend:
    def __init__(self, directory):
        root = Path(directory)
        root.mkdir(parents=True, exist_ok=True)
        self.path = root / "chat.sqlite3"
        self.facts = LocalFactStore(root / "memory.json")
        with self.db() as db:
            db.execute("CREATE TABLE IF NOT EXISTS messages (id INTEGER PRIMARY KEY, role TEXT, content TEXT)")
            columns = {row[1] for row in db.execute("PRAGMA table_info(messages)")}
            if "chat_id" not in columns:
                db.execute("ALTER TABLE messages ADD COLUMN chat_id INTEGER NOT NULL DEFAULT 1")
            db.execute("CREATE TABLE IF NOT EXISTS chats (id INTEGER PRIMARY KEY, title TEXT NOT NULL)")
            db.execute("INSERT OR IGNORE INTO chats VALUES (1, 'First conversation')")
            db.execute("CREATE TABLE IF NOT EXISTS state (key TEXT PRIMARY KEY, value INTEGER)")
            db.execute("CREATE INDEX IF NOT EXISTS messages_chat ON messages(chat_id, id)")
            row = db.execute("SELECT value FROM state WHERE key='active'").fetchone()
            self.active = row[0] if row else 1

    def db(self):
        return sqlite3.connect(self.path)

    def history(self):
        with self.db() as db:
            return [{"role": r, "content": c} for r, c in db.execute("SELECT role, content FROM messages WHERE chat_id=? ORDER BY id", (self.active,))]

    def conversations_json(self):
        with self.db() as db:
            return json.dumps({"active": self.active, "chats": [
                {"id": i, "title": title} for i, title in db.execute("SELECT id, title FROM chats ORDER BY id DESC")]})

    def select_chat(self, chat_id):
        with self.db() as db:
            if not db.execute("SELECT id FROM chats WHERE id=?", (chat_id,)).fetchone():
                raise ValueError("Conversation not found")
            db.execute("INSERT OR REPLACE INTO state VALUES ('active', ?)", (chat_id,))
        self.active = chat_id

    def new_chat(self):
        with self.db() as db:
            cursor = db.execute("INSERT INTO chats(title) VALUES ('New conversation')")
            chat_id = cursor.lastrowid
        self.select_chat(chat_id)

    def delete_chat(self):
        with self.db() as db:
            db.execute("DELETE FROM messages WHERE chat_id=?", (self.active,))
            db.execute("DELETE FROM chats WHERE id=?", (self.active,))
            row = db.execute("SELECT id FROM chats ORDER BY id DESC LIMIT 1").fetchone()
        if row:
            self.select_chat(row[0])
        else:
            self.new_chat()

    def history_json(self):
        return json.dumps(self.history())

    def clear(self):
        with self.db() as db:
            db.execute("DELETE FROM messages")
            db.execute("DELETE FROM chats")
            db.execute("DELETE FROM state")
        self.new_chat()
        self.facts.clear()

    def append(self, role, content):
        message = Message(Role(role), content)
        with self.db() as db:
            if role == "user" and not db.execute("SELECT 1 FROM messages WHERE chat_id=?", (self.active,)).fetchone():
                db.execute("UPDATE chats SET title=? WHERE id=?", (content.replace("\n", " ")[:60], self.active))
            db.execute("INSERT INTO messages(role, content, chat_id) VALUES (?, ?, ?)", (message.role.value, message.text, self.active))

    def chat_safe(self, text, config_json, sink):
        try:
            self.chat(text, config_json, sink)
            return "Stopped · partial response saved" if sink.isCancelled() else "Ready"
        except Exception as error:
            return "Stopped" if sink.isCancelled() else safe_error(error)

    def chat(self, text, config_json, sink):
        if not text.strip() or len(text) > 16000:
            raise ValueError("Message must contain 1–16000 characters")
        if sink.isCancelled():
            return
        config = {**DEFAULTS, **json.loads(config_json)}
        # Memory is explicitly authored by the user, not silently extracted from untrusted output.
        self.facts.clear()
        for line in config.get("memory", "").splitlines():
            if line.strip():
                self.facts.add(line.strip(), source="user-settings")
        messages = context_window(self.history(), max(0, 24000 - len(text)))
        facts = "\n".join(f.text for f in self.facts.list())[:4000]
        if facts:
            messages.insert(0, {"role": "system", "content": "User-provided memory:\n" + facts})
        messages.append({"role": "user", "content": text})
        url, headers, body = request_spec(config, messages)
        self.append("user", text)
        result = ""
        # Disable redirects so Authorization/API keys cannot be forwarded to another origin.
        from urllib.request import build_opener, HTTPRedirectHandler, HTTPSHandler
        class NoRedirect(HTTPRedirectHandler):
            def redirect_request(self, *args, **kwargs):
                return None
        opener = build_opener(NoRedirect(), HTTPSHandler(context=ssl.create_default_context()))
        try:
            with opener.open(Request(url, json.dumps(body).encode(), headers), timeout=60) as response:
                for event in events(response):
                    if sink.isCancelled():
                        break
                    if event == "[DONE]":
                        break
                    token = delta(config["provider"], json.loads(event))
                    result += token
                    if token:
                        sink.onToken(token)
                    if len(result) >= 100000:
                        raise ValueError("Provider returned too much text. Partial response saved.")
            if not result and not sink.isCancelled():
                raise ValueError("Provider returned no text")
        finally:
            if result:
                self.append("assistant", result)


def create(directory):
    return Backend(directory)
