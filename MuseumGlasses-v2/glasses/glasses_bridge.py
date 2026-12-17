# -*- coding: utf-8 -*-
"""
glasses_bridge.py —— 电脑当桥：让眼镜拍一张 → 拉到电脑 → 识别讲解 → 播放语音

原理（从眼镜的启动日志读出来的）：
  这块板子每次开机都会自动进入 PHOTO 模式并拍一张照片，存到 /mnt/UDISK。
  所以「重启眼镜」就等于「拍一张」。重启要等几十秒，演示时请提前说明。

放置位置：D:\\MuseumGlasses\\MuseumGlasses-v2\\glasses\\glasses_bridge.py
（和 platform-tools 同级。和 glasses_bridge_test.py 互不影响。）

先决条件：服务器已启动；adb devices 能看到眼镜。

用法：
  D:\\Anaconda3\\envs\\museum\\python.exe glasses_bridge.py            # 重启拍照 → 识别 → 播放
  D:\\Anaconda3\\envs\\museum\\python.exe glasses_bridge.py --loop     # 每次按回车拍一张，循环演示

注意：脚本会先把眼镜里旧的 jpg 移到 /mnt/UDISK/old/（不删除），
      这样重启后出现的 jpg 一定是刚拍的。
"""
import os
import re
import sys
import time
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

ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")


def adb_try(*args, timeout=30):
    """运行 adb，不抛异常，返回 (返回码, 输出文字)。"""
    try:
        r = subprocess.run([ADB, *args], capture_output=True, text=True,
                           encoding="utf-8", errors="replace", timeout=timeout)
        return r.returncode, ANSI.sub("", r.stdout + r.stderr)
    except subprocess.TimeoutExpired:
        return -1, "timeout"


def adb(*args, timeout=30):
    rc, out = adb_try(*args, timeout=timeout)
    if rc != 0:
        raise RuntimeError(f"adb {' '.join(args)} 失败：{out.strip()}")
    return out


def list_new_photos():
    rc, out = adb_try("shell", f"ls -t {REMOTE_DIR}/*.jpg", timeout=10)
    if rc != 0:
        return []
    return [l.strip() for l in out.splitlines() if l.strip().endswith(".jpg")]


def capture():
    """重启眼镜，等它开机自动拍照，返回电脑上的照片路径。"""
    print("1/4 确认眼镜在线……")
    if "device" not in adb("get-state").strip():
        raise RuntimeError("找不到眼镜，请先 adb devices 检查连接")

    print("2/4 把旧照片移到 old/ 并同步存储……")
    adb_try("shell", "sync")
    adb_try("shell", f"mkdir -p {REMOTE_DIR}/old; mv {REMOTE_DIR}/*.jpg {REMOTE_DIR}/old/ 2>/dev/null; sync; true")

    print("3/4 重启眼镜（开机会自动拍照），请稍候……")
    adb_try("reboot")
    time.sleep(8)                      # 等它真正断开，避免读到旧连接
    adb_try("wait-for-device", timeout=120)

    t0 = time.time()
    photos = []
    while time.time() - t0 < 90:       # 最多再等 90 秒让存储挂载、照片写完
        photos = list_new_photos()
        if photos:
            break
        time.sleep(2)
    if not photos:
        raise RuntimeError("重启后 90 秒内没有出现新照片（存储可能没挂载上，见 adb shell df）")
    time.sleep(2)                      # 给照片写入留点时间
    photos = list_new_photos()

    remote = photos[0]
    local = OUT / (time.strftime("%H%M%S_") + os.path.basename(remote))
    print(f"4/4 拉取 {remote} → {local}")
    adb("pull", remote, str(local), timeout=60)
    return local


def ask_server(photo):
    print("发送给服务器识别……")
    with open(photo, "rb") as f:
        resp = requests.post(
            f"{SERVER}/api/ask",
            files={"image": (photo.name, f, "image/jpeg")},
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
        os.startfile(str(audio_file))  # 系统默认播放器（仅 Windows）


def once():
    photo = capture()
    ask_server(photo)


def main():
    if "--loop" in sys.argv:
        while True:
            input("\n把眼镜对准展品，按回车拍照（Ctrl+C 退出）……")
            try:
                once()
            except Exception as e:
                print("出错：", e)
    else:
        once()


if __name__ == "__main__":
    main()
