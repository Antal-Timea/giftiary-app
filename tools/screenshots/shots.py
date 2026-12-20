"""Store screenshot tooling: an isolated local stack, a fictional dataset, real captures, composition.

Development tooling only; nothing here ships. See README.md for the order of the steps.

    python tools/screenshots/shots.py stack-init
    python tools/screenshots/shots.py stack-start
    python tools/screenshots/shots.py stack-reset --disposable
    python tools/screenshots/shots.py seed [--photos=DIR]
    python tools/screenshots/shots.py build --disposable --worktree=PATH [--low-memory]
    python tools/screenshots/shots.py capture --disposable --serial=emulator-NNNN --commit=SHA
    python tools/screenshots/shots.py compose --run=NAME [--layout=baseline|large] [--compare]
    python tools/screenshots/shots.py stack-stop --disposable
    python tools/screenshots/shots.py monitor --gate=MB | --log=PATH [--interval=SECONDS]
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import build  # noqa: E402
import compose  # noqa: E402
import device  # noqa: E402
import hostwatch  # noqa: E402
import seed  # noqa: E402
import stack  # noqa: E402

COMMANDS = {
    "stack-init": lambda argv: stack.init(),
    "stack-start": lambda argv: stack.start(),
    "stack-reset": stack.reset,
    "stack-stop": stack.stop,
    "seed": seed.seed,
    "build": build.build,
    "capture": device.capture,
    "compose": compose.run,
    "monitor": hostwatch.monitor,
}

if __name__ == "__main__":
    if len(sys.argv) < 2 or sys.argv[1] not in COMMANDS:
        sys.exit(__doc__)
    COMMANDS[sys.argv[1]](sys.argv[2:])
