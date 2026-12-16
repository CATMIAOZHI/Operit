#!/usr/bin/env python3
"""Packs and signs an Orbit native module (.orbitmod).

    python pack_module.py --id orbit.proxy --title "Orbit Proxy" --version 0.9.6-1 --version-code 1 \
        --abi arm64-v8a --key <private key .pem> --out orbit.proxy-arm64-v8a.orbitmod \
        --lib libconcord.so --lib liborbit_concord_jni.so --asset shaders/a.frag=assets/shaders/a.frag

Libraries load in the order given. The private key never belongs in the repository.
"""
import argparse
import base64
import hashlib
import json
import os
import zipfile

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

FORMAT = 1
HOST_API = 1


def sha256(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 16), b''):
            h.update(chunk)
    return h.hexdigest()


def main():
    p = argparse.ArgumentParser()
    p.add_argument('--id', required=True)
    p.add_argument('--title', default='')
    p.add_argument('--version', required=True)
    p.add_argument('--version-code', type=int, required=True)
    p.add_argument('--abi', required=True)
    p.add_argument('--min-sdk', type=int, default=26)
    p.add_argument('--key', required=True)
    p.add_argument('--key-id', default='orbit-2026')
    p.add_argument('--license', default='')
    p.add_argument('--out', required=True)
    p.add_argument('--lib', action='append', default=[], help='a library, loaded in the order given')
    p.add_argument('--asset', action='append', default=[], help='source=assets/path')
    a = p.parse_args()

    entries = []  # (source, path in package)
    libraries = []
    for lib in a.lib:
        path = f'lib/{a.abi}/{os.path.basename(lib)}'
        entries.append((lib, path))
        libraries.append(path)
    for asset in a.asset:
        source, target = asset.split('=', 1)
        if not target.startswith('assets/'):
            raise SystemExit(f'{target} must start with assets/')
        entries.append((source, target))

    manifest = {
        'format': FORMAT,
        'id': a.id,
        'title': a.title,
        'version': a.version,
        'versionCode': a.version_code,
        'hostApi': HOST_API,
        'minSdk': a.min_sdk,
        'abi': a.abi,
        'keyId': a.key_id,
        'libraries': libraries,
        'files': [{'path': t, 'size': os.path.getsize(s), 'sha256': sha256(s)} for s, t in entries],
        'license': a.license,
    }
    manifest_bytes = json.dumps(manifest, ensure_ascii=False, indent=2).encode('utf-8')
    with open(a.key, 'rb') as f:
        key = serialization.load_pem_private_key(f.read(), None)
    signature = base64.b64encode(key.sign(manifest_bytes, ec.ECDSA(hashes.SHA256())))

    with zipfile.ZipFile(a.out, 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr('native-manifest.json', manifest_bytes)
        z.writestr('native-manifest.sig', signature)
        for source, target in entries:
            z.write(source, target)
    print(json.dumps({'out': a.out, 'size': os.path.getsize(a.out), 'sha256': sha256(a.out),
                      'id': a.id, 'version': a.version, 'versionCode': a.version_code, 'abi': a.abi}))


if __name__ == '__main__':
    main()
