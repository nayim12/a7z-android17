#!/usr/bin/env python3
"""List or extract files from an Allwinner IMAGEWTY firmware image (unencrypted, format v3),
such as Radxa's a733_android13_radxa_a7z_*.img.
   imagewty.py IMAGE list
   imagewty.py IMAGE extract OUTDIR [NAME ...]   (default: all files)"""
import os, struct, sys


def entries(path):
    f = open(path, 'rb')
    h = f.read(0x60)
    if h[:8] != b'IMAGEWTY':
        sys.exit('not an IMAGEWTY image (or encrypted)')
    count = struct.unpack_from('<I', h, 0x3c)[0]
    for i in range(count):
        f.seek(0x400 + i * 0x400)
        e = f.read(0x400)
        name = e[0x24:0x124].split(b'\0')[0].decode()
        stored, size, off = struct.unpack_from('<I', e, 0x124)[0], struct.unpack_from('<I', e, 0x12c)[0], struct.unpack_from('<I', e, 0x134)[0]
        yield name, off, size, stored


def extract(path, out, want=()):
    want = set(want)
    os.makedirs(out, exist_ok=True)
    f = open(path, 'rb')
    for n, o, s, _ in entries(path):
        if want and n not in want:
            continue
        dst = os.path.join(out, n)
        if os.path.exists(dst) and os.path.getsize(dst) == s:
            continue
        f.seek(o)
        with open(os.path.join(out, n), 'wb') as w:
            left = s
            while left:
                b = f.read(min(left, 1 << 24)); w.write(b); left -= len(b)
        print('extracted', n, s)


if __name__ == '__main__':
    if sys.argv[2] == 'list':
        for n, o, s, _ in entries(sys.argv[1]):
            print('%-28s offset 0x%010x size %d' % (n, o, s))
    else:
        extract(sys.argv[1], sys.argv[3], sys.argv[4:])
