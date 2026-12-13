"""Call Android phone sensors from a Ubuntu process on the same device."""

import argparse
import json
from pathlib import Path


from phonehw import Phone


class PhoneSensors(Phone):
    """Compatibility name for the phonehw client."""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("capabilities")
    photo = commands.add_parser("photo")
    photo.add_argument("output", type=Path)
    photo.add_argument("--facing", choices=("front", "back"), default="back")
    record = commands.add_parser("record")
    record.add_argument("output", type=Path)
    record.add_argument("--seconds", type=int, choices=range(1, 6), default=3)
    args = parser.parse_args()

    try:
        sensors = PhoneSensors()
        if args.command == "capabilities":
            print(json.dumps(sensors.capabilities(), ensure_ascii=False))
        elif args.command == "photo":
            args.output.write_bytes(sensors.photo(args.facing))
        else:
            args.output.write_bytes(sensors.record(args.seconds))
    except (OSError, RuntimeError, ValueError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
