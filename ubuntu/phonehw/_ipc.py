"""PHW3 ctypes binding. The C library owns the protocol and synchronization."""
from __future__ import annotations
import ctypes as c
from functools import lru_cache
import io
import json
import mmap
from pathlib import Path
from typing import NamedTuple


class PhoneError(RuntimeError):
    def __init__(self, message, *, status=None):
        self.status = status
        super().__init__(f"phonehw {status}: {message}" if status is not None else message)


class _Request(c.Structure):
    _fields_ = [("method", c.c_char_p), ("path", c.c_char_p), ("token", c.c_char_p),
                ("timeout_ms", c.c_long), ("body", c.c_char_p), ("body_length", c.c_size_t),
                ("write", c.c_void_p), ("user", c.c_void_p), ("pool", c.c_int)]


class _Buffer(c.Structure):
    _fields_ = [("data", c.c_void_p), ("size", c.c_size_t), ("timestamp_ns", c.c_int64),
                ("kind", c.c_int), ("fd", c.c_int)]


@lru_cache(maxsize=1)
def _library():
    path = Path(__file__).with_name("libphonehw.so.3")
    lib = c.CDLL(str(path) if path.exists() else path.name)
    lib.phonehw_open.argtypes = [c.POINTER(_Request), c.c_char_p, c.c_size_t]
    lib.phonehw_open.restype = c.c_void_p
    lib.phonehw_next.argtypes = [c.c_void_p, c.POINTER(_Buffer), c.c_char_p, c.c_size_t]
    lib.phonehw_next.restype = c.c_int
    lib.phonehw_release.argtypes = [c.c_void_p]
    lib.phonehw_release.restype = c.c_int
    lib.phonehw_close.argtypes = [c.c_void_p]
    lib.phonehw_close.restype = None
    return lib


class Packet(NamedTuple):
    """Borrowed data and optional DMA-BUF FD expire on next iteration or close."""
    data: memoryview
    timestamp_ns: int
    dma_fd: int | None


class Session:
    def __init__(self, token, timeout, method, path, body, pool):
        self._lib = _library()
        self._error = c.create_string_buffer(1024)
        self._pool = pool
        self._maps = {}
        self._loan = None
        self.metadata = None
        body = bytes(body) if body is not None else b""
        request = _Request(method.encode(), path.encode(), token.encode(), max(1, int(timeout * 1000)),
                           body, len(body), None, None, pool)
        self._handle = self._lib.phonehw_open(c.byref(request), self._error, len(self._error))
        if not self._handle:
            raise PhoneError(self._error.value.decode(errors="replace"))

    def close(self):
        if self._handle:
            if self._loan is not None:
                self._loan.release()
            self._lib.phonehw_close(self._handle)
            self._handle = None
            self._maps.clear()

    def _release(self):
        if self._loan is not None:
            self._loan.release()
            self._loan = None
            if self._lib.phonehw_release(self._handle):
                raise PhoneError("Buffer release failed")

    def _next(self):
        if not self._handle:
            raise ValueError("Session closed")
        self._release()
        buf = _Buffer()
        rc = self._lib.phonehw_next(self._handle, c.byref(buf), self._error, len(self._error))
        if rc == 0:
            raise StopIteration
        if rc != 1:
            raise PhoneError(self._error.value.decode(errors="replace"), status=rc if rc > 1 else None)
        # Python owns a second virtual mapping so derived views cannot point at unmapped memory.
        if buf.fd not in self._maps:
            self._maps[buf.fd] = mmap.mmap(buf.fd, 4194304 if self._pool else 65536, access=mmap.ACCESS_READ)
        self._loan = memoryview(self._maps[buf.fd])[:buf.size]
        return buf, self._loan

    def read_metadata(self):
        try:
            buf, view = self._next()
        except StopIteration:
            raise PhoneError("Missing packet metadata") from None
        if buf.kind != 2:
            raise PhoneError("Expected packet metadata")
        self.metadata = json.loads(bytes(view))
        self._release()

    def __iter__(self):
        return self

    def __next__(self):
        buf, view = self._next()
        if buf.kind != 3:
            raise PhoneError("Expected a media packet")
        return Packet(view, buf.timestamp_ns, buf.fd if self._pool == 2 else None)


class Stream(io.RawIOBase):
    def __init__(self, session):
        self._session = session
        self._pending = b""

    def readable(self):
        return True

    def readinto(self, target):
        while not self._pending:
            try:
                buf, data = self._session._next()
            except StopIteration:
                return 0
            if buf.kind != 2:
                self._pending = data
        size = min(len(target), len(self._pending))
        target[:size] = self._pending[:size]
        self._pending = self._pending[size:]
        return size
