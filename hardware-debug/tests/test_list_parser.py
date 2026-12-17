# -*- coding: utf-8 -*-
"""
V821 拍照文件列表解析器 —— 一致性测试（Java 版 GlassesApDownloader 的等价实现）

背景：设备 HTTP 目录接口 http://192.168.31.1:80/files/ 的返回格式，握手阶段
      无法从协议文档确定（原型固件可能返回 JSON、HTML 目录页或纯文本）。
      所以解析器必须同时容忍三种格式，并且绝不能把 HTML 垃圾当成文件名。

本文件既做测试，也是 Java 实现的“行为规格”。运行：
    python test_list_parser.py
"""
import json
import re
import sys
from urllib.parse import unquote

LIST_PATH = "/files/"
ALLOWED_EXT = {".jpg", ".jpeg", ".png", ".mp4", ".avi", ".mov", ".ts",
               ".wav", ".mp3", ".opus", ".pcm", ".m4a"}


def normalize(entry, base=LIST_PATH):
    """把列表里的一条记录归一化成绝对路径 /files/xxx.jpg"""
    if entry is None:
        return None
    name = unquote(str(entry)).strip().strip('"').strip("'")
    if not name or name in (".", "..", "/", "#"):
        return None
    # 绝对 http 链接
    if name.startswith("http://") or name.startswith("https://"):
        name = re.sub(r"^https?://[^/]+", "", name)
    # 去掉 query / fragment
    name = name.split("?")[0].split("#")[0]
    if not name:
        return None
    # 相对路径补全
    if not name.startswith("/"):
        name = base.rstrip("/") + "/" + name
    if "/../" in name or name.endswith("/"):
        return None
    if len(name) > 160:
        return None
    # 必须是我们认识的媒体后缀
    ext = ("." + name.rsplit(".", 1)[-1].lower()) if "." in name.rsplit("/", 1)[-1] else ""
    if ext not in ALLOWED_EXT:
        return None
    return name


def parse_list(body, base=LIST_PATH):
    """返回去重后的绝对路径列表（保持原顺序）"""
    out, seen = [], set()

    def push(v):
        p = normalize(v, base)
        if p and p not in seen:
            seen.add(p)
            out.append(p)

    if body is None:
        return out
    text = body.strip().lstrip("\ufeff")
    if not text:
        return out

    # 1) JSON（必须保持数组原有顺序，不能倒序）
    if text[0] in "[{":
        try:
            data = json.loads(text)

            def walk(node):
                if isinstance(node, str):
                    push(node)
                elif isinstance(node, list):
                    for item in node:
                        walk(item)
                elif isinstance(node, dict):
                    for key in ("name", "filename", "fileName", "file", "path", "url"):
                        if isinstance(node.get(key), str):
                            push(node[key])
                            return
                    for key in ("files", "list", "data", "items", "children", "entries"):
                        if key in node:
                            walk(node[key])
                            return

            walk(data)
            if out:
                return out
        except Exception:
            pass  # 落到 HTML / 文本分支

    # 2) HTML 目录页：<a href="...">
    for m in re.finditer(r"""href\s*=\s*["']([^"']+)["']""", text, re.I):
        push(m.group(1))
    if out:
        return out

    # 3) 纯文本：一行一个文件名（有些原型固件直接 printf 文件名）
    for line in re.split(r"[\r\n]+", text):
        line = line.strip()
        if not line:
            continue
        # 允许 "20250820192930000.jpg  12345" 这种带大小的行
        token = line.split()[0] if " " in line else line
        push(token)
    return out


# ----------------------------------------------------------------------------
# 用例：覆盖原型固件可能出现的返回形态
# ----------------------------------------------------------------------------
CASES = [
    ("JSON 字符串数组",
     '["20250820192930000.jpg","20250820192931000.jpg"]',
     ["/files/20250820192930000.jpg", "/files/20250820192931000.jpg"]),

    ("JSON 对象数组",
     '[{"name":"20250820192930000.jpg","size":1234},{"name":"20250820192931000.jpg"}]',
     ["/files/20250820192930000.jpg", "/files/20250820192931000.jpg"]),

    ("JSON 包一层 files",
     '{"code":0,"files":["/files/20250820192930000.jpg"]}',
     ["/files/20250820192930000.jpg"]),

    ("HTML 相对 href（真实 httpd 最常见）",
     '<html><body><pre><a href="20250820192930000.jpg">20250820192930000.jpg</a></pre></body></html>',
     ["/files/20250820192930000.jpg"]),

    ("HTML 带上级目录和排序链接（必须过滤）",
     '<a href="../">../</a><a href="/files/?C=N;O=D">Name</a>'
     '<a href="/files/20250820192930000.jpg">x</a>',
     ["/files/20250820192930000.jpg"]),

    ("纯文本一行一个",
     "20250820192930000.jpg\n20250820192931000.jpg\n",
     ["/files/20250820192930000.jpg", "/files/20250820192931000.jpg"]),

    ("纯文本带大小列",
     "20250820192930000.jpg  184320\n",
     ["/files/20250820192930000.jpg"]),

    ("目录为空",
     "<html><body><pre></pre></body></html>",
     []),

    ("设备返回 404 页面（绝不能解析出垃圾）",
     "<html><head><title>404 Not Found</title></head><body><h1>404</h1></body></html>",
     []),

    ("大小写后缀",
     '["20250820192930000.JPG"]',
     ["/files/20250820192930000.JPG"]),

    ("录音文件",
     '["20250820192930000.wav","20250820192930000.opus"]',
     ["/files/20250820192930000.wav", "/files/20250820192930000.opus"]),
]


def main():
    failed = 0
    for title, body, want in CASES:
        got = parse_list(body)
        ok = got == want
        if not ok:
            failed += 1
        print(("PASS  " if ok else "FAIL  ") + title)
        if not ok:
            print("      期望:", want)
            print("      实际:", got)
    print("-" * 64)
    print(f"{len(CASES) - failed}/{len(CASES)} 通过")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())