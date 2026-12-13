"""Command line for the Android hardware bridge."""

import argparse
from getpass import getpass
import json
from pathlib import Path
import shutil
import sys

from .client import Phone, PhoneError, save_token
from .dsh import DshPhone


def _pairs(items):
    pairs = []
    for item in items:
        label, separator, value = item.partition("=")
        if not separator or not label:
            raise ValueError("Query values must use NAME=VALUE")
        pairs.append((label, value))
    return pairs


def _print_json(value):
    print(json.dumps(value, ensure_ascii=False), flush=True)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--timeout", type=float, default=45, help="bridge idle timeout in seconds")
    commands = parser.add_subparsers(dest="command", required=True)
    read_commands = ("capabilities", "status", "sensors", "codecs", "compute-status")
    for command in (*read_commands, "configure", "mcp"):
        commands.add_parser(command)
    plugin = commands.add_parser(
        "plugin", help="run a trusted same-UID native plugin in a fresh process"
    )
    plugin_commands = plugin.add_subparsers(dest="plugin_command", required=True)
    plugin_run = plugin_commands.add_parser(
        "run",
        help="run a trusted shared library as the bridge UID in a fresh process",
        description=(
            "Run a trusted native shared library in a fresh process. Plugin code executes "
            "with the bridge's UID; only use trusted plugins."
        ),
    )
    plugin_run.add_argument("path", type=Path, metavar="PATH")
    plugin_run.add_argument("--input", default="", help="text input passed to the plugin")
    for command in ("sample", "sensor-stream"):
        sensor = commands.add_parser(command)
        sensor.add_argument("sensor", nargs="?", default="accelerometer")
        sensor.add_argument("--hz", type=int, default=25)
        if command == "sample":
            sensor.add_argument("--count", type=int, default=8)
        else:
            sensor.add_argument("--seconds", type=int, default=20)
    location = commands.add_parser("location")
    location.add_argument("--provider", choices=("gps", "network", "passive"), default="gps")
    location.add_argument("--wait", type=int, default=10)
    photo = commands.add_parser("photo")
    photo.add_argument("output", type=Path)
    photo.add_argument("--facing", choices=("front", "back"), default="back")
    record = commands.add_parser("record")
    record.add_argument("output", type=Path)
    record.add_argument("--seconds", type=int, default=3)
    request = commands.add_parser("request", help="call a bridge operation and copy its raw response")
    request.add_argument("method", choices=("GET", "POST"))
    request.add_argument("path")
    request.add_argument("--query", "-q", action="append", default=[], metavar="NAME=VALUE")
    request.add_argument("--output", "-o", default="-", metavar="FILE")
    body = request.add_mutually_exclusive_group()
    body.add_argument("--data", type=Path, metavar="FILE")
    body.add_argument("--input-json", metavar="JSON")
    commands.add_parser("dsh-tools")
    dsh = commands.add_parser("dsh-call")
    dsh.add_argument("tool")
    dsh.add_argument("arguments", nargs="?", default="{}", metavar="JSON")
    options = parser.parse_args(argv)

    try:
        if options.command == "configure":
            print(save_token(getpass("Android bridge token: ")))
            return 0
        if options.command == "mcp":
            from .mcp import serve
            serve(timeout=options.timeout)
            return 0
        if options.command in ("dsh-tools", "dsh-call"):
            dsh_phone = DshPhone(timeout=options.timeout)
            if options.command == "dsh-tools":
                _print_json(dsh_phone.tools())
                return 0
            reply = dsh_phone.call(options.tool, json.loads(options.arguments))
            _print_json(reply)
            return int(bool(reply.get("isError")))

        phone = Phone(timeout=options.timeout)
        if options.command in read_commands:
            _print_json(getattr(phone, options.command.replace("-", "_"))())
        elif options.command == "plugin" and options.plugin_command == "run":
            _print_json(phone.plugin_run(options.path, options.input))
        elif options.command == "sample":
            _print_json(phone.sample(options.sensor, hz=options.hz, count=options.count))
        elif options.command == "sensor-stream":
            for event in phone.sensor_events(options.sensor, hz=options.hz, seconds=options.seconds):
                _print_json(event)
        elif options.command == "location":
            _print_json(phone.location(options.provider, timeout=options.wait))
        elif options.command == "photo":
            options.output.write_bytes(phone.photo(options.facing))
        elif options.command == "record":
            options.output.write_bytes(phone.record(options.seconds))
        else:
            data = options.data.read_bytes() if options.data is not None else None
            if options.input_json is not None:
                data = json.dumps(json.loads(options.input_json), ensure_ascii=False).encode("utf-8")
            with phone.response(options.method, options.path, query=_pairs(options.query),
                                data=data) as reply:
                if options.output == "-":
                    while chunk := reply.read1(65536):
                        sys.stdout.buffer.write(chunk)
                        sys.stdout.buffer.flush()
                else:
                    with open(options.output, "wb") as destination:
                        shutil.copyfileobj(reply, destination)
        return 0
    except (OSError, PhoneError, ValueError) as error:
        parser.exit(1, f"phonehw: {error}\n")
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
