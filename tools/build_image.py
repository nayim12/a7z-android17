#!/usr/bin/env python3
"""Build a flashable SD-card image of Android 17 (Google GMS GSI) for the Radxa Cubie A7Z.

Inputs (you download them yourself, see README.md):
  --radxa   a733_android13_radxa_a7z_20250917_uart0.img   (Radxa's Android 13 image, IMAGEWTY format)
  --gsi     gsi_gms_arm64-exp-CP4A.261205.010-16984108-9f271aa6.zip  (Google's Android 17 GMS GSI)
  --key     your AVB signing key (RSA 2048 PEM); created if it does not exist
Output:
  --out     raw disk image for balenaEtcher / Rufus / dd

Needs: Linux (or WSL), python3 with the 'cryptography' module, about 30 GB free disk space.
Everything is checked against the sha256 sums in patches/manifest.json."""
import argparse, hashlib, json, os, shutil, struct, sys, uuid, zipfile, zlib

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import imagewty, xorpatch                                    # noqa: E402
from cryptography.hazmat.primitives import hashes, serialization      # noqa: E402
from cryptography.hazmat.primitives.asymmetric import padding, rsa    # noqa: E402

PATCHES = os.path.join(HERE, '..', 'patches')
MiB, GiB = 1 << 20, 1 << 30
# sizes of super / system_a come from patches/manifest.json (super_bytes, system_start, system_sectors)


def log(*a):
    print('[build]', *a, flush=True)


def sha256_file(p):
    h = hashlib.sha256()
    with open(p, 'rb') as f:
        for b in iter(lambda: f.read(1 << 24), b''):
            h.update(b)
    return h.hexdigest()


def check(path, want, what):
    got = sha256_file(path)
    if got != want:
        sys.exit('%s: sha256 %s, expected %s' % (what, got, want))
    log('ok', what)


# ---------------------------------------------------------------- sparse image
def unsparse(src, dst):
    f = open(src, 'rb')
    magic, maj, mi, fhs, chs, bs, nblk, nchunk, _ = struct.unpack('<IHHHHIIII', f.read(28))
    assert magic == 0xED26FF3A, 'not an Android sparse image'
    f.seek(fhs)
    with open(dst, 'wb') as o:
        for _ in range(nchunk):
            ct, _, csz, tsz = struct.unpack('<HHII', f.read(12))
            f.seek(chs - 12, 1)
            n = csz * bs
            if ct == 0xCAC1:
                left = n
                while left:
                    b = f.read(min(left, 1 << 24)); o.write(b); left -= len(b)
            elif ct == 0xCAC2:
                fill = f.read(4)
                o.write(fill * (n // 4))
            elif ct == 0xCAC3:
                o.seek(n, 1)
            elif ct == 0xCAC4:
                f.read(4)
        o.truncate(nblk * bs)


# ---------------------------------------------------------------- AVB (vbmeta)
HDR = '>4sIIQQIQQQQQQQQQQQII'
HT = '>IQQQIIIQQ32sIIII'


class Signer:
    def __init__(self, keypath):
        if not os.path.exists(keypath):
            k = rsa.generate_private_key(public_exponent=65537, key_size=2048)
            open(keypath, 'wb').write(k.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                                      serialization.NoEncryption()))
            log('new signing key written to', keypath)
        self.key = serialization.load_pem_private_key(open(keypath, 'rb').read(), None)
        n = self.key.public_key().public_numbers().n
        bits = n.bit_length(); assert bits == 2048
        n0inv = (-pow(n, -1, 1 << 32)) % (1 << 32)
        self.pk = struct.pack('>II', bits, n0inv) + n.to_bytes(256, 'big') + pow(2, 2 * bits, n).to_bytes(256, 'big')

    def build(self, descs, rb, rbloc, flags, release, maj, mi):
        db = b''.join(struct.pack('>QQ', t, len(b)) + b for t, b in descs)
        aux = db + self.pk
        aux += b'\0' * ((-len(aux)) % 64)
        auth_size = 320
        h = struct.pack(HDR, b'AVB0', maj, mi, auth_size, len(aux), 1, 0, 32, 32, 256, len(db), len(self.pk),
                        len(db) + len(self.pk), 0, 0, len(db), rb, flags, rbloc)
        h = (h + release.ljust(48, b'\0')[:48]).ljust(256, b'\0')
        sig = self.key.sign(h + aux, padding.PKCS1v15(), hashes.SHA256())
        return h + (hashlib.sha256(h + aux).digest() + sig).ljust(auth_size, b'\0') + aux


def parse_vbmeta(d):
    (_, maj, mi, auth, aux, alg, hoff, hsz, soff, ssz, pkoff, pksz, pmoff, pmsz, doff, dsz, rb, flags, rbloc) = \
        struct.unpack_from(HDR, d, 0)
    A = d[256 + auth:256 + auth + aux]
    descs, o = [], doff
    while o < doff + dsz:
        tag, nb = struct.unpack_from('>QQ', A, o)
        descs.append((tag, A[o + 16:o + 16 + nb])); o += 16 + nb
    return dict(maj=maj, mi=mi, rb=rb, flags=flags, rbloc=rbloc, release=d[0x80:0xb0], descs=descs)


def footer_vbmeta(path):
    with open(path, 'rb') as g:
        g.seek(0, 2); g.seek(g.tell() - 64)
        ft = g.read(64); assert ft[:4] == b'AVBf'
        _, _, _, _, vbo, vbs = struct.unpack('>4sIIQQQ', ft[:36])
        g.seek(vbo); return parse_vbmeta(g.read(vbs))


def hashtree(path, size, salt):
    """dm-verity tree (sha256, 4 KiB blocks), returns (root, tree bytes)."""
    cur = bytearray()
    with open(path, 'rb') as f:
        left = size
        while left:
            b = f.read(min(left, 1 << 24)); left -= len(b)
            for i in range(0, len(b), 4096):
                cur += hashlib.sha256(salt + b[i:i + 4096]).digest()
    cur = bytes(cur); levels = []
    while True:
        cur += b'\0' * ((-len(cur)) % 4096); levels.append(cur)
        if len(cur) <= 4096:
            break
        cur = b''.join(hashlib.sha256(salt + cur[i:i + 4096]).digest() for i in range(0, len(cur), 4096))
    return hashlib.sha256(salt + levels[-1]).digest(), b''.join(reversed(levels))


def ht_desc(b):
    x = struct.unpack_from(HT, b, 0)
    r = b[struct.calcsize(HT) + 60:]
    return x, r[:x[10]], r[x[10]:x[10] + x[11]], r[x[10] + x[11]:x[10] + x[11] + x[12]]


def ht_pack(x, name, salt, root, image_size, tree_offset, tree_size, keep_fec=False):
    x = list(x)
    x[1], x[2], x[3] = image_size, tree_offset, tree_size
    if not keep_fec:
        x[6] = x[7] = x[8] = 0
    x[12] = len(root)
    b = struct.pack(HT, *x) + b'\0' * 60 + name + salt + root
    return b + b'\0' * ((-len(b)) % 8)


# ---------------------------------------------------------------- GPT
def gpt_build(template, entries_count, disk_sectors, changes, rename):
    """Rebuild the stock Radxa GPT for a disk of disk_sectors: entries keep names/types/GUIDs,
    start/end come from `changes` {name: (first, last)}."""
    h = template[512:1024]
    elba, ne, es = struct.unpack_from('<QII', h, 72)
    E = bytearray(template[elba * 512:elba * 512 + ne * es])
    out = bytearray(entries_count * 128)
    for i in range(ne):
        t, u, f, l, a = struct.unpack_from('<16s16sQQQ', E, i * es)
        name = E[i * es + 56:i * es + 128].decode('utf-16-le').rstrip('\0')
        if not f:
            continue
        f, l = changes[name]
        name = rename.get(name, name)
        out[i * 128:(i + 1) * 128] = struct.pack('<16s16sQQQ', t, u, f, l, a) + name.encode('utf-16-le').ljust(72, b'\0')
    ecrc = zlib.crc32(out)
    nent_sect = len(out) // 512
    last_usable = disk_sectors - 1 - 1 - nent_sect

    def hdr(my, alt, ent):
        x = bytearray(h[:92])
        struct.pack_into('<QQQQ', x, 24, my, alt, struct.unpack_from('<Q', h, 40)[0], last_usable)
        struct.pack_into('<QII', x, 72, ent, entries_count, 128)
        struct.pack_into('<I', x, 88, ecrc)
        struct.pack_into('<I', x, 16, 0)
        struct.pack_into('<I', x, 16, zlib.crc32(x))
        return bytes(x).ljust(512, b'\0')
    pmbr = bytearray(512)
    pmbr[446:462] = struct.pack('<BBBBBBBBII', 0, 0, 2, 0, 0xEE, 0xFF, 0xFF, 0xFF, 1, min(disk_sectors - 1, 0xFFFFFFFF))
    pmbr[510:512] = b'\x55\xaa'
    main = bytes(pmbr) + hdr(1, disk_sectors - 1, 2) + bytes(out)
    backup = bytes(out) + hdr(disk_sectors - 1, 1, disk_sectors - 1 - nent_sect)
    return main, backup, last_usable


# ---------------------------------------------------------------- main
def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--radxa', required=True)
    ap.add_argument('--gsi', required=True)
    ap.add_argument('--key', required=True)
    ap.add_argument('--out', required=True)
    ap.add_argument('--work', default='work')
    ap.add_argument('--userdata-mib', type=int, default=100,
                    help='data partition size in the image (grow it on the card with grow_userdata.py)')
    a = ap.parse_args()
    man = json.load(open(os.path.join(PATCHES, 'manifest.json')))
    W = a.work; os.makedirs(W, exist_ok=True)
    def wp(n): return os.path.join(W, n)

    # 1. inputs
    check(a.radxa, man['radxa_img_sha256'], 'Radxa image')
    check(a.gsi, man['gsi_zip_sha256'], 'Google GSI zip')
    want = ['boot0_sdcard.fex', 'boot_package.fex', 'sunxi_gpt.fex', 'boot-resource.fex', 'env.fex', 'boot.fex',
            'vendor_boot.fex', 'init_boot.fex', 'super.fex', 'misc.fex', 'vbmeta.fex', 'vbmeta_system.fex',
            'vbmeta_vendor.fex', 'dtbo.fex', 'Reserve0.fex']
    imagewty.extract(a.radxa, W, want)
    if not os.path.exists(wp('super_stock.img')):
        log('unpacking stock super'); unsparse(wp('super.fex'), wp('super_stock.img'))
    with zipfile.ZipFile(a.gsi) as z:
        for n in ('system.img', 'vbmeta.img'):
            if not os.path.exists(wp('gsi_' + n)):
                log('unzipping', n)
                with z.open(n) as s, open(wp('gsi_' + n), 'wb') as d:
                    shutil.copyfileobj(s, d, 1 << 24)

    # 2. vendor (Radxa vendor_a + audio/camera fixes)
    stock = open(wp('super_stock.img'), 'rb')
    def extent(sect, n): stock.seek(sect * 512); return stock.read(n * 512)
    open(wp('vendor_stock.img'), 'wb').write(extent(*man['vendor_extent']))
    xorpatch.apply(wp('vendor_stock.img'), wp('vendor.img'), os.path.join(PATCHES, 'vendor.xorpatch'))
    # 3. system (Google GSI, resized, fixes)
    xorpatch.apply(wp('gsi_system.img'), wp('system.img'), os.path.join(PATCHES, 'system.xorpatch'))
    # 3b. boot / vendor_boot (Radxa): CPU overclock steps. Kernel: the big-core clock driver allows up to
    #     2418 MHz; device tree: locked extra speed steps, all at 1.15 V or less (unlocked by the A7Z Clock app)
    xorpatch.apply(wp('boot.fex'), wp('boot_a7z.img'), os.path.join(PATCHES, 'boot.xorpatch'))
    xorpatch.apply(wp('vendor_boot.fex'), wp('vendor_boot_a7z.img'), os.path.join(PATCHES, 'vendor_boot.xorpatch'))

    sig = Signer(a.key)
    # 4. vbmeta_system: Google's descriptors, our hashtree
    gv = footer_vbmeta(wp('gsi_system.img'))
    ht = [b for t, b in gv['descs'] if t == 1][0]
    x, name, salt, _ = ht_desc(ht)
    isz = os.path.getsize(wp('system.img'))
    log('system hashtree')
    root, tree = hashtree(wp('system.img'), isz, salt)
    assert root.hex() == man['system_root'], 'system hashtree root differs'
    sv = parse_vbmeta(open(wp('vbmeta_system.fex'), 'rb').read())
    descs = [(t, ht_pack(x, name, salt, root, isz, isz, len(tree)) if t == 1 else b) for t, b in gv['descs']]
    vb_system = sig.build(descs, sv['rb'], sv['rbloc'], 0, sv['release'], gv['maj'], gv['mi']).ljust(65536, b'\0')
    # 5. vbmeta_vendor: Radxa's descriptor, new vendor tree (tree already inside vendor.img)
    vv = parse_vbmeta(open(wp('vbmeta_vendor.fex'), 'rb').read())
    vdescs = []
    for t, b in vv['descs']:
        if t == 1:
            vx, vn, vs, _ = ht_desc(b)
            vsize = vx[1]
            vroot, vtree = hashtree(wp('vendor.img'), vsize, vs)
            assert open(wp('vendor.img'), 'rb').read()[vx[2]:vx[2] + len(vtree)] == vtree, 'vendor tree'
            assert vroot.hex() == man['vendor_root'], 'vendor hashtree root differs'
            b = ht_pack(vx, vn, vs, vroot, vx[1], vx[2], vx[3], keep_fec=True)
        vdescs.append((t, b))
    vb_vendor = sig.build(vdescs, vv['rb'], vv['rbloc'], vv['flags'], vv['release'], vv['maj'], vv['mi']).ljust(65536, b'\0')
    # 6. vbmeta_a: Radxa's, with both chains pointing at our key and new boot / vendor_boot hashes
    tv = parse_vbmeta(open(wp('vbmeta.fex'), 'rb').read())
    patched = {b'boot': 'boot_a7z.img', b'vendor_boot': 'vendor_boot_a7z.img'}
    nd = []
    for t, b in tv['descs']:
        if t == 2:
            pnl, sl, dl = struct.unpack_from('>III', b, 40)
            pn = bytes(b[116:116 + pnl])
            if pn in patched:
                size = man['hash_sizes'][pn.decode()]
                salt = b[116 + pnl:116 + pnl + sl]
                with open(wp(patched[pn]), 'rb') as f:
                    dg = hashlib.sha256(salt + f.read(size)).digest()
                b = struct.pack('>Q', size) + b[8:116 + pnl + sl] + dg + b[116 + pnl + sl + dl:]
        elif t == 4:
            loc, pnl, pkl, fl = struct.unpack_from('>IIII', b, 0)
            pn = b[76:76 + pnl]
            if pn in (b'vbmeta_system', b'vbmeta_vendor'):
                b = struct.pack('>IIII', loc, pnl, len(sig.pk), fl) + b'\0' * 60 + pn + sig.pk
                b += b'\0' * ((-len(b)) % 8)
        nd.append((t, b))
    vb_top = sig.build(nd, tv['rb'], tv['rbloc'], tv['flags'], tv['release'], tv['maj'], tv['mi']).ljust(131072, b'\0')

    # 7. super: new partition table, Radxa vendor/product/dlkm, system right after them
    SUPER_SIZE, SYS_START, SYS_SECT = man['super_bytes'], man['system_start'], man['system_sectors']
    assert os.path.getsize(wp('system.img')) + len(tree) <= SYS_SECT * 512
    log('writing super')
    head_stock = extent(0, 2048)
    open(wp('superhead_stock.bin'), 'wb').write(head_stock)
    xorpatch.apply(wp('superhead_stock.bin'), wp('superhead.bin'), os.path.join(PATCHES, 'superhead.xorpatch'))
    with open(wp('super.img'), 'wb') as s:
        s.truncate(SUPER_SIZE)
        s.seek(0); s.write(open(wp('superhead.bin'), 'rb').read())
        for nm, (sect, n) in man['super_copy'].items():
            s.seek(sect * 512); s.write(extent(sect, n))
        s.seek(man['vendor_extent'][0] * 512); s.write(open(wp('vendor.img'), 'rb').read())
        s.seek(SYS_START * 512)
        with open(wp('system.img'), 'rb') as f:
            shutil.copyfileobj(f, s, 1 << 24)
        s.write(tree)

    # 8. disk layout: stock Radxa GPT, new super size, userdata last
    tpl = open(wp('sunxi_gpt.fex'), 'rb').read()
    h = tpl[512:1024]; elba, ne, es = struct.unpack_from('<QII', h, 72)
    E = tpl[elba * 512:elba * 512 + ne * es]
    parts = []
    for i in range(ne):
        t, u, f, l, at = struct.unpack_from('<16s16sQQQ', E, i * es)
        if f:
            parts.append((E[i * es + 56:i * es + 128].decode('utf-16-le').rstrip('\0'), f, l))
    changes, pos = {}, parts[0][1]
    for nm, f, l in parts:
        size = SUPER_SIZE // 512 if nm == 'super' else l - f + 1
        if nm == 'UDISK':
            size = a.userdata_mib * 2048
        changes[nm] = (pos, pos + size - 1); pos += size
    disk = pos + 33 + 1024                                    # backup GPT + 512 KiB slack
    main_gpt, backup_gpt, last_usable = gpt_build(tpl, man['gpt_entries'], disk, changes, man['gpt_rename'])
    assert changes['UDISK'][1] <= last_usable
    contents = {'bootloader_a': 'boot-resource.fex', 'env_a': 'env.fex', 'boot_a': 'boot_a7z.img',
                'vendor_boot_a': 'vendor_boot_a7z.img', 'init_boot_a': 'init_boot.fex', 'misc': 'misc.fex',
                'dtbo_a': 'dtbo.fex', 'Reserve0': 'Reserve0.fex', 'super': 'super.img'}
    blobs = {'vbmeta_a': vb_top, 'vbmeta_system_a': vb_system, 'vbmeta_vendor_a': vb_vendor}
    log('writing', a.out, '%.1f GiB' % (disk * 512 / GiB))
    with open(a.out, 'wb') as o:
        o.truncate(disk * 512)
        o.seek(0); o.write(main_gpt)
        for nm, sect, fn in man['head']:
            o.seek(sect * 512); o.write(open(wp(fn), 'rb').read())
        for sect, hx in man.get('head_raw', []):              # PhoenixCard marker (sector 14)
            o.seek(sect * 512); o.write(bytes.fromhex(hx))
        o.seek((disk - 1 - len(backup_gpt) // 512 + 1) * 512); o.write(backup_gpt)
        for nm, fn in contents.items():
            f0, l0 = changes[nm]
            o.seek(f0 * 512)
            with open(wp(fn), 'rb') as f:
                n = 0
                for b in iter(lambda: f.read(1 << 24), b''):
                    n += len(b); o.write(b)
            assert n <= (l0 - f0 + 1) * 512, nm
        for nm, b in blobs.items():
            f0, l0 = changes[nm]; assert len(b) <= (l0 - f0 + 1) * 512
            o.seek(f0 * 512); o.write(b)
    log('done', a.out)
    for nm, (f0, l0) in changes.items():
        print('  %-16s %10d .. %10d  %8.1f MiB' % (man['gpt_rename'].get(nm, nm), f0, l0, (l0 - f0 + 1) / 2048))


if __name__ == '__main__':
    main()
