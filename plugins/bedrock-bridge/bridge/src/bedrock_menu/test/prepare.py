"""Assemble an offline SDK consumer test in a new sibling of the supplied SDK."""

import argparse
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
SRC = HERE.parent
sys.path.insert(0, str(SRC))
from vectors import PLAYER, TICKET, compound, number, show, string, text


def command(sender):
    player = number('player', PLAYER) if sender == 'player' else b''
    return compound(text('command', 'bedmenu'), text('sender', sender), player,
                    b'\x0a' + string('args') + b'\x00', b'\x0a' + string('raw') + b'\x00')


def header():
    data = {
        'player_command': command('player'),
        'console_command': command('console'),
        'features_args': compound(number('player', PLAYER)),
        'show_args': show('Crafting tips', 'What do you want to make?', ('Wooden planks', 'Crafting table')),
        'poll_args': compound(number('player', PLAYER), number('request', TICKET)),
    }
    return ''.join('static const uint8_t ' + name + '[] = {' +
                   ','.join(map(str, payload)) + '};\n' for name, payload in data.items())


def prepare(folder, sdk=None):
    selected = sdk.as_posix() if sdk else '../sdk'
    sdk = sdk or folder.parent / 'sdk'
    if not (sdk / 'include' / 'calcite_v1.h').is_file() or not (sdk / 'attrs.calx').is_file():
        raise SystemExit('The destination needs a sibling sdk directory from the matching host.')
    folder.mkdir()

    def stage(name, content):
        (folder / name).write_text(content, encoding='utf-8', newline='\n')

    manifest = (SRC / 'calx.toml').read_text('utf-8')
    manifest = manifest.replace('"../sdk"', json.dumps(selected))
    include = json.dumps(selected + '/include')
    stage('calx.toml', manifest + f'\n[c]\nsources = ["probe.c"]\ninclude = [{include}]\n')
    stage('bedrock_ui.calx', (SRC / 'bedrock_ui.calx').read_text('utf-8'))
    stage('probe.c', (HERE / 'probe.c').read_text('utf-8'))
    stage('cases.h', header())
    source = (SRC / 'bedrock_menu.calx').read_text('utf-8')
    stage('runner.calx', source + '\n' + (HERE / 'runner.calx').read_text('utf-8'))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder', type=Path, help='New test folder beside sdk/')
    parser.add_argument('--sdk', type=Path, help='Optional alternative SDK directory')
    opts = parser.parse_args()
    prepare(opts.folder.resolve(), opts.sdk.resolve() if opts.sdk else None)
