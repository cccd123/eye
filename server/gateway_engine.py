import asyncio
import io
import json
import re
import subprocess
import uuid
import wave
from pathlib import Path

import imageio_ffmpeg

import config
import qa
from engine import _Base, MAX_CONTEXT_CHARS
from gateway_client import GatewayClient, GatewayError
from gateway_index import GatewayIndex

# The PATH ffmpeg may omit MP3 encoding; the bundled binary includes libmp3lame.
FFMPEG = imageio_ffmpeg.get_ffmpeg_exe()


class GatewayEngine(_Base):
    def __init__(self):
        if not FFMPEG:
            raise RuntimeError('统一服务模式需要 imageio-ffmpeg，请安装 requirements-gateway.txt')
        self.client = GatewayClient.from_env()
        self.client.check_models()
        if config.GATEWAY_INDEX:
            path = Path(config.GATEWAY_INDEX).resolve()
        else:
            pointer = config.GATEWAY_ROOT / 'active.json'
            if not pointer.is_file():
                raise RuntimeError('统一服务索引未激活，请先运行 rebuild_gateway_index.py 并完成测试')
            active = json.loads(pointer.read_text(encoding='utf-8'))
            path = (config.GATEWAY_ROOT / active['build_id']).resolve()
            if path.parent != config.GATEWAY_ROOT.resolve():
                raise RuntimeError('统一服务索引指针越界')
        self.index = GatewayIndex(path)
        self.index_path = path

    def recognize(self, pil_image):
        return self.index.recognize_embedding(self.client.embed_image(pil_image))

    def retrieve(self, artifact, question):
        return self.index.retrieve(artifact, question, self.client.embed_text)[:MAX_CONTEXT_CHARS]

    def artifact_names(self):
        return self.index.artifact_names()

    def chat(self, messages, temperature=0.3, max_tokens=1024):
        return self.client.chat(messages, temperature, max_tokens)

    def transcribe(self, audio_bytes, filename='recording.wav', content_type='audio/wav'):
        if not audio_bytes or len(audio_bytes) > 32 * 1024 * 1024:
            raise GatewayError('录音为空或超过 32 MiB', 422)
        try:
            converted = subprocess.run([FFMPEG, '-loglevel', 'error', '-protocol_whitelist', 'pipe', '-i', 'pipe:0',
                '-t', '31', '-ar', '16000', '-ac', '1', '-f', 'wav', 'pipe:1'],
                input=audio_bytes, capture_output=True, check=True, timeout=15).stdout
            with wave.open(io.BytesIO(converted)) as audio:
                frames = audio.readframes(31 * 16000)
                duration = len(frames) / (audio.getsampwidth() * audio.getnchannels() * audio.getframerate())
                if duration > 30:
                    raise GatewayError('本项目单次语音提问最多 30 秒，请缩短录音', 422)
                output = io.BytesIO()
                with wave.open(output, 'wb') as target:
                    target.setnchannels(1)
                    target.setsampwidth(2)
                    target.setframerate(16000)
                    target.writeframes(frames)
        except (subprocess.SubprocessError, wave.Error, EOFError):
            raise GatewayError('无法解码录音，请上传有效音频', 422) from None
        return qa.to_simplified(self.client.transcribe(output.getvalue()))

    def _synthesize(self, text, fmt):
        parts, current = [], ''
        for sentence in re.findall(r'[^。！？!?；;]+[。！？!?；;]?|[。！？!?；;]', text):
            if current and len(current) + len(sentence) > 100:
                parts.append(current)
                current = ''
            while len(sentence) > 100:
                parts.append(sentence[:100])
                sentence = sentence[100:]
            current += sentence
        if current:
            parts.append(current)
        if not parts:
            raise GatewayError('朗读文字不能为空', 422)
        frames, params = [], None
        for part in parts:
            content = self.client.speech(part)
            try:
                with wave.open(io.BytesIO(content)) as audio:
                    current_params = (audio.getnchannels(), audio.getsampwidth(), audio.getframerate())
                    if params is not None and current_params != params:
                        raise wave.Error('inconsistent audio format')
                    params = current_params
                    frames.append(audio.readframes(audio.getnframes()))
            except (wave.Error, EOFError):
                raise GatewayError('语音服务返回的 WAV 内容无效', 502) from None
        output = io.BytesIO()
        with wave.open(output, 'wb') as audio:
            audio.setnchannels(params[0])
            audio.setsampwidth(params[1])
            audio.setframerate(params[2])
            audio.writeframes(b''.join(frames))
        self.client._remaining()
        path = config.AUDIO_DIR / f'{uuid.uuid4().hex}.{fmt}'
        command = [FFMPEG, '-y', '-loglevel', 'error', '-i', 'pipe:0', '-ar', '16000', '-ac', '1']
        if fmt == 'wav':
            command += ['-c:a', 'pcm_s16le']
        else:
            command += ['-c:a', 'libmp3lame']
        try:
            subprocess.run(command + [str(path)], input=output.getvalue(),
                           capture_output=True, check=True, timeout=min(15, self.client._remaining()))
            self.client._remaining()
        except GatewayError:
            path.unlink(missing_ok=True)
            raise
        except subprocess.SubprocessError:
            path.unlink(missing_ok=True)
            raise GatewayError('语音转码失败，请检查本机 ffmpeg', 502) from None
        return path

    async def synthesize(self, text, persona_key, fmt='mp3'):
        return await asyncio.to_thread(self._synthesize, text, 'wav' if fmt == 'wav' else 'mp3')

    def stats(self):
        return {'backend': 'gateway', 'image_db_count': self.index.img_col.count(),
                'text_db_count': self.index.txt_col.count(), 'asr': self.client.asr_model,
                'device': 'institute-gateway', 'llm': self.client.chat_model,
                'embedding': self.client.embedding_model, 'dimension': 2048,
                'tts': self.client.tts_model, 'index_build': self.index_path.name}
