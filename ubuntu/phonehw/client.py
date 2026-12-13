"""Shared memory client for the same-UID Android bridge."""

from contextlib import contextmanager
import hashlib
import io
import json
import os
from pathlib import Path
import re
import stat
from tempfile import NamedTemporaryFile
from urllib.parse import urlencode

from ._ipc import PhoneError, Session, Stream


def token_path():
    custom = os.environ.get("PHONEHW_TOKEN_FILE")
    if custom:
        return Path(custom).expanduser()
    config = os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config"
    return Path(config) / "phonehw" / "token"


def _validated_token(token):
    if not token or not re.fullmatch(r"[A-Za-z0-9_-]{43}", token):
        raise ValueError("Enter the bridge token shown by the Android app")
    return token


def _read_token():
    for variable in ("PHONEHW_TOKEN", "PHONE_SENSOR_TOKEN"):
        value = os.environ.get(variable)
        if value:
            return _validated_token(value)
    path = token_path()
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    try:
        descriptor = os.open(path, flags)
    except FileNotFoundError as error:
        raise PhoneError("Run phonehw configure or set PHONEHW_TOKEN with the Android app's token") from error
    with os.fdopen(descriptor, "r", encoding="utf-8") as saved:
        info = os.fstat(saved.fileno())
        if not stat.S_ISREG(info.st_mode) or (
            os.name == "posix" and (info.st_uid != os.getuid() or info.st_mode & 0o077)
        ):
            raise PhoneError(f"Token file must be a private regular file owned by this user: {path}")
        return _validated_token(saved.read(4096).strip())


def save_token(token):
    path = token_path()
    value = _validated_token(token.strip())
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as pending:
        tmp_path = Path(pending.name)
    try:
        tmp_path.write_text(value + "\n", encoding="utf-8")
        os.replace(tmp_path, path)
    finally:
        tmp_path.unlink(missing_ok=True)
    return path


class Phone:
    """Access this phone via shared memory with the Android app's session token."""

    def __init__(self, token=None, *, timeout=45):
        self._token = _validated_token(token) if token is not None else _read_token()
        if not 0 < timeout <= 2147483:
            raise ValueError("timeout must be positive")
        self._timeout = timeout

    @staticmethod
    def _target(method, path, query):
        if method not in ("GET", "POST") or not re.fullmatch(r"/v1(/[a-z0-9_-]+)+", path):
            raise ValueError("Expected GET or POST and an Android bridge /v1/... path")
        if query:
            pairs = query.items() if hasattr(query, "items") else query
            path += "?" + urlencode([(name, str(value).lower() if isinstance(value, bool) else value)
                                      for name, value in pairs if value is not None])
        return path

    @contextmanager
    def response(self, method, path, *, query=None, data=None):
        target = self._target(method, path, query)
        session = Session(self._token, self._timeout, method, target, data, int(path == "/v1/camera/frames"))
        try:
            with io.BufferedReader(Stream(session)) as reply:
                yield reply
        finally:
            session.close()

    @contextmanager
    def _packets(self, path, query, pool):
        session = Session(self._token, self._timeout, "POST", self._target("POST", path, query), None, pool)
        try:
            session.read_metadata()
            yield session
        finally:
            session.close()

    def camera_frames(self, facing="back", *, width=None, height=None, fps=30, seconds=5, dma=False):
        return self._packets("/v1/camera/frames", dict(facing=facing, width=width, height=height,
                            fps=fps, seconds=seconds), 2 if dma else 1)

    def audio_blocks(self, *, rate=16000, channels=1, block_ms=20, seconds=5):
        return self._packets("/v1/microphone/blocks", dict(rate=rate, channels=channels,
                            block_ms=block_ms, seconds=seconds), 0)

    def request_bytes(self, method, path, *, query=None, data=None):
        """Return the full response body as bytes."""
        with self.response(method, path, query=query, data=data) as reply:
            return reply.read()

    def request_json(self, method, path, *, query=None, payload=None, data=None):
        """Return a decoded JSON response. Send JSON payload or raw data when supplied."""
        if payload is not None:
            if data is not None:
                raise ValueError("Choose either payload or data")
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        with self.response(method, path, query=query, data=data) as reply:
            body = reply.read()
            return json.loads(body) if body else None

    def plugin_run(self, path, input=""):
        """Run a trusted same-UID native plugin in a fresh process.

        Plugin code executes with the bridge's UID. Only use trusted shared
        libraries; each call starts a new process.
        """
        plugin_path = Path(path)
        with plugin_path.open("rb") as plugin_file:
            plugin = plugin_file.read(1024 * 1024 + 1)
        if len(plugin) > 1024 * 1024:
            raise ValueError("Plugin shared library must be at most 1 MiB")
        digest = hashlib.sha256(plugin).hexdigest()
        return self.request_json(
            "POST",
            "/v1/plugin/run",
            query={"sha256": digest, "input": input},
            data=plugin,
        )

    def events(self, path, *, query=None):
        """Yield NDJSON events. Use contextlib.closing to cancel early."""
        with self.response("GET", path, query=query) as reply:
            for line in reply:
                if line.strip():
                    yield json.loads(line)

    def capabilities(self):
        return self.request_json("GET", "/v1/capabilities")

    def status(self):
        return self.request_json("GET", "/v1/device/status")

    def status_events(self, *, seconds=20, interval_ms=1000):
        return self.events("/v1/device/stream", query={"seconds": seconds, "interval_ms": interval_ms})

    def sensors(self):
        return self.request_json("GET", "/v1/sensors")

    def sample(self, sensor_type="accelerometer", *, count=8, hz=25):
        return self.request_json("GET", "/v1/sensors/sample", query={"type": sensor_type, "count": count, "hz": hz})

    def sensor_events(self, sensor_type="accelerometer", *, hz=25, seconds=20):
        return self.events("/v1/sensors/stream", query={"type": sensor_type, "hz": hz, "seconds": seconds})

    def location(self, provider="gps", *, timeout=10):
        return self.request_json("GET", "/v1/location", query={"provider": provider, "timeout": timeout})

    def location_events(self, provider="gps", *, seconds=20, interval_ms=1000):
        query = {"provider": provider, "seconds": seconds, "interval_ms": interval_ms}
        return self.events("/v1/location/stream", query=query)

    def torch(self, enabled):
        return self.request_json("POST", "/v1/torch", query={"enabled": enabled})

    def vibrate(self, milliseconds=150):
        return self.request_json("POST", "/v1/vibrate", query={"milliseconds": milliseconds})

    def photo(self, facing="back"):
        return self.request_bytes("POST", "/v1/camera/photo", query={"facing": facing})

    def record(self, seconds=3):
        return self.request_bytes("POST", "/v1/microphone/record", query={"seconds": seconds})

    def codecs(self):
        return self.request_json("GET", "/v1/media/codecs")

    def camera_video(self, facing="back", *, seconds=5, width=None, height=None,
                     fps=30, bitrate=4000000, hardware=True):
        query = {"facing": facing, "seconds": seconds, "width": width, "height": height,
                 "fps": fps, "bitrate": bitrate, "hardware": hardware}
        return self.response("POST", "/v1/camera/video", query=query)

    def microphone_stream(self, *, seconds=5):
        return self.response("POST", "/v1/microphone/stream", query={"seconds": seconds})

    def screen_video(self, *, seconds=5, width=None, height=None, fps=30, bitrate=4000000, hardware=True):
        query = {"seconds": seconds, "width": width, "height": height,
                 "fps": fps, "bitrate": bitrate, "hardware": hardware}
        return self.response("POST", "/v1/screen/video", query=query)

    def compute_status(self):
        return self.request_json("GET", "/v1/compute/status")

    def npu_models(self):
        return self.request_json("GET", "/v1/compute/npu/models")

    def npu_selftest(self):
        return self.request_json("POST", "/v1/compute/npu/selftest")

    def npu_infer(self, model, inputs):
        return self.request_json("POST", "/v1/compute/npu/infer", query={"model": model}, payload={"inputs": inputs})

    def ble_scan(self, seconds=5):
        return self.request_json("GET", "/v1/ble/scan", query={"seconds": seconds})

    def ble_services(self, address):
        return self.request_json("GET", "/v1/ble/gatt/services", query={"address": address})

    def ble_read(self, address, service, characteristic):
        keys = {"address": address, "service": service, "characteristic": characteristic}
        return self.request_bytes("GET", "/v1/ble/gatt/read", query=keys)

    def ble_write(self, address, service, characteristic, data):
        keys = {"address": address, "service": service, "characteristic": characteristic}
        return self.request_json("POST", "/v1/ble/gatt/write", query=keys, data=data)

    def ble_events(self, address, service, characteristic, *, seconds=20):
        keys = {"address": address, "service": service, "characteristic": characteristic, "seconds": seconds}
        return self.events("/v1/ble/gatt/subscribe", query=keys)

    def nfc_tag(self, timeout=15):
        return self.request_json("GET", "/v1/nfc/tag", query={"timeout": timeout})

    def usb_devices(self):
        return self.request_json("GET", "/v1/usb/devices")

    def usb_permission(self, device):
        return self.request_json("POST", "/v1/usb/permission", query={"device": device})

    def usb_read(self, device, interface, endpoint, length, *, timeout=1000):
        query = {"device": device, "interface": interface, "endpoint": endpoint, "length": length, "timeout": timeout}
        return self.request_bytes("GET", "/v1/usb/bulk", query=query)

    def usb_write(self, device, interface, endpoint, data, *, timeout=1000):
        query = {"device": device, "interface": interface, "endpoint": endpoint, "timeout": timeout}
        return self.request_json("POST", "/v1/usb/bulk", query=query, data=data)

    def ir_transmit(self, frequency, pattern):
        return self.request_json("POST", "/v1/ir/transmit", query={"frequency": frequency}, payload={"pattern": pattern})

    def wifi_rtt(self, bssid, *, timeout=10):
        return self.request_json("GET", "/v1/wifi/rtt", query={"bssid": bssid, "timeout": timeout})

    def wifi_rtt_peers(self):
        return self.request_json("GET", "/v1/wifi/rtt/peers")
