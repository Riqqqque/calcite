"""Shared wire fixtures for the native and WebAssembly caller tests."""
from struct import pack

PLAYER = 0x010000010000002A
YES = "You are connected through the Bedrock bridge."
UNKNOWN = "Your client type is unknown."
IN_GAME = "Run this command in game."


def string(text):
    data = text.encode("ascii")
    return pack(">H", len(data)) + data


def field(kind, key, data):
    return bytes([kind]) + string(key) + data


def compound(*fields):
    return b"\x0a" + b"".join(fields) + b"\x00"


def command_spec():
    return compound(field(9, "path", b"\x08" + pack(">I", 1) + string("bedclient")),
                    field(9, "args", bytes(5)), field(3, "optional_from", pack(">i", -1)),
                    field(8, "scope", string("global")), field(1, "console", b"\x01"))


def integer(n):
    return b"\x03" + pack(">i", n)


def case(name, *, player=PLAYER, sender="player", feature=1, lookup=0, status=0, data=b"", expected=UNKNOWN):
    target = field(4, "player", pack(">Q", player))
    # Deliberately include a player field for other source kinds, and a forged
    # target argument for everyone. Neither may override the command sender.
    payload = compound(field(8, "command", string("bedclient")), field(8, "sender", string(sender)),
                       target, field(10, "args", field(4, "target", pack(">Q", PLAYER + 99)) + b"\0"),
                       field(10, "raw", b"\0"))
    person = sender == "player"
    should_lookup = person and feature == 1
    should_call = should_lookup and lookup == 0
    return dict(name=name, command=payload.hex(), query=compound(target).hex(), feature=feature, lookup=lookup,
                status=status, data=data.hex(), expected=(b"\x08" + string(expected if person else IN_GAME)).hex(),
                flags=[int(person), int(should_lookup), int(should_call), int(not person)])


def vectors():
    return [
        case("verified", data=integer(1), expected=YES),
        case("unknown", data=integer(0)),
        case("missing-feature", feature=0),
        case("feature-error", feature=-4),
        case("missing-provider-or-incompatible-version", lookup=-9),
        case("unsupported-service-lookup", lookup=-4),
        case("lookup-denied", lookup=-10),
        case("stale-lookup", lookup=-3),
        case("unapproved", status=-10),
        case("wrong-scope", status=-5),
        case("missing-capability", status=-7),
        case("provider-gone", status=-9),
        case("stale", status=-3, data=integer(1)),
        case("wrong-player-kind", player=0x020000010000002A, status=-2, data=integer(1)),
        case("stale-generation", player=PLAYER + (2 << 32), status=-3, data=integer(1)),
        case("io-error", status=-17),
        case("service-failed", status=-20, data=integer(1)),
        case("empty"),
        case("truncated", data=b"\x03\x00"),
        case("trailing", data=integer(1) + b"\0"),
        case("byte", data=b"\x01\x01"),
        case("short", data=b"\x02\0\x01"),
        case("long", data=b"\x04" + pack(">Q", 1)),
        case("negative", data=integer(-1)),
        case("unrecognized", data=integer(3)),
        case("console", sender="console"),
        case("rcon", sender="rcon"),
        case("different-player", player=PLAYER + 49, data=integer(1), expected=YES),
        case("next-generation", player=PLAYER + (1 << 32), data=integer(0)),
        case("recovered", player=PLAYER + (1 << 32), data=integer(1), expected=YES),
    ]


def c_header(rows):
    def array(hex_text):
        return "{" + (",".join(map(str, bytes.fromhex(hex_text))) or "0") + "}"

    entries = []
    for row in rows:
        values = [str(row[k]) for k in ("feature", "lookup", "status")] + list(map(str, row["flags"]))
        for key in ("command", "query", "data", "expected"):
            n = len(row[key]) // 2
            if n > 180:
                raise ValueError("oversized fixture")
            values.extend((str(n), array(row[key])))
        entries.append("{" + ", ".join(values) + "}")
    return ("static const uint8_t spec[] = " + array(command_spec().hex()) + ";\n"
            "static const Case cases[] = {\n" + ",\n".join(entries) + "\n};\n")
