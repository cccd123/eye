import asyncio
import importlib
import io
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import wave

from fastapi.testclient import TestClient
from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'MuseumGlasses-v2' / 'server'))
from gateway_client import GatewayError


class FakeEngine:
    def __init__(self, directory):
        self.directory = Path(directory)
        self.failure = None

    def _check(self):
        if self.failure:
            raise self.failure

    def recognize(self, image):
        self._check()
        return '铜瓶', 0.99

    def transcribe(self, data, filename, content_type):
        self._check()
        return '什么年代'

    def explain(self, artifact, question, persona, history=()):
        self._check()
        return '这是一件铜瓶。'

    async def synthesize(self, text, persona, fmt='mp3'):
        self._check()
        path = self.directory / 'test.wav'
        with wave.open(str(path), 'wb') as output:
            output.setnchannels(1)
            output.setsampwidth(2)
            output.setframerate(16000)
            output.writeframes(b'\x00\x00' * 160)
        return path

    def stats(self):
        return {'backend': 'fake'}

    def artifact_names(self):
        return [{'name': '铜瓶', 'has_image': True}]


class GatewayAPITests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        base = Path(cls.temp.name)
        (base / 'models').mkdir()
        (base / 'vector_db').mkdir()
        cls.environment = patch.dict(os.environ, {'MUSEUM_BASE': str(base),
            'MUSEUM_BACKEND': 'gateway', 'MUSEUM_MOCK': '1', 'MUSEUM_RUNTIME_DIR': str(base / 'runtime')})
        cls.environment.start()
        cls.api = importlib.import_module('main')
        cls.fake = FakeEngine(base)
        cls.engine_patch = patch.object(cls.api, 'engine', cls.fake)
        cls.engine_patch.start()
        cls.client = TestClient(cls.api.app)
        cls.client.__enter__()

    @classmethod
    def tearDownClass(cls):
        cls.client.__exit__(None, None, None)
        cls.engine_patch.stop()
        cls.environment.stop()
        cls.temp.cleanup()

    def setUp(self):
        self.fake.failure = None
        self.api.history.clear()
        self.api.devices.clear()

    def test_ask_and_followup(self):
        first = self.client.post('/api/ask', data={'artifact_name': '铜瓶', 'device_id': 'unit-01'})
        self.assertEqual(first.status_code, 200)
        self.assertEqual(first.json()['answer'], '这是一件铜瓶。')
        follow = self.client.post('/api/ask', data={'question': '什么材质', 'device_id': 'unit-01'})
        self.assertEqual(follow.json()['artifact_name'], '铜瓶')
        self.assertEqual(len(self.api.devices['unit-01']['dialog']), 2)

    def test_photo_and_audio_response(self):
        image = io.BytesIO()
        Image.new('RGB', (32, 32), 'white').save(image, 'JPEG')
        result = self.client.post('/api/ask', files={'image': ('demo.jpg', image.getvalue(), 'image/jpeg')},
                                  data={'response': 'audio', 'audio_format': 'wav'})
        self.assertEqual(result.status_code, 200)
        self.assertEqual(result.content[:4], b'RIFF')
        self.assertEqual(result.headers['x-status'], 'ok')

    def test_asr_error_status_preserved(self):
        self.fake.failure = GatewayError('测试音频错误', 422)
        result = self.client.post('/api/asr', files={'audio': ('a.wav', b'audio', 'audio/wav')})
        self.assertEqual(result.status_code, 422)
        self.assertEqual(result.json()['detail'], '测试音频错误')

    def test_gateway_failure_does_not_become_success(self):
        self.fake.failure = GatewayError('模型服务繁忙', upstream_status=429)
        result = self.client.post('/api/ask', data={'artifact_name': '铜瓶'})
        self.assertEqual(result.status_code, 503)
        self.assertEqual(result.json()['upstream_status'], 429)
        self.assertEqual(result.headers['retry-after'], '3')
        self.assertEqual(len(self.api.history), 0)

    def test_invalid_photo(self):
        result = self.client.post('/api/recognize', files={'file': ('bad.jpg', b'not jpeg', 'image/jpeg')})
        self.assertEqual(result.status_code, 400)

    def test_empty_audio(self):
        result = self.client.post('/api/asr', files={'audio': ('empty.wav', b'', 'audio/wav')})
        self.assertEqual(result.status_code, 422)

    def test_oversized_photo(self):
        result = self.client.post('/api/recognize', files={'file': ('large.jpg', b'x' * (16 * 1024 * 1024 + 1), 'image/jpeg')})
        self.assertEqual(result.status_code, 413)

    def test_text_limits(self):
        self.assertEqual(self.client.post('/api/ask', data={'question': '字' * 801}).status_code, 422)
        self.assertEqual(self.client.post('/api/speak', json={'text': ''}).status_code, 422)

    def test_busy_and_health_remains_available(self):
        class BusySlot:
            async def acquire(self):
                raise TimeoutError
        with patch.object(self.api, '_gateway_slot', BusySlot()):
            self.assertEqual(self.client.post('/api/ask', data={'question': '你好'}).status_code, 503)
            self.assertEqual(self.client.get('/api/health').status_code, 200)

    def test_oversized_body_rejected_before_multipart_parsing(self):
        with patch.dict(self.api._BODY_LIMITS, {'/api/asr': 128}), \
                patch('starlette.formparsers.SpooledTemporaryFile', side_effect=AssertionError('Must not spool')):
            result = self.client.post('/api/asr', files={'audio': ('a.wav', b'x' * 256, 'audio/wav')})
            self.assertEqual(result.status_code, 413)
            self.assertEqual(len(self.api.history), 0)

    def test_chunked_body_and_unused_parts_count_towards_limit(self):
        async def check():
            messages = iter([{'type': 'http.request', 'body': b'x' * 64, 'more_body': True},
                             {'type': 'http.request', 'body': b'y' * 65, 'more_body': False}])
            replies = []

            async def receive():
                return next(messages)

            async def send(message):
                replies.append(message)

            async def forbidden(*args):
                raise AssertionError('Multipart must not be parsed')

            middleware = self.api.ModelRequestMiddleware(forbidden)
            with patch.dict(self.api._BODY_LIMITS, {'/api/asr': 128}):
                await middleware({'type': 'http', 'path': '/api/asr', 'headers': []}, receive, send)
            self.assertEqual(replies[0]['status'], 413)
        asyncio.run(check())

    def test_timeout_cancels_endpoint_before_history_commit(self):
        cancelled = []

        async def slow_synthesis(*args):
            try:
                await asyncio.Future()
            finally:
                cancelled.append(True)

        with patch.object(self.api, '_GATEWAY_REQUEST_SECONDS', 0.05), \
                patch.object(self.fake, 'synthesize', slow_synthesis):
            result = self.client.post('/api/ask', data={'artifact_name': '铜瓶', 'device_id': 'timeout-test'})
        self.assertEqual(result.status_code, 504)
        self.assertEqual(cancelled, [True])
        self.assertEqual(list(self.api.devices['timeout-test']['dialog']), [])
        self.assertEqual(list(self.api.history), [])
        self.assertEqual(self.client.post('/api/explain', json={'artifact_name': '铜瓶'}).status_code, 200)

    def test_late_worker_result_cannot_continue_timed_out_request(self):
        import threading
        from unittest.mock import AsyncMock
        release, finished = threading.Event(), threading.Event()

        def slow_explain(*args):
            try:
                release.wait(2)
                return 'late answer'
            finally:
                finished.set()

        with patch.object(self.api, '_GATEWAY_REQUEST_SECONDS', 0.05), \
                patch.object(self.fake, 'explain', slow_explain), \
                patch.object(self.fake, 'synthesize', AsyncMock()) as synthesis:
            try:
                result = self.client.post('/api/ask', data={'artifact_name': '铜瓶'})
                self.assertEqual(result.status_code, 504)
            finally:
                release.set()
            self.assertTrue(finished.wait(1))
            synthesis.assert_not_called()
        self.assertEqual(list(self.api.history), [])
        self.assertEqual(list(self.api.devices[self.api.DEFAULT_DEVICE]['dialog']), [])

    def test_local_mode_keeps_existing_request_path(self):
        with patch.object(self.api.config, 'BACKEND', 'local'):
            result = self.client.post('/api/ask', data={'artifact_name': '铜瓶'})
            self.assertEqual(result.status_code, 200)
            self.assertEqual(result.json()['answer'], '这是一件铜瓶。')

    def test_old_interfaces(self):
        self.assertEqual(self.client.post('/api/explain', json={'artifact_name': '铜瓶'}).status_code, 200)
        self.assertEqual(self.client.post('/api/speak', json={'text': '你好'}).status_code, 200)
        self.assertEqual(self.client.get('/api/personas').status_code, 200)
        self.assertEqual(self.client.post('/api/device/heartbeat', json={'device_id': 'unit-01'}).status_code, 200)


if __name__ == '__main__':
    unittest.main()
