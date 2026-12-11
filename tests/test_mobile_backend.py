import json
import tempfile
import unittest
from unittest.mock import patch
from mobile_backend import Backend, DEFAULTS, events, delta, request_spec


class Sink:
    def __init__(self): self.text = ""
    def onToken(self, token): self.text += token
    def isCancelled(self): return False


class Response:
    def __enter__(self): return self
    def __exit__(self, *args): pass
    def __iter__(self):
        return iter([b'data: {"choices":[{"delta":{"content":"Hello"}}]}\n', b'\n', b'data: [DONE]\n', b'\n'])


class Tests(unittest.TestCase):
    def config(self, provider):
        return {**DEFAULTS, "provider": provider, "OPENAI_API_KEY": "test", "ANTHROPIC_API_KEY": "test", "GEMINI_API_KEY": "test"}

    def test_sse(self):
        self.assertEqual(list(events([b': ping\n', b'data: one\n', b'data: two\n', b'\n', b'data: end'])), ['one\ntwo','end'])

    def test_provider_shapes(self):
        messages = [{"role":"system","content":"memory"}, {"role":"user","content":"Hi"}]
        for provider, suffix in [('openai','/chat/completions'),('anthropic','/messages'),('gemini','?alt=sse')]:
            url, headers, body = request_spec(self.config(provider), messages)
            self.assertTrue(url.endswith(suffix))
            self.assertNotIn('test',url)
            if provider == 'gemini': self.assertIn('systemInstruction',body)
            if provider == 'anthropic': self.assertEqual(body['system'],'memory')

    def test_delta(self):
        self.assertEqual(delta('anthropic',{'delta':{'text':'hello'}}),'hello')
        self.assertEqual(delta('gemini',{'candidates':[{'content':{'parts':[{'text':'a'},{'text':'b'}]}}]}),'ab')
        with self.assertRaises(ValueError): delta('openai',{'error': 'bad'})

    def test_endpoint_validation(self):
        for endpoint in ['http://host/v1','https://user:pass@host','https://host/v1?key=x','https://host/#x','']:
            with self.assertRaises(ValueError): request_spec({**self.config('custom'), 'endpoint': endpoint},[])

    def test_missing_key(self):
        with self.assertRaises(ValueError): request_spec(DEFAULTS,[])

    def test_persistence_and_clear(self):
        with tempfile.TemporaryDirectory() as root:
            backend = Backend(root)
            backend.append('user', 'hello')
            backend.facts.add('likes tea', source='test')
            reopened = Backend(root)
            self.assertEqual(reopened.history()[0]['content'],'hello')
            self.assertEqual(reopened.facts.list()[0].text,'likes tea')
            reopened.clear()
            self.assertEqual(reopened.history(),[])
            self.assertEqual(reopened.facts.list(),[])

    def test_mock_stream_and_memory(self):
        with tempfile.TemporaryDirectory() as root:
            backend = Backend(root)
            sink = Sink()
            config = {**self.config('openai'), 'memory': 'Likes tea'}
            with patch('urllib.request.OpenerDirector.open',return_value=Response()) as request:
                backend.chat('Hi',json.dumps(config),sink)
                body = json.loads(request.call_args.args[0].data)
                self.assertIn('Likes tea',body['messages'][0]['content'])
            self.assertEqual(sink.text,'Hello')
            self.assertEqual([m['role'] for m in backend.history()],['user','assistant'])

    def test_invalid_config_does_not_persist_prompt(self):
        with tempfile.TemporaryDirectory() as root:
            backend = Backend(root)
            with self.assertRaises(ValueError): backend.chat('Hi','{}',Sink())
            self.assertEqual(backend.history(),[])




class ExperienceTests(unittest.TestCase):
    def test_migrate_legacy_database(self):
        import sqlite3
        from pathlib import Path
        with tempfile.TemporaryDirectory() as root:
            with sqlite3.connect(Path(root) / 'chat.sqlite3') as db:
                db.execute('CREATE TABLE messages (id INTEGER PRIMARY KEY, role TEXT, content TEXT)')
                db.execute("INSERT INTO messages(role, content) VALUES ('user', 'legacy chat')")
            backend = Backend(root)
            self.assertEqual(backend.history()[0]['content'], 'legacy chat')
            backend.new_chat()
            self.assertEqual(backend.history(), [])
            backend.select_chat(1)
            self.assertEqual(backend.history()[0]['content'], 'legacy chat')

    def test_conversations_isolated_and_active_persists(self):
        with tempfile.TemporaryDirectory() as root:
            backend = Backend(root)
            backend.append('user', 'Topic one')
            first = backend.active
            backend.new_chat()
            backend.append('user', 'Topic two')
            second = backend.active
            reopened = Backend(root)
            self.assertEqual(reopened.active, second)
            self.assertEqual(reopened.history()[0]['content'], 'Topic two')
            self.assertEqual(len(json.loads(reopened.conversations_json())['chats']), 2)
            reopened.select_chat(first)
            self.assertEqual(reopened.history()[0]['content'], 'Topic one')
            reopened.delete_chat()
            self.assertEqual(reopened.active, second)
            reopened.delete_chat()
            self.assertEqual(reopened.history(), [])
            self.assertEqual(len(json.loads(reopened.conversations_json())['chats']), 1)

    def test_clear_all_conversations(self):
        with tempfile.TemporaryDirectory() as root:
            backend = Backend(root)
            backend.append('user', 'one')
            backend.new_chat()
            backend.append('user', 'two')
            backend.clear()
            self.assertEqual(backend.history(), [])
            self.assertEqual(len(json.loads(backend.conversations_json())['chats']), 1)

    def test_redacted_error_messages(self):
        from urllib.error import HTTPError, URLError
        from mobile_backend import safe_error
        for code, expected in [(401, 'API key rejected'), (404, 'not found'), (429, 'quota'), (503, 'unavailable')]:
            message = safe_error(HTTPError('https://host?key=secret', code, 'secret', {}, None))
            self.assertIn(expected, message)
            self.assertNotIn('secret', message)
        self.assertNotIn('secret', safe_error(URLError('secret')))
        self.assertNotIn('secret', safe_error(ValueError('secret')))
        self.assertIn('timed out', safe_error(TimeoutError()))

    def test_context_is_bounded_newest_first(self):
        from mobile_backend import context_window
        messages = [{'role': 'user', 'content': str(i) * 10} for i in range(5)]
        self.assertEqual(context_window(messages, 25), messages[-2:])
        self.assertEqual(context_window(messages, 0), [])

    def test_pre_cancel_and_input_limit(self):
        class Cancelled(Sink):
            def isCancelled(self): return True
        with tempfile.TemporaryDirectory() as root:
            backend = Backend(root)
            backend.chat('hi', '{}', Cancelled())
            self.assertEqual(backend.history(), [])
            self.assertIn('Message must', backend.chat_safe('x' * 16001, '{}', Sink()))
            self.assertIn('Set the provider API key', backend.chat_safe('hi', '{}', Sink()))

    def test_partial_stream_is_persisted_on_error(self):
        class BrokenResponse(Response):
            def __iter__(self):
                yield b'data: {"choices":[{"delta":{"content":"Partial"}}]}\n'
                yield b'\n'
                raise TimeoutError()
        with tempfile.TemporaryDirectory() as root:
            backend = Backend(root)
            with patch('urllib.request.OpenerDirector.open', return_value=BrokenResponse()):
                status = backend.chat_safe('hi', json.dumps({**DEFAULTS, 'OPENAI_API_KEY': 'test'}), Sink())
            self.assertIn('timed out', status)
            self.assertEqual(backend.history()[-1]['content'], 'Partial')

if __name__ == '__main__': unittest.main()
