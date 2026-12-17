# -*- coding: utf-8 -*-
"""
glasses_bridge_test.py —— 第一步联调：从眼镜里拿一张照片，发给电脑上的服务器识别并讲解。

放置位置：D:\\MuseumGlasses\\MuseumGlasses-v2\\glasses\\glasses_bridge_test.py
（和 platform-tools 文件夹同级，脚本会自动找到里面的 adb.exe）

先决条件：
  1. 服务器已经启动（start_server.bat 或 start_mock.bat）
  2. adb devices 能看到眼镜

用法（用 museum 环境的 python 运行）：
  D:\\Anaconda3\\envs\\museum\\python.exe glasses_bridge_test.py            # 列出照片，默认取列表第一张
  D:\\Anaconda3\\envs\\museum\\python.exe glasses_bridge_test.py 3          # 取列表第 3 张
  D:\\Anaconda3\\envs\\museum\\python.exe glasses_bridge_test.py 文件名.jpg  # 指定文件名
"""
import os
import sys
import pathlib
import subprocess

import requests

HERE = pathlib.Path(__file__).resolve().parent
ADB = str(HERE / "platform-tools" / "adb.exe")
SERVER = "http://localhost:8000"
REMOTE_DIR = "/mnt/UDISK"
DEVICE_ID = "glasses-01"
OUT = HERE / "pulled"
OUT.mkdir(exist_ok=True)


def adb(*args):
    r = subprocess.run([ADB, *args], capture_output=True, text=True,
                       encoding="utf-8", errors="replace")
    if r.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} 失败：{r.stderr.strip() or r.stdout.strip()}")
    return r.stdout


def list_photos():
    # 眼镜时钟不准（1970 年），所以「最新」不一定可靠，请以画面为准
    out = adb("shell", f"ls -t {REMOTE_DIR}/*.jpg")
    return [line.strip() for line in out.splitlines() if line.strip().endswith(".jpg")]


def main():
    photos = list_photos()
    if not photos:
        sys.exit("眼镜里没有找到 jpg 照片")

    print("眼镜里的照片：")
    for i, p in enumerate(photos, 1):
        print(f"  {i:2d}. {os.path.basename(p)}")

    choice = sys.argv[1] if len(sys.argv) > 1 else "1"
    if choice.isdigit():
        remote = photos[int(choice) - 1]
    else:
        remote = f"{REMOTE_DIR}/{choice}"
    local = OUT / os.path.basename(remote)

    print(f"\n拉取 {remote} → {local}")
    adb("pull", remote, str(local))

    print("发送给服务器识别……")
    with open(local, "rb") as f:
        resp = requests.post(
            f"{SERVER}/api/ask",
            files={"image": (local.name, f, "image/jpeg")},
            data={"device_id": DEVICE_ID, "source": "glasses-bridge"},
            timeout=180,
        )
    resp.raise_for_status()
    r = resp.json()

    print("\n=== 结果 ===")
    print("状态：", r.get("status"))
    print("展品：", r.get("artifact_display"), "  置信度：", r.get("confidence"))
    print("讲解：", r.get("answer"))
    print("耗时：", r.get("timing"))

    audio_url = r.get("audio_url")
    if audio_url:
        audio_file = OUT / "reply.mp3"
        audio_file.write_bytes(requests.get(SERVER + audio_url, timeout=60).content)
        print("播放语音：", audio_file)
        os.startfile(str(audio_file))  # 用系统默认播放器播放（仅 Windows）


if __name__ == "__main__":
    main()
