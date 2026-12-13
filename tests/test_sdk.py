"""Run in Linux against a freshly installed SDK. Exercise the real C client."""
import array
import hashlib
import io
import mmap
import os
import secrets
import socket
import struct
import tempfile
import time
import unittest
from contextlib import ExitStack, contextmanager, redirect_stdout
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import patch

from phonehw import Phone, PhoneError
from phonehw.__main__ import main as cli_main


@contextmanager
def fixture(expected, records, mode=0, body=b"", timeout=2):
    token = secrets.token_urlsafe(32)
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as server, ThreadPoolExecutor(1) as executor:
        server.bind("\0phonehw." + token[:16])
        server.listen()
        server.settimeout(3)

        def offer():
            with ExitStack() as resources:
                peer = resources.enter_context(server.accept()[0])
                peer.settimeout(3)
                assert peer.recv(32, socket.MSG_WAITALL) == b"PHW3" + bytes([mode]) + token[16:].encode()
                fds = array.array("i")
                maps = []
                for n in [1100000] + [4194304 if mode else 65536]*4:
                    fd = os.memfd_create("fixture")
                    resources.callback(os.close, fd)
                    os.ftruncate(fd, n)
                    fds.append(fd)
                    maps.append(resources.enter_context(mmap.mmap(fd, n)))
                peer.sendmsg([b"3"], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, fds)])
                ctrl = maps[0]
                deadline = time.monotonic()+2
                while not ctrl[0]:
                    assert time.monotonic() < deadline
                    time.sleep(0.001)
                method, plen, blen = struct.unpack_from("<III", ctrl, 288)
                assert ctrl[300:300+plen].decode() == expected
                assert ctrl[8492:8492+blen] == body
                assert method == int(bool(body) or "frames" in expected or "blocks" in expected)
                if records is None:
                    time.sleep(0.25)
                    return
                for i, (kind, data, stamp) in enumerate(records):
                    assert i < 4
                    maps[i+1][:len(data)] = data
                    struct.pack_into("<IIIIq", ctrl, 192+i*24, kind, len(data), 403 if kind==5 else 200, 0, stamp)
                    struct.pack_into("<I", ctrl, 64, i+1)
                # Peer closes immediately. The consumer must still drain published records.
        job = executor.submit(offer)
        try:
            yield Phone(token, timeout=timeout)
        finally:
            job.result()


end = (4, b"", 0)


class SDK(unittest.TestCase):
    def test_payload_and_multipart(self):
        with fixture("/v1/echo", [(1, b"a"*65536, 0), (1, b"b", 0), end], body=b"\0x\0") as phone:
            self.assertEqual(phone.request_bytes("POST", "/v1/echo", data=b"\0x\0"), b"a"*65536+b"b")

    def test_ndjson(self):
        with fixture("/v1/events", [(1, b'{"a":', 0), (1, b'1}\n{}\n', 0), end]) as phone:
            self.assertEqual(list(phone.events("/v1/events")), [{"a": 1}, {}])

    def test_loan(self):
        for mode in (0, 1):
            path = ("/v1/camera/frames?facing=back&fps=30&seconds=5" if mode else
                    "/v1/microphone/blocks?rate=16000&channels=1&block_ms=20&seconds=5")
            payload = bytes(3110400 if mode else 640)
            with fixture(path, [(2, b'{"rate":1}', 0), (3, payload, 12), (3, payload, 34), end], mode) as phone:
                with (phone.camera_frames() if mode else phone.audio_blocks()) as packets:
                    self.assertEqual(packets.metadata["rate"], 1)
                    first = next(packets)
                    self.assertTrue(first.data.readonly)
                    self.assertEqual(len(first.data), len(payload))
                    self.assertEqual(next(packets).timestamp_ns, 34)
                    with self.assertRaises(ValueError):
                        bytes(first.data)
                    self.assertEqual(list(packets), [])

    def test_failure(self):
        with fixture("/v1/device/status", [(5, b'{"error":"denied"}', 0)]) as phone:
            with self.assertRaises(PhoneError) as err:
                phone.status()
            self.assertEqual(err.exception.status, 403)
        for records in (None, [(1, b"{}", 0)]):
            with fixture("/v1/device/status", records, timeout=0.12) as phone:
                with self.assertRaises(PhoneError):
                    phone.status()

    def test_parameters(self):
        with self.assertRaises(ValueError):
            Phone("bad")
        with self.assertRaises(PhoneError):
            Phone(secrets.token_urlsafe(32)).request_bytes("POST", "/v1/echo", data=bytes(1048577))

    def test_plugin_run(self):
        plugin = b"\x7fELF\0trusted plugin"
        input_text = "hello & x=1"
        digest = hashlib.sha256(plugin).hexdigest()
        expected = f"/v1/plugin/run?sha256={digest}&input=hello+%26+x%3D1"
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "plugin.so"
            path.write_bytes(plugin)
            with fixture(expected, [(1, b'{"pid":42,"output":"ok"}', 0), end], body=plugin) as phone:
                self.assertEqual(phone.plugin_run(path, input_text), {"pid": 42, "output": "ok"})

    def test_plugin_run_size_limit(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "large.so"
            path.write_bytes(bytes(1024 * 1024 + 1))
            with self.assertRaisesRegex(ValueError, "at most 1 MiB"):
                Phone(secrets.token_urlsafe(32)).plugin_run(path)

    def test_plugin_run_accepts_one_mibibyte(self):
        plugin = bytes(1024 * 1024)
        expected = f"/v1/plugin/run?sha256={hashlib.sha256(plugin).hexdigest()}&input="
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "maximum.so"
            path.write_bytes(plugin)
            with fixture(expected, [(1, b'{"pid":1,"output":""}', 0), end], body=plugin) as phone:
                self.assertEqual(phone.plugin_run(path), {"pid": 1, "output": ""})

    def test_plugin_cli(self):
        calls = []

        class StubPhone:
            def __init__(self, *, timeout):
                self.timeout = timeout

            def plugin_run(self, path, input=""):
                calls.append((path, input))
                return {"pid": 7, "output": input}

        output = io.StringIO()
        with patch("phonehw.__main__.Phone", StubPhone), redirect_stdout(output):
            self.assertEqual(cli_main(["plugin", "run", "example.so", "--input", "hello"]), 0)
        self.assertEqual(calls, [(Path("example.so"), "hello")])
        self.assertEqual(output.getvalue(), '{"pid": 7, "output": "hello"}\n')


if __name__ == "__main__":
    unittest.main()
