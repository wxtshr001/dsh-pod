"""In-guest device checks. The only media exchanged is in memory with HardwareCheck."""
import io
from concurrent.futures import ThreadPoolExecutor
import math
from pathlib import Path
import re
import statistics
import sys
import time
import wave
import zlib

from phonehw import Phone, PhoneError

phone = Phone(sys.stdin.readline().strip(), timeout=12)
errors = []


def check(label, f):
    try:
        print('PASS', label, f())
    except Exception as exc:
        errors.append(label)
        print('FAIL', label, type(exc).__name__, str(exc)[:180])


def rejected(status, operation):
    try:
        operation()
    except PhoneError as exc:
        assert exc.status == status, str(exc)
        return str(exc)
    raise AssertionError('unexpected success')


def monotonic(ts):
    assert len(ts) >= 2 and ts[0] > 0 and all(b > a for a, b in zip(ts, ts[1:])), 'timestamps'
    return round((len(ts) - 1) * 1e9 / (ts[-1] - ts[0]), 2)


def samples(kind, n=12, hz=25):
    response = phone.request_json('GET', '/v1/sensors/sample',
                                  query=dict(type=kind, count=n, hz=hz, timeout=2))
    data = response['samples']
    assert len(data) == n and response['complete'], len(data)
    vectors = [s['values'] for s in data]
    assert all(v and all(math.isfinite(x) for x in v) for v in vectors)
    magnitudes = [math.hypot(*v[:3]) for v in vectors]
    if kind in ('gravity', 'accelerometer'):
        assert 7 < statistics.median(magnitudes) < 13
    if 'rotation_vector' in kind:
        assert all(abs(math.hypot(*v[:4])-1) < .01 if len(v) >= 4 else
                   len(v) == 3 and math.hypot(*v) <= 1.01 for v in vectors), 'bad quaternion'
    if kind in ('light','proximity'):
        return vectors[0][0]
    rate = monotonic([s['timestamp_ns'] for s in data]) if n > 1 else None
    if rate and kind in ('accelerometer', 'gyroscope'):
        assert .9 * hz <= rate <= 1.1 * hz, (hz, rate)
    return (n, rate,
            len(vectors[0]), round(statistics.median(magnitudes), 5))


def stream():
    events = [s for s in phone.sensor_events('accelerometer', hz=50, seconds=2)
              if s['event'] == 'sample']
    rate = monotonic([s['timestamp_ns'] for s in events])
    assert 85 <= len(events) <= 105 and 48 < rate < 52, (len(events), rate)
    return len(events), rate


def status():
    results = list(phone.status_events(seconds=1, interval_ms=250))
    assert all(0 <= r['battery']['level_percent'] <= 100 for r in results)
    return (len(results), monotonic([s['timestamp_ns'] for s in results]),
            results[0]['battery']['temperature_c'], results[0]['power']['thermal_status'])


def compute():
    answers = [phone.plugin_run(Path(__file__).with_name('gpu.so'))['output'] for _ in range(3)]
    assert all('64/64' in text for text in answers), answers
    return answers


def sensors():
    caps = phone.capabilities()
    print('camera', caps['cameras'], 'media', caps['media'], 'compute', phone.compute_status())
    rows = phone.sensors()['sensors']
    kinds = {r['type'] for r in rows}
    print('inventory', len(rows), sorted(kinds))
    check('status', status)
    for kind in ['accelerometer', 'gravity', 'linear_acceleration', 'gyroscope',
                 'magnetic_field', 'rotation_vector', 'game_rotation_vector',
                 'geomagnetic_rotation_vector', 'accelerometer_uncalibrated',
                 'gyroscope_uncalibrated', 'magnetic_field_uncalibrated', 'pressure',
                 'light', 'proximity', 'relative_humidity', 'ambient_temperature']:
        if kind in kinds:
            count = 1 if kind in ('light', 'proximity', 'relative_humidity', 'ambient_temperature') else 12
            check(kind, lambda: samples(kind, count))
    check('accel stream', stream)
    check('gyro 100 Hz', lambda: samples('gyroscope', 100, 100))
    check('unknown sensor', lambda: rejected(404, lambda: phone.sample('no_such_sensor')))
    check('bad rate', lambda: rejected(400, lambda: phone.sample(hz=201)))
    if not caps['device']['location']['coarse_permission'] and not caps['device']['location']['fine_permission']:
        check('location denied', lambda: rejected(403, lambda: phone.location(timeout=1)))
    if any(s['type'] == 'step_counter' and not s['permission_granted'] for s in rows):
        check('steps denied', lambda: rejected(403, lambda: phone.sample('step_counter', count=1)))
    check('Vulkan', compute)


def motion():
    for i in range(3):
        check('rotation '+str(i),lambda: samples('rotation_vector',40,25))
    for rate in (10,25,50,100,200):
        check('accel '+str(rate),lambda: samples('accelerometer', min(rate,70),rate))
    try:
        print('PASS device_orientation', samples('device_orientation', 1))
    except PhoneError as exc:
        if exc.status != 504:
            raise
        print('SKIP device_orientation: no change event within 2 seconds')
    for kind in ('orientation','light','proximity'):
        check(kind, lambda: samples(kind,1))


def send_media(kind, data):
    print('@'+kind, len(data), flush=True)
    sys.stdout.buffer.write(data)
    sys.stdout.buffer.flush()


def jpeg():
    image = phone.photo()
    assert image.startswith(b'\xff\xd8') and image.endswith(b'\xff\xd9')
    send_media('jpeg', image)
    return len(image)


def avc():
    with phone.camera_video(seconds=2, width=1280, height=720, fps=30, hardware=True) as stream:
        data = stream.read()
    nals = list(re.finditer(b'\x00\x00\x00?\x01', data))
    types = [data[m.end()] & 31 for m in nals]
    assert {7, 8, 5}.issubset(types) and types.count(1) > 2, types[:10]
    end = next(i for i in range(types.index(5)+1, len(types)) if types[i] == 1)
    send_media('avc', data[:nals[end].start()])
    return len(data), 'bytes', types.count(5), 'IDR', types.count(1), 'non-IDR NALs'


def camera(width, height, facing='back', dma=False, seconds=2, fps=30):
    timestamps, hashes = [], set()
    with phone.camera_frames(facing, width=width, height=height, fps=fps, seconds=seconds, dma=dma) as frames:
        meta = frames.metadata
        assert meta['format'] == 'i420' and (meta['width'], meta['height']) == (width, height), meta
        for frame in frames:
            assert (frame.dma_fd is not None) == dma
            assert len(frame.data) == width * height * 3 // 2 == meta['frame_bytes']
            timestamps.append(frame.timestamp_ns)
            hashes.add(zlib.crc32(frame.data))
    assert len(hashes) >= 2, 'static buffer'
    return len(timestamps), monotonic(timestamps), 'fps', meta['orientation'], 'degrees', meta['timestamp_source']


def contention():
    with phone.camera_frames(width=640, height=480, seconds=6) as frames:
        first = next(frames)
        old = zlib.crc32(first.data)
        rejected(409, lambda: phone.photo())
        assert zlib.crc32(first.data) == old
    start = time.monotonic()
    while True:
        try:
            with phone.camera_frames(width=640, height=480, seconds=1) as frames:
                assert len(next(frames).data) == 460800
            return 'busy, early disconnect, reopened in ms', int((time.monotonic()-start)*1000)
        except PhoneError as e:
            if e.status != 409 or time.monotonic()-start>2:
                raise
            time.sleep(.05)


def imaging():
    codecs = phone.codecs()['codecs']
    print('hardware AVC', [c['name'] for c in codecs if c['hardware_accelerated'] and
                            any(t['mime']=='video/avc' for t in c['types'])])
    check('invalid facing', lambda: rejected(400, lambda: phone.photo('unsupported')))
    check('odd dimension', lambda: rejected(400, lambda: camera(641,480)))
    check('unsupported size', lambda: rejected(422, lambda: camera(642,482)))
    check('back JPEG', jpeg)
    check('back 480p', lambda: camera(640,480, fps=15))
    check('back 720p', lambda: camera(1280,720))
    check('back 1080p', lambda: camera(1920,1080))
    check('front 480p', lambda: camera(640,480,'front',seconds=1))
    check('DMA 720p', lambda: camera(1280,720,dma=True))
    check('hardware H264', avc)
    check('exclusive camera', contention)


def audio():
    def blocks():
        times, peak = [], 0
        with phone.audio_blocks(seconds=1) as session:
            assert session.metadata['format']=='s16le'
            for block in session:
                assert len(block.data)==640
                times.append(block.timestamp_ns)
                peak = max(peak,max(abs(x) for x in block.data.cast('h')))
                if len(times)==1:
                    rejected(409, lambda: phone.record(seconds=1))
        assert len(times)==50 and peak>0, (len(times),peak)
        return len(times),monotonic(times),'blocks/s, nonzero signal'
    def wav():
        with wave.open(io.BytesIO(phone.record(seconds=1))) as w:
            assert (w.getnchannels(),w.getframerate(),w.getsampwidth(),w.getnframes())==(1,16000,2,16000)
            assert len(w.readframes(16000))==32000
            return w.getnframes()
    check('bad duration',lambda: rejected(400,lambda: phone.record(seconds=0)))
    check('PCM + exclusive mic',blocks)
    check('WAV',wav)
    with phone.microphone_stream(seconds=1) as stream:
        size = len(stream.read())
        assert size==32000
        print('PASS PCM stream bytes',size)



def gpu_pixels():
    def verify(points):
        # Limited-range BT.601 test vectors. Return only the comparison result.
        def clip(x):
            return max(0, min(255, (x + 128) // 256))

        payload = bytearray()
        for y, u, v in points:
            payload.extend((y, u, v))
            c, d, e = 298 * (y - 16), u - 128, v - 128
            payload.extend((clip(c + 409*e), clip(c - 100*d - 208*e), clip(c + 516*d)))
        assert len(payload) == 384
        output = phone.plugin_run(Path(__file__).with_name('yuv.so'), input=payload.hex())['output']
        assert '64/64' in output, output
        return output

    def capture(facing):
        w, h = 1280, 720
        with phone.camera_frames(facing, width=w, height=h, seconds=2) as frames:
            for _ in range(4):
                frame = next(frames)
            buf = frame.data
            points = []
            for y in range(h//16, h, h//8):
                for x in range(w//16, w, w//8):
                    uv = w*h + y//2*(w//2) + x//2
                    points.append((buf[y*w+x], buf[uv], buf[uv+w*h//4]))
        return verify(points)

    check('YUV edges', lambda: verify([(y,u,v) for y in (0,16,235,255)
                                     for u in (0,100,128,255) for v in (0,128,200,255)]))
    for facing in ('back', 'front'):
        check('YUV ' + facing, lambda: capture(facing))


def mixed():
    def trace(hz):
        events = [e['timestamp_ns'] for e in phone.sensor_events('accelerometer', hz=hz, seconds=4)
                  if e['event'] == 'sample']
        rate = monotonic(events)
        assert abs(rate - hz) < .05 * hz, (hz, rate)
        return events, rate

    with ThreadPoolExecutor(max_workers=3) as pool:
        slow, fast = [pool.submit(trace, hz) for hz in (10, 100)]
        timestamps = []
        with phone.camera_frames(width=1280, height=720, seconds=3) as frames:
            for frame in frames:
                timestamps.append(frame.timestamp_ns)
                if len(timestamps) == 5:
                    gpu = pool.submit(compute)
        assert len(timestamps) > 20
        print('PASS concurrent Vulkan', gpu.result())
        slow_ts, low = slow.result()
        fast_ts, high = fast.result()
        common = [t for t in timestamps if max(slow_ts[0], fast_ts[0]) < t < min(slow_ts[-1], fast_ts[-1])]
        assert len(common) > 20, 'no camera/IMU timestamp overlap'
        skew = max(min(abs(t-s) for s in fast_ts) for t in common)
        assert skew < 25_000_000, skew
        print('PASS concurrent camera fps', monotonic(timestamps), 'accel Hz', low, high,
              'overlap frames', len(common), 'max nearest timestamp ms', round(skew/1e6, 2))


if __name__ == '__main__':
    {'sensors': sensors, 'motion': motion, 'imaging': imaging, 'audio': audio,
     'gpu': gpu_pixels, 'mixed': mixed}[sys.argv[1]]()
    if errors:
        sys.exit(1)
