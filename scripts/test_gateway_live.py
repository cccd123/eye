import argparse
import io
import json
from pathlib import Path
import subprocess
import sys
import time
import wave

import imageio_ffmpeg
from PIL import Image
import requests


def main():
    parser = argparse.ArgumentParser(description='Run public/synthetic museum cases against a test backend')
    parser.add_argument('--url', default='http://127.0.0.1:8001')
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    base = Path(__file__).resolve().parents[1] / 'data'
    results = []
    session = requests.Session()
    session.trust_env = False

    def request(path, *, data=None, json=None, files=None, expected=200):
        response = session.request('GET' if data is None and json is None and files is None else 'POST',
            args.url + path, data=data, json=json, files=files, timeout=85)
        if response.status_code != expected:
            raise AssertionError(f'{path}: HTTP {response.status_code}, expected {expected}; {response.text[:180]}')
        return response

    def case(name, fn):
        start = time.monotonic()
        try:
            details = fn()
            result = {'case': name, 'ok': True, 'seconds': round(time.monotonic() - start, 2), 'details': details}
        except Exception as error:
            result = {'case': name, 'ok': False, 'seconds': round(time.monotonic() - start, 2),
                      'error': str(error)}
        results.append(result)
        print(json.dumps(result, ensure_ascii=False), flush=True)

    def health():
        data = request('/api/health').json()
        assert data['mock'] is False
        assert data['models']['backend'] == 'gateway'
        assert data['models']['dimension'] == 2048
        assert data['models']['image_db_count'] == 28
        assert data['models']['text_db_count'] == 672
        return data['models']

    artifact = '竹根雕牧童臥牛'

    def manual():
        result = request('/api/ask', data={'artifact_name': artifact, 'question': '这件文物是什么材料做的？',
                         'device_id': 'gateway-live-manual', 'source': 'synthetic-test'}).json()
        assert result['status'] == 'ok'
        assert result['answer'] and '竹' in result['answer']
        assert '没有找到明确的说法' not in result['answer'] and '暂时没能生成讲解' not in result['answer']
        assert result['audio_url']
        return {'answer': result['answer'], 'timing': result['timing']}

    def followup():
        result = request('/api/ask', data={'question': '它表现了什么场景？',
                         'device_id': 'gateway-live-manual', 'source': 'synthetic-test'}).json()
        assert result['status'] == 'ok' and result['artifact_name'] == artifact
        assert result['answer']
        return {'answer': result['answer'], 'timing': result['timing']}

    audio = None

    def speech():
        nonlocal audio
        audio = request('/api/speak?format=wav', json={'text': '这件文物是什么年代的？'}).content
        with wave.open(io.BytesIO(audio)) as wav:
            assert wav.getframerate() == 16000 and wav.getnchannels() == 1 and wav.getsampwidth() == 2
            duration = wav.getnframes() / 16000
            assert duration > 0
        return {'sample_rate': 16000, 'channels': 1, 'seconds_audio': duration}

    def asr(fmt):
        assert audio is not None, 'TTS fixture failed'
        if fmt == 'wav':
            content = audio
        else:
            command = [imageio_ffmpeg.get_ffmpeg_exe(), '-loglevel', 'error', '-i', 'pipe:0']
            if fmt == 'webm':
                command += ['-c:a', 'libopus', '-f', 'webm']
            elif fmt == 'm4a':
                command += ['-c:a', 'aac', '-f', 'mp4', '-movflags', 'frag_keyframe+empty_moov']
            else:
                command += ['-c:a', 'libmp3lame', '-f', 'mp3']
            content = subprocess.run(command + ['pipe:1'], input=audio, capture_output=True,
                                     check=True, timeout=15).stdout
        result = request('/api/asr', files={'audio': ('demo.' + fmt, content, 'application/octet-stream')}).json()
        assert '年代' in result['text'], result
        return result

    def voice_ask():
        assert audio is not None
        result = request('/api/ask', files={'audio': ('question.wav', audio, 'audio/wav')},
                         data={'artifact_name': artifact, 'device_id': 'gateway-live-voice', 'source': 'synthetic-test'}).json()
        assert result['status'] == 'ok' and '年代' in result['question']
        return {'question': result['question'], 'answer': result['answer'], 'timing': result['timing']}

    def photo():
        image = next((base / 'knowledge_base' / 'images').glob('竹根雕牧童臥牛*.jpg'), None)
        if image is None:
            image = next((base / 'knowledge_base' / 'images').glob('竹根雕牧童臥牛*'))
        with image.open('rb') as upload:
            result = request('/api/ask', files={'image': (image.name, upload, 'image/jpeg')},
                             data={'device_id': 'gateway-live-photo', 'source': 'public-catalog-test'}).json()
        assert result['status'] in ('ok', 'uncertain'), result
        assert result['artifact_name'] == artifact or result['guess'] == artifact, result
        return {'status': result['status'], 'confidence': result['confidence'], 'answer': result['answer'], 'timing': result['timing']}

    def unknown_image():
        buf = io.BytesIO()
        Image.new('RGB', (300, 300), 'blue').save(buf, format='JPEG')
        result = request('/api/ask', files={'image': ('blue.jpg', buf.getvalue(), 'image/jpeg')},
                         data={'device_id': 'gateway-live-unknown', 'source': 'synthetic-test'}).json()
        assert result['status'] in ('not_recognized', 'uncertain'), result
        return {'status': result['status'], 'confidence': result['confidence']}

    def missing_document():
        result = request('/api/ask', data={'artifact_name': '銅貫耳瓶', 'question': '介绍一下',
                         'device_id': 'gateway-live-no-text', 'source': 'public-catalog-test'}).json()
        assert result['answer'] == '知识库里还没有这件展品的资料。', result
        return {'answer': result['answer']}

    def app_page():
        assert '<html' in request('/app/').text.lower()
        return {'html': True}

    def long_audio():
        output = io.BytesIO()
        with wave.open(output, 'wb') as wav:
            wav.setnchannels(1)
            wav.setsampwidth(2)
            wav.setframerate(16000)
            wav.writeframes(b'\x00\x00' * (32 * 16000))
        result = request('/api/asr', files={'audio': ('long.wav', output.getvalue(), 'audio/wav')}, expected=422)
        return {'status': result.status_code}

    case('health_real_gateway_and_counts', health)
    case('missing_document_no_fabrication', missing_document)
    case('manual_artifact_material_question', manual)
    case('followup_keeps_artifact', followup)
    case('tts_wav_16khz_mono', speech)
    for fmt in ('wav', 'mp3', 'webm', 'm4a'):
        case('asr_' + fmt, lambda fmt=fmt: asr(fmt))
    case('voice_question_end_to_end', voice_ask)
    case('public_catalog_photo_end_to_end', photo)
    case('unrelated_synthetic_image', unknown_image)
    case('invalid_audio_422', lambda: {'status': request('/api/asr', files={'audio': ('bad.wav', b'bad audio', 'audio/wav')}, expected=422).status_code})
    case('invalid_image_400', lambda: {'status': request('/api/recognize', files={'file': ('bad.jpg', b'bad image', 'image/jpeg')}, expected=400).status_code})
    case('empty_audio_422', lambda: {'status': request('/api/asr', files={'audio': ('empty.wav', b'', 'audio/wav')}, expected=422).status_code})
    case('audio_over_30_seconds_422', long_audio)
    case('heartbeat', lambda: request('/api/device/heartbeat', json={'device_id': 'gateway-live-photo'}).json())
    case('app_page', app_page)
    if args.output:
        args.output.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding='utf-8')
    session.close()
    raise SystemExit(0 if all(r['ok'] for r in results) else 1)


if __name__ == '__main__':
    main()
