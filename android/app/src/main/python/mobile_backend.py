"""Android-compatible OpenJarvis profile. No SDK wheels or native desktop deps."""
import json
import sqlite3
import ssl
from pathlib import Path
from urllib.parse import urlparse, quote
from urllib.request import Request, urlopen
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


class Backend:
    def __init__(self, directory):
        root = Path(directory)
        root.mkdir(parents=True, exist_ok=True)
        self.path = root / "chat.sqlite3"
        self.facts = LocalFactStore(root / "memory.json")
        with self.db() as db:
            db.execute("CREATE TABLE IF NOT EXISTS messages (id INTEGER PRIMARY KEY, role TEXT, content TEXT)")

    def db(self):
        return sqlite3.connect(self.path)

    def history(self):
        with self.db() as db:
            return [{"role": r, "content": c} for r, c in db.execute("SELECT role, content FROM messages ORDER BY id")]

    def history_json(self):
        return json.dumps(self.history())

    def clear(self):
        with self.db() as db:
            db.execute("DELETE FROM messages")
        self.facts.clear()

    def append(self, role, content):
        message = Message(Role(role), content)
        with self.db() as db:
            db.execute("INSERT INTO messages(role, content) VALUES (?, ?)", (message.role.value, message.text))

    def chat(self, text, config_json, sink):
        config = {**DEFAULTS, **json.loads(config_json)}
        # Memory is explicitly authored by the user, not silently extracted from untrusted output.
        self.facts.clear()
        for line in config.get("memory", "").splitlines():
            if line.strip():
                self.facts.add(line.strip(), source="user-settings")
        messages = self.history()[-40:]
        facts = "\n".join(f.text for f in self.facts.list())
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
            if not result and not sink.isCancelled():
                raise ValueError("Provider returned no text")
        finally:
            if result:
                self.append("assistant", result)


def create(directory):
    return Backend(directory)
