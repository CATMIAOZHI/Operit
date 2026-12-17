#!/usr/bin/env python3
"""Writes modules.json, the list Orbit reads to download its modules, for the .orbitmod files given.

    python make_catalog.py --out modules.json out/*.orbitmod

Publish the list and the files together on the `orbit-modules` release of CATMIAOZHI/OperitResources
(`gh release upload orbit-modules modules.json *.orbitmod --clobber`). Orbit only uses the list to
find a file; each module is still checked against Orbit's signing key when it is installed.
"""
import argparse
import hashlib
import json
import os
import zipfile


def entry(path):
    with zipfile.ZipFile(path) as z:
        manifest = json.loads(z.read('native-manifest.json'))
    with open(path, 'rb') as f:
        digest = hashlib.sha256(f.read()).hexdigest()
    return {
        'id': manifest['id'],
        'version': manifest['version'],
        'versionCode': manifest['versionCode'],
        'abi': manifest['abi'],
        'file': os.path.basename(path),
        'bytes': os.path.getsize(path),
        'sha256': digest,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--out', required=True)
    parser.add_argument('modules', nargs='+')
    args = parser.parse_args()
    catalog = {'format': 1, 'modules': [entry(p) for p in sorted(args.modules)]}
    with open(args.out, 'w', encoding='utf-8', newline='\n') as f:
        json.dump(catalog, f, indent=2)
        f.write('\n')


if __name__ == '__main__':
    main()
