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


if __name__ == '__main__': unittest.main()
