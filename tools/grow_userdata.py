#!/usr/bin/env python3
"""Grow the 'userdata' partition of a flashed a7z-android17 card to fill the whole card.

Run it once, after flashing and BEFORE the first boot (Android formats userdata at its size on
first boot; it cannot grow an already formatted one):

    sudo python3 grow_userdata.py /dev/sdX          # the whole card, not a partition
    sudo python3 grow_userdata.py /dev/sdX --dry-run

Works on Linux (also WSL with the card attached, or Debian on the board itself) and on image files.
It only moves the end of 'userdata' (the last partition) and the backup partition table to the end
of the card; all other partitions and their contents stay as they are. It refuses anything that does
not look like this image's partition table."""
import argparse, os, struct, sys, zlib

SECT = 512
ALIGN = 2048                       # keep the end on a 1 MiB boundary


def size_of(path):
    with open(path, 'rb') as f:
        f.seek(0, 2)
        return f.tell()


def header_crc(h):
    x = bytearray(h[:92]); x[16:20] = b'\0\0\0\0'
    return zlib.crc32(x)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('device')
    ap.add_argument('--dry-run', action='store_true')
    a = ap.parse_args()

    disk = size_of(a.device) // SECT
    with open(a.device, 'rb') as f:
        mbr = f.read(SECT); h = f.read(SECT)
        if h[:8] != b'EFI PART' or header_crc(h) != struct.unpack_from('<I', h, 16)[0]:
            sys.exit('no valid GPT at sector 1')
        elba, n, es = struct.unpack_from('<QII', h, 72)
        f.seek(elba * SECT); ents = bytearray(f.read(n * es))
    if zlib.crc32(ents) != struct.unpack_from('<I', h, 88)[0]:
        sys.exit('GPT entry table checksum is wrong')

    parts = []
    for i in range(n):
        e = ents[i * es:(i + 1) * es]
        first, last = struct.unpack_from('<QQ', e, 32)
        if first:
            parts.append((first, i, e[56:128].decode('utf-16-le').rstrip('\0'), last))
    parts.sort()
    names = [p[2] for p in parts]
    if 'super' not in names or 'userdata' not in names or 'vbmeta_system_a' not in names:
        sys.exit('this does not look like an a7z-android17 card (partitions: %s)' % ', '.join(names))
    first, idx, name, last = parts[-1]
    if name != 'userdata':
        sys.exit('userdata is not the last partition (last is %s), nothing done' % name)

    ent_sect = (n * es + SECT - 1) // SECT
    last_usable = disk - 1 - ent_sect - 1
    new_last = ((last_usable + 1) // ALIGN) * ALIGN - 1
    old_mib, new_mib = (last - first + 1) // 2048, (new_last - first + 1) // 2048
    print('card        %d sectors (%.1f GiB)' % (disk, disk * SECT / 2 ** 30))
    print('userdata    sectors %d..%d  %d MiB  ->  %d..%d  %d MiB' % (first, last, old_mib, first, new_last, new_mib))
    if new_last < last:
        sys.exit('the card is smaller than the image, nothing done')
    if new_last == last and struct.unpack_from('<Q', h, 32)[0] == disk - 1:
        print('already full size, nothing to do'); return
    if a.dry_run:
        print('dry run, nothing written'); return

    struct.pack_into('<Q', ents, idx * es + 40, new_last)
    ecrc = zlib.crc32(ents)

    def hdr(my, alt, ent_lba):
        x = bytearray(h[:92])
        struct.pack_into('<QQ', x, 24, my, alt)
        struct.pack_into('<Q', x, 48, last_usable)
        struct.pack_into('<Q', x, 72, ent_lba)
        struct.pack_into('<I', x, 88, ecrc)
        struct.pack_into('<I', x, 16, header_crc(x))
        return bytes(x) + h[92:]

    pm = bytearray(mbr)
    if pm[450] == 0xEE:                                     # protective MBR covers the whole disk
        struct.pack_into('<I', pm, 458, min(disk - 1, 0xFFFFFFFF))
    old_alt = struct.unpack_from('<Q', h, 32)[0]
    with open(a.device, 'r+b') as f:
        if 0 < old_alt < disk and old_alt != disk - 1:       # wipe the old backup header
            f.seek(old_alt * SECT); f.write(bytes(SECT))
        f.seek((disk - 1 - ent_sect) * SECT); f.write(bytes(ents))
        f.seek((disk - 1) * SECT); f.write(hdr(disk - 1, 1, disk - 1 - ent_sect))
        f.seek(elba * SECT); f.write(bytes(ents))
        f.seek(SECT); f.write(hdr(1, disk - 1, elba))
        f.seek(0); f.write(bytes(pm))
        f.flush(); os.fsync(f.fileno())
    print('done: userdata is now %d MiB. Eject the card and boot it.' % new_mib)


if __name__ == '__main__':
    main()
