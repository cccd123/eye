"""Offline gateway protocol and failure regression tests."""

import base64
import contextvars
import gzip
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import io
import json
import math
import os
from pathlib import Path
import socket
import threading
import time
import traceback
import types
import unittest
from unittest import mock
import wave

import requests
from urllib3.response import HTTPResponse
from PIL import Image


_SOURCE = (
    Path(__file__).resolve().parents[1]
    / "MuseumGlasses-v2" / "server" / "gateway_client.py"
)
_SPEC = importlib.util.spec_from_file_location("gateway_client_under_test", _SOURCE)
gateway = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(gateway)

BASE_URL = "https://gateway.example/v1"
KEY = "synthetic-key"
PRIVATE_BODY = "upstream-private-body"
MIB = 1024 * 1024


class BufferedBody(io.BytesIO):
    def __init__(self, content, sensitive=False):
        super().__init__(content)
        self.sensitive = sensitive

    def read1(self, size):
        if self.sensitive:
            raise AssertionError("Error content must not be read")
        return super().read1(size)


class Response:
    """Minimal response with tripwires against reading sensitive error bodies."""

    def __init__(self, payload=None, status=200, headers=None, content=b"",
                 sensitive=False):
        self.status_code = status
        self.headers = headers or {}
        self.close = mock.Mock()
        self.json = mock.Mock(side_effect=AssertionError("Client must parse the bounded streamed body"))
        self._content = content or json.dumps(payload).encode()
        self.raw = BufferedBody(self._content, sensitive)

    @property
    def text(self):
        raise AssertionError("Response text must not be read")

    @property
    def content(self):
        raise AssertionError("Body must be streamed with a size and deadline limit")

    def iter_content(self, chunk_size):
        raise AssertionError("iter_content can block while filling a chunk")


def embedding_payload(vector=None):
    if vector is None:
        vector = [3.0, 4.0] + [0.0] * (gateway.DIMENSION - 2)
    return {"data": [{"embedding": vector}]}


def wav_bytes():
    output = io.BytesIO()
    with wave.open(output, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(16000)
        wav.writeframes(b"\x00\x00" * 160)
    return output.getvalue()


class OfflineCase(unittest.TestCase):
    def setUp(self):
        # Guard socket calls as well as replacing Session: regressions cannot
        # accidentally reach the network, even via a different requests entry.
        for target in ("socket.create_connection", "socket.socket.connect",
                       "socket.socket.connect_ex"):
            self.start_patch(target, side_effect=AssertionError("Network forbidden"))
        self.session_factory = self.start_patch("requests.Session", autospec=True)
        self.session = self.session_factory.return_value
        self.session.__enter__.return_value = self.session
        self.session.request.side_effect = AssertionError("Unconfigured HTTP request")
        self.sleep = self.start_patch(
            "gateway_client_under_test.GatewayClient._wait_for_retry",
            target_object=gateway.GatewayClient, attribute="_wait_for_retry"
        )
        self.clock = self.start_patch(
            "gateway_client_under_test.time.monotonic", target_object=gateway.time,
            attribute="monotonic", return_value=100.0
        )
        self.jitter = self.start_patch(
            "gateway_client_under_test.random.uniform", target_object=gateway.random,
            attribute="uniform", return_value=0.0
        )
        token = gateway._deadline.set(None)
        self.addCleanup(gateway._deadline.reset, token)
        budget_token = gateway._budget.set(None)
        self.addCleanup(gateway._budget.reset, budget_token)
        self.client = gateway.GatewayClient(BASE_URL, KEY)

    def start_patch(self, target, *, target_object=None, attribute=None, **kwargs):
        patcher = (mock.patch(target, **kwargs) if target_object is None else
                   mock.patch.object(target_object, attribute, **kwargs))
        result = patcher.start()
        self.addCleanup(patcher.stop)
        return result

    def respond(self, payload=None, **kwargs):
        response = Response(payload, **kwargs)
        self.session.request.side_effect = None
        self.session.request.return_value = response
        return response

    def assert_error(self, status, function, *args, **kwargs):
        with self.assertRaises(gateway.GatewayError) as caught:
            function(*args, **kwargs)
        error = caught.exception
        self.assertEqual(error.status_code, status)
        rendered = "".join(traceback.format_exception(type(error), error, error.__traceback__))
        self.assertNotIn(KEY, rendered)
        self.assertNotIn(PRIVATE_BODY, rendered)
        return error

    def assert_slot_available(self):
        acquired = self.client._slot.acquire(blocking=False)
        self.assertTrue(acquired, "Client semaphore leaked")
        if acquired:
            self.client._slot.release()

    def assert_not_requested(self):
        self.session_factory.assert_not_called()
        self.session.request.assert_not_called()
        self.sleep.assert_not_called()


class ConfigurationTests(OfflineCase):
    def test_https_and_loopback_http_allowed(self):
        for url in (
            BASE_URL, "https://gateway.example:8443/v1/",
            "https://127.0.0.1/v1", "http://127.0.0.1:14000/v1",
            "http://localhost:14000/v1/", "http://[::1]:14000/v1",
        ):
            with self.subTest(url=url):
                client = gateway.GatewayClient(url, KEY)
                self.assertEqual(client.base_url, url.rstrip("/"))
        self.assert_not_requested()

    def test_public_http_and_non_http_schemes_rejected(self):
        for url in (
            "http://gateway.example/v1", "http://8.8.8.8/v1",
            "http://192.168.1.20/v1", "http://0.0.0.0/v1",
            "http://localhost.evil.example/v1", "http://[2001:db8::1]/v1",
            "ftp://localhost/v1", "//gateway.example/v1", "https:///v1", "",
        ):
            with self.subTest(url=url), self.assertRaises(ValueError):
                gateway.GatewayClient(url, KEY)
        self.assert_not_requested()

    def test_url_userinfo_query_fragment_and_bad_paths_rejected(self):
        for url in (
            "https://user@gateway.example/v1",
            "https://user:synthetic-key@gateway.example/v1",
            "https://:synthetic-key@gateway.example/v1",
            BASE_URL + "?key=synthetic-key", BASE_URL + "#fragment",
            "https://gateway.example", "https://gateway.example/v2",
            BASE_URL + "/embeddings", "https://gateway.example/prefix/v1",
        ):
            with self.subTest(url=url), self.assertRaises(ValueError):
                gateway.GatewayClient(url, KEY)
        self.assert_not_requested()

    def test_empty_and_header_polluted_keys_rejected(self):
        for key in (None, "", "synthetic-key\n", "synthetic-key\r",
                    "synthetic-key\r\nInjected: value"):
            with self.subTest(key=repr(key)), self.assertRaises(ValueError):
                gateway.GatewayClient(BASE_URL, key)
        self.assert_not_requested()

    def test_timeout_and_attempts_bounds(self):
        for timeout in (0, 0.99, 181):
            with self.subTest(timeout=timeout), self.assertRaises(ValueError):
                gateway.GatewayClient(BASE_URL, KEY, timeout=timeout)
        for attempts in (0, 3, -1):
            with self.subTest(attempts=attempts), self.assertRaises(ValueError):
                gateway.GatewayClient(BASE_URL, KEY, attempts=attempts)
        for timeout, attempts in ((1, 1), (180, 2)):
            client = gateway.GatewayClient(BASE_URL, KEY, timeout, attempts)
            self.assertEqual((client.timeout, client.attempts), (timeout, attempts))
        self.assert_not_requested()

    def test_from_env_uses_only_synthetic_credentials(self):
        with mock.patch.dict(os.environ, {
            "MUSEUM_GATEWAY_BASE": BASE_URL,
            "LITELLM_API_KEY": KEY,
            "MUSEUM_GATEWAY_TIMEOUT": "12.5",
        }, clear=True):
            client = gateway.GatewayClient.from_env()
        self.assertEqual(client.base_url, BASE_URL)
        self.assertEqual(client.timeout, 12.5)
        self.assertEqual(client._key, KEY)
        self.assert_not_requested()

    def test_from_env_default_tunnel_and_missing_key(self):
        with mock.patch.dict(os.environ, {"LITELLM_API_KEY": KEY}, clear=True):
            self.assertEqual(gateway.GatewayClient.from_env().base_url,
                             "http://127.0.0.1:14000/v1")
        with mock.patch.dict(os.environ, {}, clear=True):
            with self.assertRaises(ValueError):
                gateway.GatewayClient.from_env()
        self.assert_not_requested()

    def test_bug_url_control_character_must_be_rejected(self):
        # urlsplit silently strips LF, so a polluted URL currently passes.
        with self.assertRaises(ValueError):
            gateway.GatewayClient("https://gateway.example/\nv1", KEY)

    def test_bug_empty_url_userinfo_must_be_rejected(self):
        # parsed.username is the empty string, which bypasses the truthy check.
        with self.assertRaises(ValueError):
            gateway.GatewayClient("https://@gateway.example/v1", KEY)


class EmbeddingTests(OfflineCase):
    def test_dimension_and_l2_normalization(self):
        response = self.respond(embedding_payload())
        result = self.client.embed_text("museum")
        self.assertEqual(gateway.DIMENSION, 2048)
        self.assertEqual(len(result), 2048)
        self.assertAlmostEqual(result[0], 0.6)
        self.assertAlmostEqual(result[1], 0.8)
        self.assertAlmostEqual(sum(value * value for value in result), 1.0)
        self.assertTrue(all(math.isfinite(value) for value in result))
        self.assertEqual(self.session.request.call_args.kwargs["json"], {
            "model": "qwen3-vl-embedding-2b", "input": "museum",
            "encoding_format": "float",
        })
        self.assertEqual(self.session.request.call_args.args,
                         ("POST", BASE_URL + "/embeddings"))
        response.close.assert_called_once_with()

    def test_negative_and_integer_coordinates_preserve_direction(self):
        self.respond(embedding_payload([-3, 4] + [0] * 2046))
        result = self.client.embed_text("museum")
        self.assertEqual(result[:2], [-0.6, 0.8])

    def test_wrong_dimensions_rejected(self):
        for length in (0, 1, 2047, 2049):
            with self.subTest(length=length):
                response = self.respond(embedding_payload([1.0] * length))
                self.assert_error(502, self.client.embed_text, "museum")
                response.close.assert_called_once_with()

    def test_nonfinite_and_nonnumeric_coordinates_rejected(self):
        for value in (float("nan"), float("inf"), -float("inf"),
                      True, False, "1", None, [], {}):
            with self.subTest(value=repr(value)):
                self.respond(embedding_payload([value] + [1.0] * 2047))
                self.assert_error(502, self.client.embed_text, "museum")

    def test_zero_and_overflowed_norm_rejected(self):
        for value in (0.0, 1e308):
            with self.subTest(value=value):
                self.respond(embedding_payload([value] * 2048))
                self.assert_error(502, self.client.embed_text, "museum")

    def test_embedding_response_shape_rejected(self):
        for payload in (
            {}, {"data": None}, {"data": {}}, {"data": []},
            {"data": [{}, {}]}, {"data": [{}]}, {"data": [None]},
            {"data": [{"embedding": None}]},
            {"data": [{"embedding": "x" * 2048}]},
        ):
            with self.subTest(payload_type=repr(payload)[:80]):
                self.respond(payload)
                self.assert_error(502, self.client.embed_text, "museum")

    def test_text_empty_wrong_type_and_over_limit_rejected_locally(self):
        for text in (None, 123, [], "", " \t\n", "文" * 1201):
            with self.subTest(length=len(text) if isinstance(text, str) else None):
                self.assert_error(422, self.client.embed_text, text)
        self.assert_not_requested()

    def test_text_1200_character_boundary_and_original_whitespace(self):
        for text in ("文" * 1200, " museum "):
            with self.subTest(length=len(text)):
                self.respond(embedding_payload())
                self.client.embed_text(text)
                self.assertEqual(self.session.request.call_args.kwargs["json"]["input"], text)

    def test_bug_oversized_json_integer_must_raise_gateway_error(self):
        # math.isfinite(huge_int) raises an uncaught OverflowError.
        self.respond(embedding_payload([10 ** 400] + [1.0] * 2047))
        self.assert_error(502, self.client.embed_text, "museum")


class ImageTests(OfflineCase):
    def test_rgb_jpeg_and_512_aspect_preserving_resize(self):
        for mode, size, expected in (
            ("RGBA", (1024, 256), (512, 128)),
            ("L", (256, 1024), (128, 512)),
            ("P", (800, 800), (512, 512)),
            ("RGB", (80, 40), (80, 40)),
        ):
            with self.subTest(mode=mode, size=size), Image.new(mode, size) as source:
                content = gateway.image_bytes(source)
                with Image.open(io.BytesIO(content)) as decoded:
                    decoded.load()
                    self.assertEqual(decoded.format, "JPEG")
                    self.assertEqual(decoded.mode, "RGB")
                    self.assertEqual(decoded.size, expected)
                self.assertEqual(source.mode, mode)
                self.assertEqual(source.size, size)
        self.assert_not_requested()

    def test_exif_orientation_applied_before_resize(self):
        with Image.new("RGB", (1024, 256)) as source:
            source.getexif()[274] = 6  # Rotate 90 degrees clockwise.
            with Image.open(io.BytesIO(gateway.image_bytes(source))) as decoded:
                self.assertEqual(decoded.size, (128, 512))
                self.assertNotIn(274, decoded.getexif())
            self.assertEqual(source.size, (1024, 256))
        self.assert_not_requested()

    def test_image_embedding_uses_preprocessed_base64_data_url(self):
        self.respond(embedding_payload())
        with Image.new("RGBA", (1200, 600)) as source:
            result = self.client.embed_image(source)
        payload = self.session.request.call_args.kwargs["json"]
        self.assertEqual(payload["model"], self.client.embedding_model)
        self.assertEqual(payload["encoding_format"], "float")
        self.assertEqual(len(payload["input"]), 1)
        image = payload["input"][0]
        self.assertEqual(set(image), {"image"})
        prefix, encoded = image["image"].split(",", 1)
        self.assertEqual(prefix, "data:image/jpeg;base64")
        with Image.open(io.BytesIO(base64.b64decode(encoded, validate=True))) as decoded:
            self.assertEqual((decoded.format, decoded.mode, decoded.size),
                             ("JPEG", "RGB", (512, 256)))
        self.assertEqual(result[:2], [0.6, 0.8])


class ModelAndJsonTests(OfflineCase):
    def test_models_get_checks_all_four_permissions_and_allows_extras(self):
        expected = {self.client.embedding_model, self.client.asr_model,
                    self.client.chat_model, self.client.tts_model}
        response = self.respond({"data": [{"id": name} for name in expected | {"extra"}]})
        self.assertEqual(self.client.check_models(), sorted(expected))
        self.assertEqual(self.session.request.call_args.args, ("GET", BASE_URL + "/models"))
        response.close.assert_called_once_with()

    def test_models_each_missing_permission_rejected(self):
        expected = {self.client.embedding_model, self.client.asr_model,
                    self.client.chat_model, self.client.tts_model}
        for missing in sorted(expected):
            with self.subTest(missing=missing):
                self.respond({"data": [{"id": name} for name in expected - {missing}]})
                error = self.assert_error(503, self.client.check_models)
                self.assertIn(missing, str(error))

    def test_models_empty_permissions_rejected(self):
        self.respond({"data": []})
        self.assert_error(503, self.client.check_models)

    def test_models_malformed_response_rejected(self):
        for payload in ({}, {"data": None}, {"data": [None]}, {"data": [{}]},
                        {"data": [{"id": []}]}):
            with self.subTest(payload=payload):
                response = self.respond(payload)
                self.assert_error(502, self.client.check_models)
                response.close.assert_called_once_with()

    def test_invalid_json_is_sanitized_and_response_closed(self):
        for content in ((KEY + " " + PRIVATE_BODY).encode(), b"\xff\xfe" + PRIVATE_BODY.encode()):
            with self.subTest(content=content[:4]):
                response = self.respond(content=content)
                self.assert_error(502, self.client.check_models)
                response.close.assert_called_once_with()
                self.assert_slot_available()

    def test_body_read_stops_at_deadline_and_size_limit(self):
        response = self.respond(content=b"{" + b" " * (200 * 1024) + b"}")
        times = iter([100.0, 100.0, 100.0, 100.0, 200.0])
        self.clock.side_effect = lambda: next(times, 200.0)
        with gateway.request_budget(10):
            self.assert_error(504, self.client.check_models)
        response.close.assert_called_once_with()
        self.assert_slot_available()
        self.clock.side_effect = None
        response = self.respond(content=b"x" * (gateway.MAX_RESPONSE_BYTES + 1))
        self.assert_error(502, self.client.check_models)
        response.close.assert_called_once_with()

    def test_interrupted_body_is_sanitized_and_not_retried(self):
        response = self.respond({})
        response.raw.read1 = mock.Mock(side_effect=requests.ConnectionError(KEY + PRIVATE_BODY))
        self.assert_error(502, self.client.check_models)
        self.session.request.assert_called_once()
        response.close.assert_called_once_with()

    def test_non_object_json_rejected(self):
        for payload in ([], None, "text", 12, True):
            with self.subTest(payload=payload):
                response = self.respond(payload)
                self.assert_error(502, self.client.check_models)
                response.close.assert_called_once_with()


class AudioAndChatTests(OfflineCase):
    def test_asr_multipart_default_format_and_trimmed_text(self):
        content = wav_bytes()
        response = self.respond({"text": "  博物馆 \n"})
        self.assertEqual(self.client.transcribe(content), "博物馆")
        call = self.session.request.call_args
        self.assertEqual(call.args, ("POST", BASE_URL + "/audio/transcriptions"))
        self.assertEqual(call.kwargs["files"], {"file": ("recording.wav", content, "audio/wav")})
        self.assertEqual(call.kwargs["data"], {"model": "qwen3-asr-1.7b"})
        self.assertIsNone(call.kwargs["json"])
        response.close.assert_called_once_with()

    def test_asr_custom_filename_and_content_type(self):
        self.respond({"text": "transcript"})
        self.client.transcribe(b"synthetic-audio", "recording.webm", "audio/webm")
        self.assertEqual(self.session.request.call_args.kwargs["files"], {
            "file": ("recording.webm", b"synthetic-audio", "audio/webm"),
        })

    def test_asr_missing_or_non_string_text_rejected(self):
        for payload in ({}, {"text": None}, {"text": []}, {"text": 123}):
            with self.subTest(payload=payload):
                self.respond(payload)
                self.assert_error(502, self.client.transcribe, b"synthetic-audio")

    def test_asr_empty_transcript_is_valid_silence(self):
        self.respond({"text": " \n"})
        self.assertEqual(self.client.transcribe(b"synthetic-audio"), "")

    def test_asr_empty_and_oversized_audio_rejected_locally(self):
        for content in (b"", None, b"x" * (32 * MIB + 1)):
            with self.subTest(length=len(content) if content is not None else None):
                self.assert_error(422, self.client.transcribe, content)
        self.assert_not_requested()

    def test_asr_32_mib_boundary_allowed(self):
        self.respond({"text": "transcript"})
        self.assertEqual(self.client.transcribe(b"x" * (32 * MIB)), "transcript")
        self.session.request.assert_called_once()

    def test_chat_request_format_defaults_and_trimmed_body(self):
        response = self.respond({"choices": [{
            "message": {"content": "  完整回答\n"}, "finish_reason": "stop",
        }]})
        messages = [{"role": "user", "content": "介绍这件文物"}]
        self.assertEqual(self.client.chat(messages), "完整回答")
        self.assertEqual(self.session.request.call_args.args,
                         ("POST", BASE_URL + "/chat/completions"))
        self.assertEqual(self.session.request.call_args.kwargs["json"], {
            "model": "qwen3.8-27b", "messages": messages,
            "max_tokens": 512, "temperature": 0.3, "stream": False,
        })
        response.close.assert_called_once_with()

    def test_chat_custom_temperature_and_token_limit(self):
        self.respond({"choices": [{"message": {"content": "answer"}}]})
        self.client.chat([], temperature=0.1, max_tokens=128)
        payload = self.session.request.call_args.kwargs["json"]
        self.assertEqual(payload["temperature"], 0.1)
        self.assertEqual(payload["max_tokens"], 128)

    def test_chat_missing_or_malformed_choices_rejected(self):
        for payload in ({}, {"choices": []}, {"choices": None},
                        {"choices": [None]}, {"choices": [{}]},
                        {"choices": [{"message": None}]},
                        {"choices": [{"message": {}}]}):
            with self.subTest(payload=payload):
                response = self.respond(payload)
                self.assert_error(502, self.client.chat, [])
                response.close.assert_called_once_with()

    def test_chat_empty_non_string_or_reasoning_only_body_rejected(self):
        for text in ("", " \n", None, [], 1):
            with self.subTest(text=text):
                self.respond({"choices": [{"message": {
                    "content": text, "reasoning_content": "not a final answer",
                }}]})
                self.assert_error(502, self.client.chat, [])

    def test_chat_truncated_nonempty_body_rejected(self):
        self.respond({"choices": [{
            "message": {"content": "unfinished answer"}, "finish_reason": "length",
        }]})
        self.assert_error(502, self.client.chat, [])

    def test_speech_wav_request_and_valid_response(self):
        content = wav_bytes()
        response = self.respond(content=content)
        self.assertEqual(self.client.speech("你好"), content)
        self.assertEqual(self.session.request.call_args.args,
                         ("POST", BASE_URL + "/audio/speech"))
        self.assertEqual(self.session.request.call_args.kwargs["json"], {
            "model": "qwen3-tts-1.7b", "input": "你好", "voice": "default",
            "response_format": "wav",
        })
        response.close.assert_called_once_with()
        with wave.open(io.BytesIO(content), "rb") as wav:
            self.assertEqual((wav.getnchannels(), wav.getsampwidth(), wav.getframerate()),
                             (1, 2, 16000))

    def test_speech_empty_and_overlong_text_rejected_locally(self):
        for text in ("", None, "文" * 151):
            with self.subTest(length=len(text) if text is not None else None):
                self.assert_error(422, self.client.speech, text)
        self.assert_not_requested()

    def test_speech_150_character_boundary_allowed(self):
        self.respond(content=wav_bytes())
        self.client.speech("文" * 150)
        self.session.request.assert_called_once()

    def test_speech_bad_wav_signatures_and_short_responses_rejected(self):
        for content in (b"", b"RIFF", b"RIFF1234WAV", b"ID3-mp3-audio",
                        b"RIFX1234WAVE", b"RIFF1234NOPE", b'{"error":"private"}'):
            with self.subTest(content=content):
                response = self.respond(content=content)
                self.assert_error(502, self.client.speech, "hello")
                response.close.assert_called_once_with()

    def test_speech_oversized_wav_rejected(self):
        response = self.respond(content=b"RIFF1234WAVE" + b"x" * (32 * MIB - 11))
        self.assert_error(502, self.client.speech, "hello")
        response.close.assert_called_once_with()

    def test_bug_wav_signature_without_chunks_must_be_rejected(self):
        # Correct magic is insufficient: this has no fmt/data chunks at all.
        malformed = b"RIFF\x04\x00\x00\x00WAVE"
        with self.assertRaises((wave.Error, EOFError)):
            with wave.open(io.BytesIO(malformed), "rb"):
                pass
        self.respond(content=malformed)
        self.assert_error(502, self.client.speech, "hello")


class TransportTests(OfflineCase):
    def test_request_security_options_and_session_cleanup(self):
        response = self.respond({})
        self.assertEqual(self.client._request("/models", method="GET"), b"{}")
        self.session_factory.assert_called_once_with()
        self.assertFalse(self.session.trust_env)
        self.session.request.assert_called_once_with(
            "GET", BASE_URL + "/models", headers={"Authorization": "Bearer synthetic-key"},
            json=None, files=None, data=None, stream=True, timeout=(5, 45), allow_redirects=False,
        )
        self.session.__exit__.assert_called_once()
        response.close.assert_called_once_with()
        self.sleep.assert_not_called()
        self.assert_slot_available()

    def test_auth_errors_no_retry_or_sensitive_body_reads(self):
        for status in (401, 403):
            with self.subTest(status=status):
                response = self.respond(status=status, sensitive=True,
                                        headers={"Retry-After": "1"},
                                        content=(KEY + PRIVATE_BODY).encode())
                self.session.request.reset_mock()
                error = self.assert_error(503, self.client.check_models)
                self.assertEqual(error.upstream_status, status)
                self.session.request.assert_called_once()
                response.close.assert_called_once_with()
                response.json.assert_not_called()
                self.sleep.assert_not_called()
                self.assert_slot_available()

    def test_redirects_are_not_followed(self):
        for status in (301, 302, 303, 307, 308):
            with self.subTest(status=status):
                response = self.respond(status=status, sensitive=True, headers={
                    "Location": "https://other.example/collect",
                })
                self.session.request.reset_mock()
                error = self.assert_error(503, self.client.check_models)
                self.assertEqual(error.upstream_status, status)
                self.session.request.assert_called_once()
                self.assertFalse(self.session.request.call_args.kwargs["allow_redirects"])
                response.close.assert_called_once_with()
                self.sleep.assert_not_called()
                self.assert_slot_available()

    def test_other_http_errors_not_retried_or_exposed(self):
        for status in (400, 404, 422, 500):
            with self.subTest(status=status):
                response = self.respond(status=status, sensitive=True)
                self.session.request.reset_mock()
                error = self.assert_error(503, self.client.check_models)
                self.assertEqual(error.upstream_status, status)
                self.session.request.assert_called_once()
                response.close.assert_called_once_with()
                self.sleep.assert_not_called()

    def test_retryable_statuses_can_recover_on_second_attempt(self):
        for status in (429, 502, 503, 504):
            with self.subTest(status=status):
                first = Response(status=status, sensitive=True)
                success = Response({"data": []})
                self.session.request.reset_mock()
                self.sleep.reset_mock()
                self.session.request.side_effect = [first, success]
                self.assertEqual(self.client._request("/models"), success._content)
                self.assertEqual(self.session.request.call_count, 2)
                first.close.assert_called_once_with()
                self.sleep.assert_called_once_with(0.5)
                self.assert_slot_available()
                success.close()

    def test_retryable_statuses_stop_after_two_attempts(self):
        for status in (429, 502, 503, 504):
            with self.subTest(status=status):
                responses = [Response(status=status, sensitive=True) for _ in range(2)]
                self.session.request.reset_mock()
                self.sleep.reset_mock()
                self.session.request.side_effect = responses
                error = self.assert_error(503, self.client.check_models)
                self.assertEqual(error.upstream_status, status)
                self.assertEqual(self.session.request.call_count, 2)
                self.sleep.assert_called_once_with(0.5)
                for response in responses:
                    response.close.assert_called_once_with()
                self.assert_slot_available()

    def test_single_attempt_disables_status_retry(self):
        self.client = gateway.GatewayClient(BASE_URL, KEY, attempts=1)
        response = self.respond(status=503, sensitive=True)
        self.assert_error(503, self.client.check_models)
        self.session.request.assert_called_once()
        response.close.assert_called_once_with()
        self.sleep.assert_not_called()
        self.assert_slot_available()

    def test_retry_after_seconds_respected_with_five_second_ceiling(self):
        for delay in ("2", "5"):
            with self.subTest(delay=delay):
                first = Response(status=429, headers={"Retry-After": delay})
                success = Response({})
                self.session.request.reset_mock()
                self.sleep.reset_mock()
                self.session.request.side_effect = [first, success]
                self.assertEqual(self.client._request("/models"), success._content)
                self.assertEqual(self.session.request.call_count, 2)
                self.sleep.assert_called_once_with(float(delay))
                first.close.assert_called_once_with()
                success.close()

    def test_long_or_infinite_retry_after_fails_without_sleep(self):
        for delay in ("5.01", "60", "inf"):
            with self.subTest(delay=delay):
                response = self.respond(status=503, headers={"Retry-After": delay})
                self.session.request.reset_mock()
                self.assert_error(503, self.client.check_models)
                self.session.request.assert_called_once()
                response.close.assert_called_once_with()
                self.sleep.assert_not_called()
                self.assert_slot_available()

    def test_invalid_short_or_negative_retry_after_uses_jittered_backoff(self):
        self.jitter.return_value = 0.2
        for delay in ("", "invalid", "-1", "0.1", "nan"):
            with self.subTest(delay=delay):
                success = Response({})
                self.session.request.side_effect = [
                    Response(status=429, headers={"Retry-After": delay}), success,
                ]
                self.sleep.reset_mock()
                self.assertEqual(self.client._request("/models"), success._content)
                self.sleep.assert_called_once_with(0.7)
                self.jitter.assert_called_with(0, 0.2)
                success.close()

    def test_bug_http_date_retry_after_must_not_retry_early(self):
        # Retry-After also permits HTTP-date; a far-future date exceeds 5s.
        self.session.request.side_effect = [
            Response(status=429, headers={"Retry-After": "Fri, 01 Jan 2100 00:00:00 GMT"}),
            Response({}),
        ]
        self.assert_error(503, self.client._request, "/models")
        self.session.request.assert_called_once()
        self.sleep.assert_not_called()

    def test_timeout_variants_not_retried_and_exception_details_hidden(self):
        for exception_type in (requests.Timeout, requests.ReadTimeout, requests.ConnectTimeout):
            with self.subTest(exception_type=exception_type.__name__):
                self.session.request.reset_mock()
                self.session.request.side_effect = exception_type(KEY + " " + PRIVATE_BODY)
                error = self.assert_error(504, self.client.check_models)
                self.assertIsNone(error.upstream_status)
                self.assertTrue(error.__suppress_context__)
                self.session.request.assert_called_once()
                self.sleep.assert_not_called()
                self.assert_slot_available()

    def test_connection_error_can_recover_on_second_attempt(self):
        success = Response({})
        self.session.request.side_effect = [requests.ConnectionError(PRIVATE_BODY), success]
        self.assertEqual(self.client._request("/models"), success._content)
        self.assertEqual(self.session.request.call_count, 2)
        self.sleep.assert_called_once_with(0.5)
        self.assert_slot_available()
        success.close()

    def test_connection_errors_stop_after_two_attempts_and_hide_details(self):
        self.session.request.side_effect = requests.ConnectionError(KEY + " " + PRIVATE_BODY)
        error = self.assert_error(503, self.client.check_models)
        self.assertTrue(error.__suppress_context__)
        self.assertEqual(self.session.request.call_count, 2)
        self.sleep.assert_called_once_with(0.5)
        self.session.__exit__.assert_called_once()
        self.assert_slot_available()

    def test_single_attempt_disables_connection_retry(self):
        self.client = gateway.GatewayClient(BASE_URL, KEY, attempts=1)
        self.session.request.side_effect = requests.ConnectionError(PRIVATE_BODY)
        self.assert_error(503, self.client.check_models)
        self.session.request.assert_called_once()
        self.sleep.assert_not_called()
        self.assert_slot_available()

    def test_other_request_exception_is_sanitized_not_retried(self):
        self.session.request.side_effect = requests.RequestException(KEY + " " + PRIVATE_BODY)
        error = self.assert_error(503, self.client.check_models)
        self.assertTrue(error.__suppress_context__)
        self.session.request.assert_called_once()
        self.sleep.assert_not_called()
        self.assert_slot_available()

    def test_session_constructor_failure_still_releases_slot(self):
        self.session_factory.side_effect = RuntimeError("synthetic session failure")
        with self.assertRaises(RuntimeError):
            self.client._request("/models")
        self.assert_slot_available()


class BudgetAndSemaphoreTests(OfflineCase):
    def test_budget_sets_default_and_resets(self):
        self.assertIsNone(gateway._deadline.get())
        with gateway.request_budget():
            self.assertEqual(gateway._deadline.get(), 175.0)
        self.assertIsNone(gateway._deadline.get())

    def test_nested_budget_restores_outer_even_after_exception(self):
        with gateway.request_budget(10):
            self.assertEqual(gateway._deadline.get(), 110.0)
            with self.assertRaises(RuntimeError):
                with gateway.request_budget(3):
                    self.assertEqual(gateway._deadline.get(), 103.0)
                    raise RuntimeError("synthetic failure")
            self.assertEqual(gateway._deadline.get(), 110.0)
        self.assertIsNone(gateway._deadline.get())

    def test_remaining_capped_by_client_timeout(self):
        self.client.timeout = 3
        self.assertEqual(self.client._remaining(), 3)
        with gateway.request_budget(20):
            self.assertEqual(self.client._remaining(), 3)
        with gateway.request_budget(1):
            self.assertEqual(self.client._remaining(), 1)

    def test_expired_or_nearly_expired_budget_does_not_acquire_slot(self):
        self.client._slot = mock.Mock(spec=threading.BoundedSemaphore)
        for seconds in (-1, 0, 0.01):
            with self.subTest(seconds=seconds), gateway.request_budget(seconds):
                self.assert_error(504, self.client.check_models)
        self.client._slot.acquire.assert_not_called()
        self.client._slot.release.assert_not_called()
        self.assert_not_requested()

    def test_budget_limits_both_network_timeouts(self):
        self.respond({"text": "ok"})
        with gateway.request_budget(1.25):
            self.assertEqual(self.client.transcribe(b"audio"), "ok")
        self.assertEqual(self.session.request.call_args.kwargs["timeout"], (1.25, 1.25))
        self.assert_slot_available()

    def test_short_client_timeout_limits_both_network_timeouts(self):
        self.client.timeout = 2
        self.respond({"text": "ok"})
        with gateway.request_budget(10):
            self.client.transcribe(b"audio")
        self.assertEqual(self.session.request.call_args.kwargs["timeout"], (2, 2))

    def test_budget_is_shared_across_calls(self):
        self.respond({"text": "ok"})
        with gateway.request_budget(2):
            self.client.transcribe(b"audio")
            self.clock.return_value = 103.0
            self.assert_error(504, self.client.transcribe, b"audio")
        self.session.request.assert_called_once()
        self.assert_slot_available()

    def test_retry_after_cannot_consume_remaining_budget(self):
        response = self.respond(status=429, headers={"Retry-After": "1"})
        with gateway.request_budget(1):
            self.assert_error(503, self.client.check_models)
        self.session.request.assert_called_once()
        response.close.assert_called_once_with()
        self.sleep.assert_not_called()
        self.assert_slot_available()

    def test_connection_backoff_cannot_consume_remaining_budget(self):
        self.session.request.side_effect = requests.ConnectionError(PRIVATE_BODY)
        with gateway.request_budget(0.5):
            self.assert_error(503, self.client.check_models)
        self.session.request.assert_called_once()
        self.sleep.assert_not_called()
        self.assert_slot_available()

    def test_retry_recalculates_timeout_after_sleep(self):
        self.session.request.side_effect = [
            Response(status=503, headers={"Retry-After": "1"}),
            Response({"text": "ok"}),
        ]
        self.sleep.side_effect = lambda seconds: setattr(
            self.clock, "return_value", self.clock.return_value + seconds
        )
        with gateway.request_budget(2):
            self.assertEqual(self.client.transcribe(b"audio"), "ok")
        self.assertEqual([call.kwargs["timeout"] for call in self.session.request.call_args_list],
                         [(2, 2), (1, 1)])
        self.sleep.assert_called_once_with(1)
        self.assert_slot_available()

    def test_overslept_budget_prevents_second_request_and_releases_slot(self):
        self.respond(status=503)
        self.sleep.side_effect = lambda seconds: setattr(self.clock, "return_value", 103.0)
        with gateway.request_budget(2):
            self.assert_error(504, self.client.check_models)
        self.session.request.assert_called_once()
        self.sleep.assert_called_once_with(0.5)
        self.assert_slot_available()

    def test_busy_slot_is_not_released_until_actually_acquired(self):
        slot = mock.Mock(spec=threading.BoundedSemaphore)
        slot.acquire.side_effect = [False, True]
        self.client._slot = slot
        self.assert_error(503, self.client.check_models)
        slot.acquire.assert_called_once_with(timeout=2)
        slot.release.assert_not_called()
        self.assert_not_requested()
        self.respond({"text": "ok"})
        self.assertEqual(self.client.transcribe(b"audio"), "ok")
        slot.release.assert_called_once_with()

    def test_busy_slot_wait_is_limited_by_request_budget(self):
        slot = mock.Mock(spec=threading.BoundedSemaphore)
        slot.acquire.return_value = False
        self.client._slot = slot
        with gateway.request_budget(0.25):
            self.assert_error(503, self.client.check_models)
        slot.acquire.assert_called_once_with(timeout=0.25)
        slot.release.assert_not_called()
        self.assert_not_requested()

    def test_budget_expiring_during_acquisition_releases_acquired_slot(self):
        slot = mock.Mock(spec=threading.BoundedSemaphore)

        def acquire(**kwargs):
            self.clock.return_value = 102.0
            return True

        slot.acquire.side_effect = acquire
        self.client._slot = slot
        with gateway.request_budget(1):
            self.assert_error(504, self.client.check_models)
        slot.acquire.assert_called_once_with(timeout=1)
        slot.release.assert_called_once_with()
        self.session.request.assert_not_called()
        self.sleep.assert_not_called()

    def test_acquired_slot_released_when_mock_sleep_raises(self):
        self.respond(status=503)
        self.sleep.side_effect = RuntimeError("synthetic interrupted sleep")
        with self.assertRaises(RuntimeError):
            self.client.check_models()
        self.session.__exit__.assert_called_once()
        self.assert_slot_available()


class CancellationTests(OfflineCase):
    def test_budget_yields_shared_state_and_cancels_at_exit(self):
        with gateway.request_budget(10) as outer:
            self.assertIsInstance(outer, gateway.RequestBudget)
            self.assertEqual(outer.expires_at, 110.0)
            self.assertEqual(gateway._deadline.get(), outer.expires_at)
            self.assertIs(gateway._budget.get(), outer)
            self.assertFalse(outer.cancelled.is_set())
            with self.assertRaises(RuntimeError):
                with gateway.request_budget(3) as inner:
                    raise RuntimeError("synthetic exit")
            self.assertTrue(inner.cancelled.is_set())
            self.assertFalse(outer.cancelled.is_set())
            self.assertIs(gateway._budget.get(), outer)
        self.assertTrue(outer.cancelled.is_set())
        self.assertIsNone(gateway._budget.get())
        self.assertIsNone(gateway._deadline.get())

    def test_copied_context_cannot_request_after_scope_exits(self):
        with gateway.request_budget(10):
            context = contextvars.copy_context()
        self.assert_error(504, context.run, self.client.check_models)
        self.assert_not_requested()

    def test_cancelled_budget_does_not_acquire_or_request(self):
        self.client._slot = mock.Mock(spec=threading.BoundedSemaphore)
        with gateway.request_budget(10) as budget:
            budget.cancelled.set()
            self.assert_error(504, self.client.check_models)
        self.client._slot.acquire.assert_not_called()
        self.assert_not_requested()

    def test_cancellation_during_acquisition_prevents_remote_operation(self):
        with gateway.request_budget(10) as budget:
            def acquire(**kwargs):
                budget.cancelled.set()
                return True
            self.client._slot = mock.Mock(spec=threading.BoundedSemaphore)
            self.client._slot.acquire.side_effect = acquire
            self.assert_error(504, self.client.check_models)
        self.session.request.assert_not_called()
        self.client._slot.release.assert_called_once_with()

    def test_cancellation_during_body_eof_or_exception_is_504(self):
        for outcome in (b"", OSError(KEY + PRIVATE_BODY)):
            with self.subTest(outcome=type(outcome).__name__):
                response = self.respond({})
                self.session.request.reset_mock()
                with gateway.request_budget(10) as budget:
                    def read(size):
                        budget.cancelled.set()
                        if isinstance(outcome, Exception):
                            raise outcome
                        return outcome
                    response.raw.read1 = mock.Mock(side_effect=read)
                    self.assert_error(504, self.client.check_models)
                self.session.request.assert_called_once()
                response.close.assert_called_once_with()
                self.assert_slot_available()

    def test_cancellation_during_validation_prevents_final_return(self):
        models = {self.client.embedding_model, self.client.asr_model,
                  self.client.chat_model, self.client.tts_model}
        for function, args, payload in (
            (self.client.check_models, (), {"data": [{"id": name} for name in models]}),
            (self.client.embed_text, ("museum",), embedding_payload()),
            (self.client.transcribe, (b"audio",), {"text": "ok"}),
            (self.client.chat, ([],), {"choices": [{"message": {"content": "ok"}}]}),
        ):
            with self.subTest(function=function.__name__):
                self.respond(payload)
                with gateway.request_budget(10) as budget:
                    def parse(content):
                        budget.cancelled.set()
                        return payload
                    with mock.patch.object(self.client, "_json", side_effect=parse):
                        self.assert_error(504, function, *args)
        with gateway.request_budget(10) as budget:
            def speech_body(*args, **kwargs):
                budget.cancelled.set()
                return wav_bytes()
            with mock.patch.object(self.client, "_request", side_effect=speech_body):
                self.assert_error(504, self.client.speech, "hello")

    def test_public_raw_read1_decodes_and_does_not_treat_empty_output_as_eof(self):
        response = self.respond({})
        response.raw = types.SimpleNamespace(
            read1=mock.Mock(side_effect=[b"", b"{}", b""]),
            read=mock.Mock(side_effect=AssertionError("Use supported read1")),
            isclosed=mock.Mock(side_effect=[False, True]),
        )
        with mock.patch.object(gateway, "_response_socket", return_value=None):
            self.assertEqual(self.client._request("/models"), b"{}")
        response.raw.read1.assert_has_calls([mock.call(65536, decode_content=True)] * 3)
        response.raw.read.assert_not_called()
        response.close.assert_called_once_with()

    def test_unknown_live_transport_fails_closed(self):
        response = self.respond({})
        response.raw = types.SimpleNamespace(read1=mock.Mock())
        self.assert_error(502, self.client._request, "/models")
        response.raw.read1.assert_not_called()
        response.close.assert_called_once_with()
        self.assert_slot_available()

    def test_raw_and_close_errors_are_sanitized_without_retry(self):
        for exception_type in (gateway.HTTPError, OSError, ValueError):
            with self.subTest(exception_type=exception_type.__name__):
                response = self.respond({})
                self.session.request.reset_mock()
                response.raw.read1 = mock.Mock(side_effect=exception_type(KEY + PRIVATE_BODY))
                response.close.side_effect = OSError(KEY + PRIVATE_BODY)
                self.assert_error(502, self.client._request, "/models")
                self.session.request.assert_called_once()
                response.close.assert_called_once_with()
                self.assert_slot_available()


class LoopbackBodyTests(unittest.TestCase):
    """Real sockets, never external hosts; fixtures remain unfinished at cutoff."""

    def setUp(self):
        self.stop = threading.Event()
        self.body_started = threading.Event()
        self.read_started = threading.Event()
        self.workers = []
        self.watchdogs = []
        self.transports = []
        self.mode = "stalled"
        self.body = b"{}"
        self.request_count = 0
        case = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_GET(self):
                case.request_count += 1
                self.close_connection = True  # No second header read after deliberate shutdown.
                try:
                    self.send_response(503 if case.mode == "retry" else 200)
                    if case.mode == "connection_close":
                        self.send_header("Connection", "close")
                    if case.mode == "chunked":
                        self.send_header("Transfer-Encoding", "chunked")
                    elif case.mode == "retry":
                        self.send_header("Content-Length", "0")
                    else:
                        self.send_header("Content-Length", str(
                            len(case.body) if case.mode in ("complete", "gzip") else 4096))
                    if case.mode == "gzip":
                        self.send_header("Content-Encoding", "gzip")
                    self.end_headers()
                    if case.mode == "retry":
                        return
                    if case.mode in ("complete", "gzip"):
                        self.wfile.write(case.body)
                        self.wfile.flush()
                        return
                    if case.mode == "chunked":
                        self.wfile.write(b"1000\r\n")  # Intentionally incomplete chunk.
                    self.wfile.write(b"x")
                    self.wfile.flush()
                    case.body_started.set()
                    while not case.stop.wait(0.01):
                        if case.mode == "slow":
                            self.wfile.write(b"x")  # Far less than 64 KiB; never an idle timeout.
                            self.wfile.flush()
                except OSError:
                    pass  # The watchdog deliberately disconnects the reader.

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server_thread = threading.Thread(
            target=lambda: self.server.serve_forever(poll_interval=0.02), daemon=True)
        self.server_thread.start()
        self.addCleanup(self.cleanup_server)
        address = self.server.server_address
        self.client = gateway.GatewayClient("http://127.0.0.1:%s/v1" % address[1], KEY)

        # Even a regression using another HTTP entry point cannot reach DNS or
        # any socket other than this particular in-process fixture.
        def guard_connect(original):
            def connect(sock, destination):
                if destination != address:
                    raise AssertionError("Only the fixture loopback socket is allowed")
                return original(sock, destination)
            return connect

        original_lookup = socket.getaddrinfo
        def lookup(host, port, *args, **kwargs):
            if (host, port) != address:
                raise AssertionError("External DNS/network forbidden")
            return original_lookup(host, port, *args, **kwargs)

        for target, replacement in (
            ("socket.socket.connect", guard_connect(socket.socket.connect)),
            ("socket.socket.connect_ex", guard_connect(socket.socket.connect_ex)),
            ("socket.getaddrinfo", lookup),
        ):
            patcher = mock.patch(target, new=replacement)
            patcher.start()
            self.addCleanup(patcher.stop)

        original_watchdog = gateway._BodyWatchdog
        def watchdog(*args):
            result = original_watchdog(*args)
            self.watchdogs.append(result)
            self.transports.append(result.transport)
            return result
        patcher = mock.patch.object(gateway, "_BodyWatchdog", side_effect=watchdog)
        patcher.start()
        self.addCleanup(patcher.stop)

        reader_name = "read1" if hasattr(HTTPResponse, "read1") else "read"
        original_read = getattr(HTTPResponse, reader_name)
        def read(raw, *args, **kwargs):
            self.read_started.set()  # Cancel only once the actual transport reader is entered.
            return original_read(raw, *args, **kwargs)
        patcher = mock.patch.object(HTTPResponse, reader_name, new=read)
        patcher.start()
        self.addCleanup(patcher.stop)

    def wait_for_body_read(self):
        self.assertTrue(self.body_started.wait(1))
        self.assertTrue(self.read_started.wait(1), "Client never entered its body reader")

    def cleanup_server(self):
        self.stop.set()
        self.server.shutdown()
        self.server.server_close()
        self.server_thread.join(timeout=2)
        for worker in self.workers:
            worker.join(timeout=2)
            self.assertFalse(worker.is_alive(), "Body reader leaked after fixture cleanup")

    def start_request(self):
        done, result = threading.Event(), []
        context = contextvars.copy_context()
        def request():
            try:
                result.append(context.run(self.client._request, "/models", method="GET"))
            except Exception as error:
                result.append(error)
            finally:
                done.set()
        worker = threading.Thread(target=request, daemon=True)
        self.workers.append(worker)
        worker.start()
        return done, result

    def assert_interrupted(self, done, result, timeout):
        self.assertTrue(done.wait(timeout), "Actual reader did not stop within cutoff tolerance")
        self.assertFalse(self.stop.is_set(), "Fixture must still be stalled/slow")
        self.assertEqual(len(result), 1)
        self.assertIsInstance(result[0], gateway.GatewayError)
        self.assertEqual(result[0].status_code, 504)
        rendered = "".join(traceback.format_exception(type(result[0]), result[0], result[0].__traceback__))
        self.assertNotIn(KEY, rendered)
        self.assertNotIn(PRIVATE_BODY, rendered)
        self.assertEqual(self.request_count, 1, "Interrupted bodies must not be retried")
        self.assertTrue(self.watchdogs)
        self.assertTrue(all(not item.thread.is_alive() for item in self.watchdogs))
        self.assertTrue(all(transport.fileno() == -1 for transport in self.transports))
        self.assertTrue(self.client._slot.acquire(blocking=False), "Semaphore leaked")
        self.client._slot.release()

    def test_slow_sub_64k_body_is_interrupted_at_absolute_deadline(self):
        self.mode = "slow"
        with gateway.request_budget(0.4) as budget:
            done, result = self.start_request()
            self.wait_for_body_read()
            self.assert_interrupted(done, result, 1)
            self.assertLess(time.monotonic(), budget.expires_at + 0.5)

    def test_stalled_body_is_interrupted_at_absolute_deadline(self):
        with gateway.request_budget(0.4) as budget:
            done, result = self.start_request()
            self.wait_for_body_read()
            self.assert_interrupted(done, result, 1)
            self.assertLess(time.monotonic(), budget.expires_at + 0.5)

    def test_incomplete_chunked_body_is_interrupted_at_deadline(self):
        self.mode = "chunked"
        with gateway.request_budget(0.4) as budget:
            done, result = self.start_request()
            self.wait_for_body_read()
            self.assert_interrupted(done, result, 1)
            self.assertLess(time.monotonic(), budget.expires_at + 0.5)

    def test_stalled_body_cancellation_interrupts_transport_and_worker(self):
        with gateway.request_budget(10) as budget:
            done, result = self.start_request()
            self.wait_for_body_read()
            cancelled_at = time.monotonic()
            budget.cancelled.set()
            self.assert_interrupted(done, result, 0.5)
            self.assertLess(time.monotonic() - cancelled_at, 0.5)

    def test_scope_exit_cancels_copied_worker_context(self):
        with gateway.request_budget(10) as budget:
            done, result = self.start_request()
            self.wait_for_body_read()
        self.assertTrue(budget.cancelled.is_set())
        self.assert_interrupted(done, result, 0.5)

    def test_slow_body_cancellation_interrupts_transport(self):
        self.mode = "slow"
        with gateway.request_budget(10) as budget:
            done, result = self.start_request()
            self.wait_for_body_read()
            budget.cancelled.set()
            self.assert_interrupted(done, result, 0.5)

    def test_connection_close_socket_lookup_can_interrupt_stalled_body(self):
        self.mode = "connection_close"
        with gateway.request_budget(10) as budget:
            done, result = self.start_request()
            self.wait_for_body_read()
            budget.cancelled.set()
            self.assert_interrupted(done, result, 0.5)

    def test_implicit_budget_also_interrupts_continuously_slow_body(self):
        self.mode = "slow"
        self.client = gateway.GatewayClient(self.client.base_url, KEY, timeout=1, attempts=1)
        started = time.monotonic()
        done, result = self.start_request()
        self.wait_for_body_read()
        self.assert_interrupted(done, result, 1.5)
        self.assertLess(time.monotonic() - started, 1.5)

    def test_cancelled_backoff_does_not_make_second_remote_request(self):
        self.mode = "retry"
        waiting = threading.Event()
        original_wait = self.client._wait_for_retry
        def wait(seconds):
            waiting.set()
            original_wait(seconds)
        with mock.patch.object(self.client, "_wait_for_retry", side_effect=wait):
            with gateway.request_budget(10) as budget:
                done, result = self.start_request()
                self.assertTrue(waiting.wait(1))
                budget.cancelled.set()
                self.assertTrue(done.wait(0.5))
        self.assertIsInstance(result[0], gateway.GatewayError)
        self.assertEqual(result[0].status_code, 504)
        self.assertEqual(self.request_count, 1)
        self.assertTrue(self.client._slot.acquire(blocking=False))
        self.client._slot.release()

    def test_complete_and_compressed_bodies_preserve_bounded_bytes(self):
        for mode in ("complete", "gzip"):
            with self.subTest(mode=mode):
                self.mode = mode
                self.body = gzip.compress(b"{}") if mode == "gzip" else b"{}"
                with gateway.request_budget(2):
                    self.assertEqual(self.client._request("/models", method="GET"), b"{}")
        self.assertEqual(self.request_count, 2)
        self.assertTrue(all(not item.thread.is_alive() for item in self.watchdogs))


if __name__ == "__main__":
    unittest.main(verbosity=2)
