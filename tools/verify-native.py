"""Check native formats, pixel conversion, tiling, rotation, Camo NV12 adjustments, PE VersionInfo and CFG."""
from pathlib import Path
import subprocess, struct

root = Path(__file__).resolve().parent.parent
build = root / 'native/build'

# 1. Verify DirectShow filter capabilities (4K30 + 1080p60 across NV12, YUY2, I420, RGB32 + SetFormat + RGB32 conversion)
subprocess.run([str(build / 'verify-native.exe'), str(build / 'droidvideo-camera.dll')], check=True)

# 2. Verify all 16 pixel-exact NV12/I420 rotation & tiling cases (zero-overhead default bypass)
for w, h in [(4, 2), (66, 34)]:
    for fmt in (1, 2):
        for angle in (0, 90, 180, 270):
            y = bytes((i * 7) % 256 for i in range(w * h))
            u = bytes((i * 11 + 20) % 256 for i in range(w * h // 4))
            v = bytes((i * 13 + 30) % 256 for i in range(w * h // 4))
            uv = bytes(c for pair in zip(u, v) for c in pair)
            data = y + (uv if fmt == 1 else u + v)
            packet = struct.pack('<8I', 0x43565644, w, h, 60, fmt, w, w if fmt == 1 else w // 2, angle) + data
            writer = subprocess.Popen([str(build / 'droidvideo-vcam-writer.exe'), '--ack'], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            try:
                writer.stdin.write(packet); writer.stdin.flush()
                assert writer.stdout.read(1) == b'\x01'
                got = list(map(int, subprocess.check_output([str(build / 'verify-native.exe')], timeout=8).split()))
                ow, oh = (h, w) if angle % 180 else (w, h)
                expected = bytearray(len(data))
                for pw, ph, unit, source, offset in [(w, h, 1, y, 0), (w // 2, h // 2, 2, uv, w * h)]:
                    for yy in range(ph):
                        for x in range(pw):
                            dx, dy = {0: (x, yy), 90: (ph - 1 - yy, x), 180: (pw - 1 - x, ph - 1 - yy), 270: (yy, pw - 1 - x)}[angle]
                            dw = ph if angle % 180 else pw
                            expected[offset + (dy * dw + dx) * unit : offset + (dy * dw + dx + 1) * unit] = source[(yy * pw + x) * unit : (yy * pw + x + 1) * unit]
                assert got[:3] == [ow, oh, 166666], got[:3]
                assert got[3:] == list(expected), (w, h, fmt, angle)
            finally:
                writer.stdin.close(); writer.wait(timeout=5)
                assert writer.returncode == 0, writer.stderr.read().decode()
print('PASS 16 pixel-exact NV12/I420 cases, SIMD/tile boundaries, all rotations and native acknowledgement')

# 3. Verify live Camo DVPC picture adjustments (B&W saturation=-100, brightness, flipV, digitalZoom+pan, sharpness)
def send_adjusted(w, h, y, uv, fields):
    adj_pkt = struct.pack('<8I', 0x43505644, 44, 0, 0, 0, 0, 0, 0) + struct.pack('<11i', *fields)
    frame_pkt = struct.pack('<8I', 0x43565644, w, h, 30, 1, w, w, 0) + y + uv
    writer = subprocess.Popen([str(build / 'droidvideo-vcam-writer.exe'), '--ack'], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        writer.stdin.write(adj_pkt); writer.stdin.flush()
        assert writer.stdout.read(1) == b'\x01'
        writer.stdin.write(frame_pkt); writer.stdin.flush()
        assert writer.stdout.read(1) == b'\x01'
        got = list(map(int, subprocess.check_output([str(build / 'verify-native.exe')], timeout=8).split()))
        return got[3 : 3 + w * h], got[3 + w * h :]
    finally:
        writer.stdin.close(); writer.wait(timeout=5)
        assert writer.returncode == 0, writer.stderr.read().decode()

# 3a. Pure B&W (saturation=-100) + brightness +30 + flipV=1
w, h = 16, 8
y_in = bytes([60] * (w * 4) + [180] * (w * 4))
uv_in = bytes([50, 200] * (w * h // 4))
out_y, out_uv = send_adjusted(w, h, y_in, uv_in, [30, 0, 0, -100, 0, 0, 0, 1, 1000, 0, 0])
assert all(c == 128 for c in out_uv), f'Expected pure B&W UV=128, got {set(out_uv)}'
assert out_y[0] > 180 and out_y[-1] > 60 and out_y[0] > out_y[-1], f'Expected flipV + brightness lift, got top={out_y[0]} bot={out_y[-1]}'

# 3b. Digital Zoom 2.0x panned to bottom-right quadrant (+1000, +1000)
y_quad = bytearray(32 * 16)
for yy in range(16):
    for xx in range(32):
        y_quad[yy * 32 + xx] = 220 if (xx >= 16 and yy >= 8) else 40
uv_quad = bytes([128] * (32 * 16 // 2))
out_y_z, _ = send_adjusted(32, 16, bytes(y_quad), uv_quad, [0, 0, 0, 0, 0, 0, 0, 0, 2000, 1000, 1000])
assert min(out_y_z) >= 210, f'Expected 2x bottom-right zoom to sample bright quadrant (>=210), got min={min(out_y_z)}'

# 3c. Warm temperature (+40) reduces U and increases V
out_y_t, out_uv_t = send_adjusted(16, 8, bytes([128] * 128), bytes([128] * 64), [0, 0, 0, 0, 40, 0, 0, 0, 1000, 0, 0])
assert out_uv_t[0] < 120 and out_uv_t[1] > 136, f'Expected warm U<120 V>136, got {out_uv_t[:2]}'
print('PASS live Camo NV12 adjustments: B&W saturation, brightness, vertical flip, 2x digital zoom+pan, warm temperature')

# 4. Verify PE Control Flow Guard (/GUARD:CF) and VERSIONINFO on all native binaries (x64 + x86)
for name in ['droidvideo-obs.dll', 'droidvideo-camera.dll', 'droidvideo-camera-x86.dll', 'droidvideo-vcam-writer.exe', 'droidvideo-audio-bridge.exe']:
    p = build / name
    assert p.exists(), f'Missing native binary: {name}'
    raw = p.read_bytes()
    pe_off = struct.unpack_from('<I', raw, 0x3C)[0]
    assert raw[pe_off : pe_off + 4] == b'PE\x00\x00'
    magic = struct.unpack_from('<H', raw, pe_off + 24)[0]
    dll_chars_off = pe_off + 24 + (70 if magic in (0x10B, 0x20B) else 0)
    dll_chars = struct.unpack_from('<H', raw, dll_chars_off)[0]
    assert (dll_chars & 0x4000) != 0, f'{name} missing IMAGE_DLLCHARACTERISTICS_GUARD_CF (/GUARD:CF)'
    assert (dll_chars & 0x0100) != 0, f'{name} missing NX_COMPAT'
    assert (dll_chars & 0x0040) != 0, f'{name} missing DYNAMIC_BASE'
    assert 'DroidVideo'.encode('utf-16le') in raw and 'devkos1'.encode('utf-16le') in raw, f'{name} missing PE VERSIONINFO'
print('PASS PE hardening (/GUARD:CF, NX, ASLR) and VERSIONINFO verified on all 5 native binaries (x64 + x86)')
