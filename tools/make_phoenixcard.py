#!/usr/bin/env python3
"""Turn a built a7z-android17.img into an Allwinner firmware package for PhoenixCard.

    python3 make_phoenixcard.py --radxa a733_android13_radxa_a7z_20250917_uart0.img \
                                --image a7z-android17.img --out a7z-android17-phoenixcard.img

The package is Radxa's own package with super, vbmeta, vbmeta_system and vbmeta_vendor replaced and
the partition tables (sys_partition.fex, sunxi_mbr.fex, dlinfo.fex, sunxi_gpt.fex) changed for the
new super size. PhoenixCard ("Startup" mode) writes it and makes the data partition (UDISK) fill the card,
so grow_userdata.py is not needed for a card made this way.

    python3 make_phoenixcard.py --radxa RADXA.img --identity --out x.img   # self-test: must equal RADXA.img"""
import argparse, hashlib, os, re, struct, sys, zlib

ENT = 0x400
BS = 4096


def addsum(b):
    b = b + b'\0' * ((-len(b)) % 4)
    return sum(struct.unpack('<%dI' % (len(b) // 4), b)) & 0xffffffff


class Package:
    def __init__(self, path):
        self.path = path
        f = self.f = open(path, 'rb')
        self.head = f.read(ENT)
        assert self.head[:8] == b'IMAGEWTY', 'not an unencrypted IMAGEWTY package'
        self.count = struct.unpack_from('<I', self.head, 0x3c)[0]
        self.ents = []
        for i in range(self.count):
            e = f.read(ENT)
            name = e[0x24:0x124].split(b'\0')[0].decode()
            st, sz, off = (struct.unpack_from('<Q', e, o)[0] for o in (0x124, 0x12c, 0x134))
            self.ents.append([name, e, off, sz, st])

    def read(self, name):
        for n, e, off, sz, st in self.ents:
            if n == name:
                self.f.seek(off); return self.f.read(sz)
        raise KeyError(name)


def write_package(pkg, out, new):
    """new: {name: bytes or (path, size)}; everything else is copied from pkg."""
    off = ENT * (1 + pkg.count)
    layout = []
    for n, e, o, sz, st in pkg.ents:
        if n in new:
            v = new[n]
            sz = len(v) if isinstance(v, (bytes, bytearray)) else v[1]
            st = (sz + 15) // 16 * 16
        layout.append((n, e, o, sz, st, off))
        off += (st + ENT - 1) // ENT * ENT
    total = off
    h = bytearray(pkg.head)
    struct.pack_into('<Q', h, 0x18, total)
    with open(out, 'wb') as w:
        w.write(h)
        for n, e, o, sz, st, no in layout:
            e = bytearray(e)
            struct.pack_into('<QQQ', e, 0x124, st, sz, no)
            w.write(e)
        for n, e, o, sz, st, no in layout:
            assert w.tell() == no
            if n in new and isinstance(new[n], (bytes, bytearray)):
                w.write(new[n])
            elif n in new:
                with open(new[n][0], 'rb') as s:
                    left = sz
                    while left:
                        b = s.read(min(left, 1 << 24)); w.write(b); left -= len(b)
            else:
                pkg.f.seek(o); left = sz
                while left:
                    b = pkg.f.read(min(left, 1 << 24)); w.write(b); left -= len(b)
            w.write(b'\0' * (st - sz) + b'\xcd' * ((st + ENT - 1) // ENT * ENT - st))   # as Radxa's packer
    return total


# ---------------------------------------------------------------- tables
def gpt_parts(path):
    with open(path, 'rb') as f:
        f.seek(512); h = f.read(512)
        assert h[:8] == b'EFI PART'
        elba, n, es = struct.unpack_from('<QII', h, 72)
        f.seek(elba * 512); E = f.read(n * es)
    out = {}
    for i in range(n):
        e = E[i * es:(i + 1) * es]; a, b = struct.unpack_from('<QQ', e, 32)
        if a:
            out[e[56:128].decode('utf-16-le').rstrip('\0')] = (a, b)
    return out


def fix_sunxi_mbr(m, super_len):
    out = bytearray(m); C = 16384
    for c in range(len(m) // C):
        b = out[c * C:(c + 1) * C]
        cnt = struct.unpack_from('<I', b, 24)[0]
        delta = None
        for i in range(cnt):
            p = 32 + i * 128
            name = bytes(b[p + 32:p + 48]).split(b'\0')[0]
            ah, al, lh, ll = struct.unpack_from('<IIII', b, p)
            if name == b'super':
                s_addr = (ah << 32) | al; old = (lh << 32) | ll; delta = super_len - old
                struct.pack_into('<II', b, p + 8, super_len >> 32, super_len & 0xffffffff)
            elif delta is not None:
                a = ((ah << 32) | al) + delta
                struct.pack_into('<II', b, p, a >> 32, a & 0xffffffff)
        assert delta is not None
        struct.pack_into('<I', b, 0, zlib.crc32(bytes(b[4:])))
        out[c * C:(c + 1) * C] = b
    return bytes(out), delta


def fix_dlinfo(d, super_len):
    b = bytearray(d); cnt = struct.unpack_from('<I', b, 16)[0]
    delta = None
    for i in range(cnt):
        p = 32 + i * 72
        name = bytes(b[p:p + 16]).split(b'\0')[0]
        ah, al, lh, ll = struct.unpack_from('<IIII', b, p + 16)
        if name == b'super':
            delta = super_len - ((lh << 32) | ll)
            struct.pack_into('<II', b, p + 24, super_len >> 32, super_len & 0xffffffff)
        elif delta is not None:
            a = ((ah << 32) | al) + delta
            struct.pack_into('<II', b, p + 16, a >> 32, a & 0xffffffff)
    struct.pack_into('<I', b, 0, zlib.crc32(bytes(b[4:])))
    return bytes(b)


def fix_sunxi_gpt(g, super_len):
    b = bytearray(g); h = 512
    elba, n, es = struct.unpack_from('<QII', b, h + 72)
    delta = None
    for i in range(n):
        p = elba * 512 + i * es
        f, l = struct.unpack_from('<QQ', b, p + 32)
        name = bytes(b[p + 56:p + 128]).decode('utf-16-le').rstrip('\0')
        if not f:
            continue
        if name == 'super':
            delta = super_len - (l - f + 1); l = f + super_len - 1
        elif delta is not None:
            f += delta; l += delta
        struct.pack_into('<QQ', b, p + 32, f, l)
    my, alt, first, last = struct.unpack_from('<QQQQ', b, h + 24)
    struct.pack_into('<Q', b, h + 32, alt + delta)
    struct.pack_into('<Q', b, h + 48, last + delta)
    struct.pack_into('<I', b, h + 88, zlib.crc32(bytes(b[elba * 512:elba * 512 + n * es])))
    hs = struct.unpack_from('<I', b, h + 12)[0]
    struct.pack_into('<I', b, h + 16, 0)
    struct.pack_into('<I', b, h + 16, zlib.crc32(bytes(b[h:h + hs])))
    return bytes(b)


def fix_sys_partition(text, super_len):
    t = text.decode('utf-8', 'surrogateescape')
    t2, n = re.subn(r'(name\s*=\s*super\s*\r?\n\s*size\s*=\s*)\d+', lambda m: m.group(1) + str(super_len), t)
    assert n == 1, 'super entry not found in sys_partition.fex'
    return t2.encode('utf-8', 'surrogateescape')


# ---------------------------------------------------------------- sparse
def write_sparse(img, start, nbytes, out):
    """Android sparse image of img[start:start+nbytes]; zero runs become FILL(0) chunks so that
    PhoenixCard writes them (the card may hold old data)."""
    assert nbytes % BS == 0
    nblk = nbytes // BS
    chunks = []                     # (type, nblocks)
    with open(img, 'rb') as f, open(out + '.raw', 'wb') as raw:
        f.seek(start)
        cur, run = None, 0
        for _ in range(nblk):
            b = f.read(BS)
            t = 'fill' if b.count(0) == BS else 'raw'
            if t == 'raw':
                raw.write(b)
            if t == cur:
                run += 1
            else:
                if cur:
                    chunks.append((cur, run))
                cur, run = t, 1
        chunks.append((cur, run))
    with open(out, 'wb') as o, open(out + '.raw', 'rb') as raw:
        o.write(struct.pack('<IHHHHIIII', 0xED26FF3A, 1, 0, 28, 12, BS, nblk, len(chunks), 0))
        for t, n in chunks:
            if t == 'raw':
                o.write(struct.pack('<HHII', 0xCAC1, 0, n, 12 + n * BS))
                left = n * BS
                while left:
                    b = raw.read(min(left, 1 << 24)); o.write(b); left -= len(b)
            else:
                o.write(struct.pack('<HHII', 0xCAC2, 0, n, 16) + b'\0\0\0\0')
    os.remove(out + '.raw')
    return len(chunks)


def file_addsum(path):
    s = 0
    with open(path, 'rb') as f:
        for b in iter(lambda: f.read(1 << 24), b''):
            s = (s + addsum(b)) & 0xffffffff
    return s


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--radxa', required=True)
    ap.add_argument('--image')
    ap.add_argument('--out', required=True)
    ap.add_argument('--work', default='.')
    ap.add_argument('--identity', action='store_true')
    a = ap.parse_args()
    pkg = Package(a.radxa)
    if a.identity:
        write_package(pkg, a.out, {})
        same = hashlib.sha256(open(a.out, 'rb').read()).digest() == hashlib.sha256(open(a.radxa, 'rb').read()).digest()
        print('identity repack equals input:', same)
        sys.exit(0 if same else 1)

    parts = gpt_parts(a.image)
    s0, s1 = parts['super']; super_len = s1 - s0 + 1
    print('super %d sectors (%.2f GiB)' % (super_len, super_len / 2097152))
    new = {}
    new['sys_partition.fex'] = fix_sys_partition(pkg.read('sys_partition.fex'), super_len)
    new['sunxi_mbr.fex'], delta = fix_sunxi_mbr(pkg.read('sunxi_mbr.fex'), super_len)
    new['dlinfo.fex'] = fix_dlinfo(pkg.read('dlinfo.fex'), super_len)
    new['sunxi_gpt.fex'] = fix_sunxi_gpt(pkg.read('sunxi_gpt.fex'), super_len)
    print('partitions after super move by %d sectors' % delta)
    with open(a.image, 'rb') as f:
        for part, fn in (('vbmeta_a', 'vbmeta.fex'), ('vbmeta_system_a', 'vbmeta_system.fex'),
                         ('vbmeta_vendor_a', 'vbmeta_vendor.fex')):
            p0, p1 = parts[part]; f.seek(p0 * 512); d = f.read((p1 - p0 + 1) * 512).rstrip(b'\0')
            d += b'\0' * ((-len(d)) % BS)
            new[fn] = d
        # boot / vendor_boot carry the CPU overclock patches: same length as Radxa's files
        sizes = {n: sz for n, e, off, sz, st in pkg.ents}
        for part, fn in (('boot_a', 'boot.fex'), ('vendor_boot_a', 'vendor_boot.fex')):
            p0, p1 = parts[part]; assert sizes[fn] <= (p1 - p0 + 1) * 512
            f.seek(p0 * 512); new[fn] = f.read(sizes[fn])
            if 'V' + fn in sizes:
                new['V' + fn] = struct.pack('<I', addsum(new[fn]))
    sp = os.path.join(a.work, 'super.fex')
    n = write_sparse(a.image, s0 * 512, super_len * 512, sp)
    print('super.fex: %d chunks, %d bytes' % (n, os.path.getsize(sp)))
    new['super.fex'] = (sp, os.path.getsize(sp))
    for fn in ('vbmeta.fex', 'vbmeta_system.fex', 'vbmeta_vendor.fex'):
        new['V' + fn] = struct.pack('<I', addsum(new[fn]))
    new['Vsuper.fex'] = struct.pack('<I', file_addsum(sp))
    total = write_package(pkg, a.out, new)
    os.remove(sp)
    print('written', a.out, total, 'bytes')


if __name__ == '__main__':
    main()
