import base64
import contextlib
import contextvars
import io
import json
import math
import os
import random
import socket
import threading
import time
import wave
from email.utils import parsedate_to_datetime
from urllib.parse import urlsplit

import requests
from urllib3.exceptions import HTTPError
from PIL import ImageOps


_deadline = contextvars.ContextVar('model_deadline', default=None)
_budget = contextvars.ContextVar('model_request_budget', default=None)
DIMENSION = 2048
PIPELINE = 'qwen-vl-rgb-jpeg-v1'
MAX_RESPONSE_BYTES = 33 * 1024 * 1024
_CANCEL_POLL_SECONDS = 0.02


class GatewayError(RuntimeError):
    def __init__(self, message, status_code=503, upstream_status=None):
        super().__init__(message)
        self.status_code = status_code
        self.upstream_status = upstream_status


class RequestBudget:
    def __init__(self, expires_at):
        self.expires_at = expires_at
        self.cancelled = threading.Event()


@contextlib.contextmanager
def request_budget(seconds=75):
    budget = RequestBudget(time.monotonic() + seconds)
    token = _deadline.set(budget.expires_at)
    budget_token = _budget.set(budget)
    try:
        yield budget
    finally:
        # Copied worker contexts retain this same event after middleware exits.
        budget.cancelled.set()
        _budget.reset(budget_token)
        _deadline.reset(token)


def _response_socket(raw):
    # Unknown transports fail closed because Requests exposes no public socket-abort API.
    connection = getattr(raw, '_connection', None)
    transport = getattr(connection, 'sock', None)
    if not isinstance(transport, socket.socket):
        fp = getattr(getattr(raw, '_fp', None), 'fp', None)
        transport = getattr(getattr(fp, 'raw', None), '_sock', None)
    if isinstance(transport, socket.socket):
        return transport
    if isinstance(raw, io.BytesIO):
        return None  # Already buffered; no blocking transport to interrupt.
    raise GatewayError('模型服务传输不支持安全中断', 502)


class _BodyWatchdog:
    def __init__(self, transport, expires_at, budget):
        self.transport = transport
        self.expires_at = expires_at
        self.cancelled = budget.cancelled if budget is not None else threading.Event()
        self.done = threading.Event()
        self.thread = threading.Thread(target=self._run, name='gateway-body-watchdog', daemon=True)

    def _run(self):
        while not self.done.is_set():
            left = self.expires_at - time.monotonic()
            if left <= 0 or self.cancelled.is_set():
                # Response.close() can wait on the buffered reader's lock.
                try:
                    self.transport.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass  # EOF/close may have won the race.
                # Windows buffered readers need descriptor closure, not just shutdown, to wake reliably.
                try:
                    descriptor = self.transport.detach()
                    if descriptor != -1:
                        socket.close(descriptor)
                except OSError:
                    pass
                return
            self.done.wait(min(left, _CANCEL_POLL_SECONDS))

    def stop(self):
        self.done.set()
        self.thread.join()  # Never let an old watchdog interrupt a reused socket.


def image_bytes(image):
    image = ImageOps.exif_transpose(image).convert('RGB')
    image.thumbnail((512, 512))
    out = io.BytesIO()
    image.save(out, format='JPEG', quality=90)
    return out.getvalue()


class GatewayClient:
    embedding_model = 'qwen3-vl-embedding-2b'
    asr_model = 'qwen3-asr-1.7b'
    chat_model = 'qwen3.8-27b'
    tts_model = 'qwen3-tts-1.7b'

    def __init__(self, base_url, api_key, timeout=45, attempts=2):
        if any(c.isspace() or ord(c) < 32 or ord(c) == 127 for c in base_url):
            raise ValueError('模型地址不得包含空白或控制字符')
        parsed = urlsplit(base_url)
        secure = parsed.scheme == 'https' or (parsed.scheme == 'http' and
                  parsed.hostname in ('127.0.0.1', 'localhost', '::1'))
        if not secure or not parsed.hostname or parsed.username is not None or parsed.password is not None or parsed.query or parsed.fragment:
            raise ValueError('模型地址必须是 HTTPS 或本机 SSH 隧道，禁止公网明文 HTTP')
        if parsed.path.rstrip('/') != '/v1':
            raise ValueError('模型 Base URL 必须以 /v1 结尾')
        if not api_key or '\n' in api_key or '\r' in api_key:
            raise ValueError('请设置 LITELLM_API_KEY；密钥不得写入源码')
        if not 1 <= timeout <= 180 or attempts not in (1, 2):
            raise ValueError('请求超时范围为 1–180 秒，最多尝试两次')
        self.base_url = base_url.rstrip('/')
        self._key = api_key
        self.timeout = timeout
        self.attempts = attempts
        self._slot = threading.BoundedSemaphore(1)

    @classmethod
    def from_env(cls):
        return cls(os.environ.get('MUSEUM_GATEWAY_BASE', 'http://127.0.0.1:14000/v1'),
                   os.environ.get('LITELLM_API_KEY', ''),
                   timeout=float(os.environ.get('MUSEUM_GATEWAY_TIMEOUT', '45')))

    def _remaining(self):
        budget = _budget.get()
        end = _deadline.get()
        left = end - time.monotonic() if end is not None else self.timeout
        if (budget is not None and budget.cancelled.is_set()) or left <= 0.05:
            raise GatewayError('模型处理超时，请稍后重试', 504) from None
        return min(left, self.timeout)

    def _request(self, path, *, json=None, files=None, data=None, method='POST'):
        # The watchdog covers bodies; DNS/connect/TLS/headers still use Requests timeouts.
        scope = (request_budget(self.timeout * self.attempts) if _deadline.get() is None
                 else contextlib.nullcontext())
        with scope:
            content = self._request_within_deadline(path, json, files, data, method)
            self._remaining()
            return content

    def _read_body(self, response):
        chunks, size, watchdog = [], 0, None
        try:
            self._remaining()
            raw = response.raw
            transport = _response_socket(raw)
            if transport is not None:
                watchdog = _BodyWatchdog(transport, _deadline.get(), _budget.get())
                watchdog.thread.start()
            # read1 avoids waiting for 64 KiB while decoded content trickles in.
            reader = getattr(raw, 'read1', None) or raw.read
            while True:
                self._remaining()
                chunk = (reader(64 * 1024) if isinstance(raw, io.BytesIO) else
                         reader(64 * 1024, decode_content=True))
                self._remaining()  # Shutdown may produce EOF instead of an exception.
                if not chunk:
                    # A decoder can consume wire bytes without yielding output.
                    if not isinstance(raw, io.BytesIO) and not raw.isclosed():
                        continue
                    break
                size += len(chunk)
                if size > MAX_RESPONSE_BYTES:
                    raise GatewayError('模型服务响应过大', 502)
                chunks.append(chunk)
            content = b''.join(chunks)
            self._remaining()
            return content
        except (requests.RequestException, HTTPError, OSError, ValueError):
            self._remaining()  # Deadline/cancellation takes precedence; suppress private details.
            raise GatewayError('模型服务响应中断，请稍后重试', 502) from None
        finally:
            if watchdog is not None:
                watchdog.stop()
            with contextlib.suppress(requests.RequestException, HTTPError, OSError, ValueError):
                response.close()

    def _wait_for_retry(self, seconds):
        budget = _budget.get()
        if budget is None:
            time.sleep(seconds)
        else:
            budget.cancelled.wait(seconds)
        self._remaining()

    def _request_within_deadline(self, path, json, files, data, method):
        if not self._slot.acquire(timeout=min(2, self._remaining())):
            raise GatewayError('本项目模型通道正忙，请稍后重试')
        try:
            with requests.Session() as session:
                session.trust_env = False
                for attempt in range(self.attempts):
                    wait = 0.5 * (2 ** attempt) + random.uniform(0, 0.2)
                    try:
                        remaining = self._remaining()
                        response = session.request(method, self.base_url + path,
                            headers={'Authorization': 'Bearer ' + self._key},
                            json=json, files=files, data=data, stream=True,
                            timeout=(min(5, remaining), remaining), allow_redirects=False)
                    except requests.Timeout:
                        raise GatewayError('模型服务响应超时，请稍后重试', 504) from None
                    except requests.ConnectionError:
                        if attempt + 1 == self.attempts:
                            raise GatewayError('无法连接模型服务，请检查 SSH 隧道或 HTTPS 入口') from None
                    except requests.RequestException:
                        raise GatewayError('模型请求失败，请检查服务配置') from None
                    else:
                        if 200 <= response.status_code < 300:
                            return self._read_body(response)
                        status = response.status_code
                        retry_after = response.headers.get('Retry-After', '')
                        with contextlib.suppress(requests.RequestException, HTTPError, OSError, ValueError):
                            response.close()
                        self._remaining()
                        if status in (401, 403):
                            raise GatewayError('模型服务鉴权失败，请检查项目密钥和模型权限', upstream_status=status)
                        if status not in (429, 502, 503, 504) or attempt + 1 == self.attempts:
                            message = '模型服务繁忙，请稍后重试' if status in (429, 502, 503, 504) else '模型服务拒绝请求，请检查输入和接口配置'
                            raise GatewayError(message, upstream_status=status)
                        try:
                            wait = max(wait, float(retry_after))
                        except ValueError:
                            try:
                                wait = max(wait, parsedate_to_datetime(retry_after).timestamp() - time.time())
                            except (TypeError, ValueError, OverflowError):
                                pass
                    if wait > 5 or wait >= self._remaining():
                        raise GatewayError('模型服务排队较长，请稍后重试')
                    self._wait_for_retry(wait)
        finally:
            self._slot.release()

    @staticmethod
    def _json(content):
        try:
            value = json.loads(content)
        except (ValueError, RecursionError):
            raise GatewayError('模型服务返回了无效 JSON', 502) from None
        if not isinstance(value, dict):
            raise GatewayError('模型服务响应格式不正确', 502)
        return value

    def check_models(self):
        payload = self._json(self._request('/models', method='GET'))
        try:
            allowed = {row['id'] for row in payload['data']}
        except (KeyError, TypeError):
            raise GatewayError('模型列表响应格式不正确', 502) from None
        expected = {self.embedding_model, self.asr_model, self.chat_model, self.tts_model}
        if not expected.issubset(allowed):
            raise GatewayError('项目密钥缺少模型权限：' + ', '.join(sorted(expected - allowed)))
        result = sorted(expected)
        self._remaining()
        return result

    def _embed(self, value):
        payload = self._json(self._request('/embeddings', json={
            'model': self.embedding_model, 'input': value, 'encoding_format': 'float'}))
        try:
            rows = payload['data']
            if not isinstance(rows, list) or len(rows) != 1:
                raise ValueError
            vector = rows[0]['embedding']
            if len(vector) != DIMENSION or any(isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v) for v in vector):
                raise ValueError
            norm = math.sqrt(sum(v * v for v in vector))
            if not math.isfinite(norm) or norm == 0:
                raise ValueError
        except (KeyError, TypeError, ValueError, OverflowError):
            raise GatewayError('嵌入响应必须为一个有效的 2048 维向量', 502) from None
        result = [v / norm for v in vector]
        self._remaining()
        return result

    def embed_text(self, text):
        if not isinstance(text, str) or not text.strip() or len(text) > 1200:
            raise GatewayError('嵌入文本须为 1–1200 字；长资料需先分块', 422)
        return self._embed(text)

    def embed_image(self, image):
        encoded = base64.b64encode(image_bytes(image)).decode('ascii')
        return self._embed([{'image': 'data:image/jpeg;base64,' + encoded}])

    def transcribe(self, content, filename='recording.wav', content_type='audio/wav'):
        if not content or len(content) > 32 * 1024 * 1024:
            raise GatewayError('录音为空或超过 32 MiB', 422)
        payload = self._json(self._request('/audio/transcriptions',
            files={'file': (filename, content, content_type)}, data={'model': self.asr_model}))
        text = payload.get('text')
        if not isinstance(text, str):
            raise GatewayError('语音转写响应缺少 text', 502)
        result = text.strip()
        self._remaining()
        return result

    def chat(self, messages, temperature=0.3, max_tokens=512):
        payload = self._json(self._request('/chat/completions', json={
            'model': self.chat_model, 'messages': messages, 'max_tokens': max_tokens,
            'temperature': temperature, 'stream': False}))
        try:
            choice = payload['choices'][0]
            text = choice['message']['content']
            if not isinstance(text, str) or not text.strip() or choice.get('finish_reason') == 'length':
                raise ValueError
        except (KeyError, IndexError, TypeError, ValueError):
            raise GatewayError('Chat 未返回完整正文；请检查推理模式和输出额度', 502) from None
        result = text.strip()
        self._remaining()
        return result

    def speech(self, text):
        if not text or len(text) > 150:
            raise GatewayError('语音合成每段须为 1–150 字', 422)
        content = self._request('/audio/speech', json={'model': self.tts_model,
            'input': text, 'voice': 'default', 'response_format': 'wav'})
        if len(content) > 32 * 1024 * 1024 or content[:4] != b'RIFF' or content[8:12] != b'WAVE':
            raise GatewayError('语音合成未返回有效 WAV', 502)
        try:
            with wave.open(io.BytesIO(content)) as audio:
                frames = audio.readframes(audio.getnframes())
                expected = audio.getnframes() * audio.getnchannels() * audio.getsampwidth()
                if not frames or len(frames) != expected:
                    raise wave.Error('incomplete audio')
        except (wave.Error, EOFError):
            raise GatewayError('语音合成返回了损坏或空白的 WAV', 502) from None
        self._remaining()
        return content
