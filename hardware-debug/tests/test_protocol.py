# -*- coding: utf-8 -*-
"""
V821 BLE 帧编码一致性测试（Java GlassesProtocol 的行为规格）

逐字节对照《AI眼镜BLE协议文档 v1.2》：
  - 表3 帧结构：55 AA | Seq | Cmd | CmdType | PayloadLen(LE,2B) | Payload
  - 表34 0x30 拍照示例：55AA0130010800 0102 8002 0202 6801
  - 表29 0x2F 时间 TLV：Type=0x01, Value="yyyyMMdd'T'HHmmss+0800"
  - 表53 0x37 AP：SSID / PWD / 立即生效
运行：python test_protocol.py
"""
import sys

HEADER = b"\x55\xAA"


def frame(cmd, body=b"", seq=1, cmd_type=0x01):
    return HEADER + bytes([seq & 0xFF, cmd, cmd_type]) + len(body).to_bytes(2, "little") + body


def tlv(t, v):
    if isinstance(v, int):
        v = bytes([v])
    return bytes([t, len(v)]) + v


def u32(n):
    return n.to_bytes(4, "little")


def u16(n):
    return n.to_bytes(2, "little")


def hexs(b):
    return b.hex().upper()


CHECKS = []


def check(title, got, want):
    ok = got == want
    CHECKS.append(ok)
    print(("PASS  " if ok else "FAIL  ") + title)
    if not ok:
        print("      期望:", want)
        print("      实际:", got)


# 1) 0x30 拍照：文档表34 的 640x360 示例（注意：Value 是 2 字节，不是 4 字节）
p = tlv(0x01, u16(640)) + tlv(0x02, u16(360))
check("0x30 拍照 640x360（对齐表34 示例）",
      hexs(frame(0x30, p, seq=0x01)),
      "55AA01300108000102800202026801")

# 2) 0x30 无参数（最稳，不需要 BLE 缩略图时用这个）
check("0x30 拍照 无参数",
      hexs(frame(0x30, b"", seq=0x02)),
      "55AA0230010000")

# 3) 0x2F 时间同步：20251208T143000+0800
ts = b"20251208T143000+0800"
check("0x2F 时间同步",
      hexs(frame(0x2F, tlv(0x01, ts), seq=0x03)),
      "55AA032F01" + len(tlv(0x01, ts)).to_bytes(2, "little").hex().upper() + hexs(tlv(0x01, ts)))

# 4) 0x37 设置 AP：SSID=AIAP / PWD=12345678 / 立即生效
p37 = tlv(0x01, b"AIAP") + tlv(0x02, b"12345678") + tlv(0x03, b"\x00")
f37 = frame(0x37, p37, seq=0x04)
check("0x37 帧长度 = 26 字节", len(f37), 26)
check("0x37 Payload 长度 = 19 字节", len(p37), 19)
check("0x37 头部", hexs(f37[:5]), "55AA043701")
check("0x37 长度字段(LE)", hexs(f37[5:7]), "1300")

# 5) 0x36 WiFi 开
check("0x36 开 WiFi", hexs(frame(0x36, b"\x01", seq=0x05)), "55AA053601010001")

# 6) 0x39 AP 模式
check("0x39 切 AP 模式", hexs(frame(0x39, b"\x00", seq=0x06)), "55AA063901010000")

# 7) 0x34 删除单个文件（TLV 0x01 = 文件名）
p34 = tlv(0x01, b"20250820192930000.jpg")
check("0x34 删除单个文件 头部", hexs(frame(0x34, p34, seq=0x07)[:7]), "55AA0734011700")

# 8) 0xA1 文件传输 ACK：0xA1 + status + 校验和（除自身外累加取低8位）
def ack(status):
    return bytes([0xA1, status, (0xA1 + status) & 0xFF])


check("0xA1 ACK success", hexs(ack(0x00)), "A100A1")
check("0xA1 ACK fail", hexs(ack(0x01)), "A101A2")

# 9) MTU 容量核算
for mtu in (23, 185, 247, 512):
    print(f"      MTU={mtu:3d} → 单包最多 {mtu - 3:3d} 字节；0x37(26B) "
          f"{'可单包' if mtu - 3 >= 26 else '必须分片/协商后重发'}")

# 10) Seq 回绕
seqs = [(i) & 0xFF for i in range(300)]
check("Seq 0..255 回绕", (seqs[255], seqs[256], seqs[299]), (255, 0, 43))

print("-" * 64)
print(f"{sum(CHECKS)}/{len(CHECKS)} 通过")
sys.exit(0 if all(CHECKS) else 1)
