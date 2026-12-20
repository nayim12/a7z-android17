#!/usr/bin/env python3
"""Block patch between two images, working on 4 KiB blocks.

For each block of DST that differs from the same block of SRC the patch stores one of:
  * a COPY record: "take block N of SRC" (the block moved; no data is stored),
  * a ZERO record: the block becomes zero,
  * a NEW record: zlib(new) for blocks that were replaced as a whole (filesystem metadata),
  * an XOR record: zlib(old ^ new) for blocks this project edited (a few bytes changed).
So the patch carries no block of SRC by itself and is useless without the original image.

   xorpatch.py make  SRC DST PATCH     build PATCH that turns SRC into DST
   xorpatch.py apply SRC OUT PATCH     rebuild DST as OUT (SRC is zero-extended if DST is longer)
   xorpatch.py stat  SRC PATCH         count the record kinds

The patch records the sha256 of SRC and DST; apply refuses a wrong SRC and checks OUT."""
import hashlib, os, struct, sys, zlib

MAGIC1 = b'A7ZXOR1\0'
MAGIC2 = b'A7ZXOR2\0'
BS = 4096
ZERO = bytes(BS)
COPY = 0x80000000          # record length value: payload is <Q source block index>
LIT = 0x40000000           # record length flag: payload is zlib(new block)


def sha(path, length):
    h = hashlib.sha256(); left = length
    with open(path, 'rb') as f:
        while left:
            b = f.read(min(left, 1 << 24))
            if not b:
                h.update(b'\0' * left); break
            h.update(b); left -= len(b)
    return h.digest()


def blocks(path, length):
    with open(path, 'rb') as f:
        for i in range(0, length, BS):
            b = f.read(BS)
            if len(b) < BS:
                b = b + b'\0' * (BS - len(b))
            yield i // BS, b


def xor(a, b):
    return (int.from_bytes(a, 'little') ^ int.from_bytes(b, 'little')).to_bytes(BS, 'little')


def key(b):
    return hashlib.blake2b(b, digest_size=16).digest()


def make(src, dst, out):
    ssz, dsz = os.path.getsize(src), os.path.getsize(dst)
    assert dsz % BS == 0
    index = {}
    for i, b in blocks(src, ssz):
        if b != ZERO:
            index.setdefault(key(b), i)
    recs, kinds = [], {'copy': 0, 'zero': 0, 'xor': 0, 'new': 0}
    with open(src, 'rb') as sf:
        for (i, a), (_, b) in zip(blocks(src, dsz), blocks(dst, dsz)):
            if a == b:
                continue
            if b == ZERO:
                recs.append((i, 0, b'')); kinds['zero'] += 1; continue
            j = index.get(key(b))
            if j is not None:
                sf.seek(j * BS)
                if sf.read(BS) == b:
                    recs.append((i, COPY, struct.pack('<Q', j))); kinds['copy'] += 1; continue
            # where the new block is zero but the old one is not, old ^ new would show the old
            # bytes as they are: such blocks were replaced (metadata), so store the new content
            if sum(1 for x, y in zip(a, b) if y == 0 and x != 0) > BS // 4:
                c = zlib.compress(b, 9)
                recs.append((i, LIT | len(c), c)); kinds['new'] += 1; continue
            c = zlib.compress(xor(a, b), 9)
            recs.append((i, len(c), c)); kinds['xor'] += 1
    with open(out, 'wb') as f:
        f.write(MAGIC2 + struct.pack('<QQI', ssz, dsz, len(recs)) + sha(src, ssz) + sha(dst, dsz))
        for i, ln, c in recs:
            f.write(struct.pack('<QI', i, ln) + c)
    print('%d changed blocks %s, patch %d bytes' % (len(recs), kinds, os.path.getsize(out)))


def read_patch(patch):
    p = open(patch, 'rb')
    hd = p.read(8 + 20 + 64)
    assert hd[:8] in (MAGIC1, MAGIC2), 'not a patch'
    ssz, dsz, n = struct.unpack_from('<QQI', hd, 8)
    recs = {}
    for _ in range(n):
        i, ln = struct.unpack('<QI', p.read(12))
        if ln == COPY and hd[:8] == MAGIC2:
            recs[i] = ('copy', struct.unpack('<Q', p.read(8))[0])
        elif ln & LIT and hd[:8] == MAGIC2:
            recs[i] = ('new', p.read(ln & ~LIT))
        else:
            recs[i] = ('xor', p.read(ln)) if ln else ('zero', None)
    return ssz, dsz, hd[28:60], hd[60:92], recs


def apply(src, out, patch):
    ssz, dsz, s_sha, d_sha, recs = read_patch(patch)
    assert os.path.getsize(src) == ssz and sha(src, ssz) == s_sha, 'wrong source image for this patch'
    h = hashlib.sha256()
    with open(out, 'wb') as w, open(src, 'rb') as sf:
        for i, b in blocks(src, dsz):
            r = recs.get(i)
            if r:
                kind, v = r
                if kind == 'zero':
                    b = ZERO
                elif kind == 'copy':
                    sf.seek(v * BS); b = sf.read(BS); b += b'\0' * (BS - len(b))
                elif kind == 'new':
                    b = zlib.decompress(v)
                else:
                    b = xor(b, zlib.decompress(v))
            w.write(b); h.update(b)
    assert h.digest() == d_sha, 'result does not match the expected image'
    print('ok', out, h.hexdigest())


def stat(src, patch):
    ssz, dsz, _, _, recs = read_patch(patch)
    k = {}
    for kind, _ in recs.values():
        k[kind] = k.get(kind, 0) + 1
    print(os.path.basename(patch), 'src', ssz, 'dst', dsz, k)


if __name__ == '__main__':
    cmd = sys.argv[1]
    {'make': make, 'apply': apply, 'stat': stat}[cmd](*sys.argv[2:])
