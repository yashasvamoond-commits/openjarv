#!/usr/bin/env python3
"""Reproduce the selected Python asset bundle from the pinned upstream revision.

Pass a local upstream checkout, or omit to fetch into a temporary directory.
No pip install of the desktop distribution takes place.
"""
import argparse
from pathlib import Path
import shutil
import subprocess
import tempfile

PIN = '5d8352a340a6bf65e0fb3b423d86351ce258a9f3'
ROOT = Path(__file__).resolve().parents[1]
FILES = ['__init__.py', 'core/__init__.py', 'core/types.py', 'core/registry.py',
         'core/utils.py', 'core/paths.py', 'memory/store.py']


def bundle(source):
    actual = subprocess.check_output(['git','-C',str(source),'rev-parse','HEAD'],text=True).strip()
    if actual != PIN:
        raise SystemExit(f'Expected {PIN}, found {actual}; review the port before upgrading')
    for filename in FILES:
        dest = ROOT / 'vendor/openjarvis' / filename
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source / 'src/openjarvis' / filename, dest)
    shutil.copyfile(source / 'LICENSE', ROOT / 'vendor/LICENSE')
    (ROOT / 'vendor/openjarvis/memory/__init__.py').write_text(
        '"""Mobile subset: persistent fact storage without desktop service imports."""\n')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('checkout', nargs='?', type=Path)
    args = parser.parse_args()
    if args.checkout:
        bundle(args.checkout.resolve())
    else:
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / 'source'
            subprocess.run(['git','init',str(source)],check=True)
            subprocess.run(['git','-C',str(source),'fetch','--depth=1',
                            'https://github.com/open-jarvis/OpenJarvis.git',PIN],check=True)
            subprocess.run(['git','-C',str(source),'checkout','--detach','FETCH_HEAD'],check=True)
            bundle(source)
