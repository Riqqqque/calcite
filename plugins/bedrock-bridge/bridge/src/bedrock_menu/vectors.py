"""Deterministic wire examples for one isolated, authorized fake session per case."""

import json
from struct import pack

PLAYER = 0x010000010000002A
TICKET = 42
CALLER = 'bedrock_menu'
BAD_ARGUMENT, NOT_FOUND, DENIED = -1, -9, -10


def string(text):
    # The network NBT payload uses Java modified UTF-8. A supplementary
    # scalar is two UTF-16 units, each written as a three-byte sequence.
    units = text.encode('utf-16-be')
    data = bytearray()
    for i in range(0, len(units), 2):
        unit = int.from_bytes(units[i:i + 2], 'big')
        if unit == 0:
            data += b'\xc0\x80'
        else:
            data += chr(unit).encode('utf-8', 'surrogatepass')
    return pack('>H', len(data)) + data


def number(key, value):
    return b'\x04' + string(key) + pack('>Q', value)


def text(key, value):
    return b'\x08' + string(key) + string(value)


def compound(*entries):
    return b'\x0a' + b''.join(entries) + b'\x00'


def choices(buttons):
    return b'\x09' + string('buttons') + b'\x08' + pack('>i', len(buttons)) + b''.join(map(string, buttons))


def show(title='Guide', body='Choose a tip', buttons=('Wood', 'Stone')):
    return compound(number('player', PLAYER), text('title', title), text('body', body), choices(buttons))


def vector(name, index, args, reply=b'', status=0, caller=CALLER):
    caller_bytes = caller.encode('ascii')
    frame = pack('<IB', index, len(caller_bytes)) + caller_bytes + args
    return dict(name=name, index=index, caller=caller, args_hex=args.hex(), frame_hex=frame.hex(),
                expected_status=status, reply_hex=reply.hex())


def examples():
    p = number('player', PLAYER)
    request = number('request', TICKET)
    ticket = b'\x04' + pack('>Q', TICKET)
    feature = compound(p)
    poll = compound(p, request)
    malformed_list = b'\x09' + string('buttons') + b'\x08\xff\xff\xff\xff'
    yield vector('features', 0, feature, b'\x03' + pack('>i', 3))
    yield vector('show', 1, show(), ticket)
    yield vector('show_supplementary', 1, show('Map \U0001f5fa', 'Line 1\nLine 2', ('Café',)), ticket)
    yield vector('show_empty_body', 1, show(body=''), ticket)
    yield vector('poll_pending', 2, poll, b'\x03' + pack('>i', -1))
    yield vector('poll_second_button', 2, poll, b'\x03' + pack('>i', 1))
    yield vector('poll_expired', 2, poll, b'\x03' + pack('>i', -2))
    yield vector('denied', 0, feature, status=DENIED, caller='other')
    yield vector('unrecognized', 3, feature, status=NOT_FOUND)
    for name, index, args in (
        ('duplicate', 0, compound(p, p)),
        ('unknown_field', 0, compound(p, text('caller', CALLER))),
        ('trailing', 0, feature + b'\x00'),
        ('missing_player', 0, compound()),
        ('null_handle', 0, compound(number('player', 0))),
        ('generation_zero', 0, compound(number('player', 0x010000000000002A))),
        ('wrong_kind', 0, compound(number('player', 0x020000010000002A))),
        ('wrong_type', 0, compound(b'\x03' + string('player') + pack('>i', 42))),
        ('empty_title', 1, show(title='')),
        ('long_title', 1, show(title='é' * 33)),
        ('long_body', 1, show(body='x' * 513)),
        ('empty_label', 1, show(buttons=('',))),
        ('long_label', 1, show(buttons=('a' * 65,))),
        ('zero_buttons', 1, show(buttons=())),
        ('nine_buttons', 1, show(buttons=('x',) * 9)),
        ('negative_count', 1, compound(p, text('title', 'A'), text('body', ''), malformed_list)),
        ('bidi', 1, show(title='A\u202eB')),
        ('format', 1, show(title='A\u00a7B')),
        ('nul', 1, show(title='A\x00B')),
        ('label_lf', 1, show(buttons=('one\ntwo',))),
        ('bad_utf', 1, show().replace(b'Guide', b'Guid\xff')),
        ('missing_ticket', 2, compound(p)),
        ('ticket_zero', 2, compound(p, number('request', 0))),
        ('ticket_sign', 2, compound(p, number('request', 1 << 63))),
        ('too_long', 0, feature.ljust(2049, b'\x00')),
    ):
        yield vector(name, index, args, status=BAD_ARGUMENT)


if __name__ == '__main__':
    print(json.dumps(list(examples()), indent=2))
