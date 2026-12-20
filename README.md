# Android 17 (Google GSI) for the Radxa Cubie A7Z

Build a bootable SD-card image that runs **Google's Android 17 GMS GSI** (with Play Store and Google sign-in) on the **Radxa Cubie A7Z** (Allwinner A733). It uses the kernel, bootloader and vendor files from Radxa's Android 13 image.

This repository holds **no Google or Radxa files**. It holds only:

- the build script;
- small binary patches (`patches/*.xorpatch`), which apply only to the exact original files;
- a checksum list.

You download the two original images yourself, and the script turns them into one `.img` file that you flash with balenaEtcher, Rufus or `dd`.

## What works

| | |
|---|---|
| Boot to the Android 17 home screen from the SD card | yes |
| HDMI video | yes |
| Wi-Fi | yes |
| Bluetooth, including A2DP audio to a speaker | yes |
| Google sign-in, Play Store, WebView | yes |
| 16 GiB system partition | yes |
| Audio output default | HDMI (the board has no speaker) |

## Known limits

- **Not an official build.** It is signed with your own AVB key, and it has no OTA updates.
- **WebView on first boot.** Google's WebView stub can't unpack itself on this vendor, so about 20 s after the first boot, a one-time job installs WebView from `/system` as a 64-bit app. Wait half a minute before signing in to Google.
- **No speaker.** Without a Bluetooth speaker, the sound goes to HDMI.
- **Two Android ABIs.** The vendor lists 32-bit ABIs too, and they must stay: removing them makes `zygote_secondary` crash in a boot loop.

## What it changes

The patches make these changes to Google's GSI and Radxa's vendor partition. Everything else is byte-for-byte the original.

**System (GSI)**
- Grown to 16 GiB.
- Init scripts for this board.
- The WebView first-boot fix.
- Re-signed hashtree.

**Vendor (Radxa)**
- `audio_policy_configuration.xml`:
  - The Allwinner DSP entries that Android 17 rejects are removed.
  - The non-existent speaker is removed.
  - HDMI is the default output.
- Re-signed hashtree.

**Disk**
- Radxa's partition table with a 20 GiB `super` partition.
- `userdata` is last on the card.

## 1. Get the two inputs

| File | Where | sha256 |
|---|---|---|
| `a733_android13_radxa_a7z_20250917_uart0.img` | Radxa Cubie A7Z downloads (Android 13 image), see [docs.radxa.com](https://docs.radxa.com) | `5b6b3c77a80d43e200e1c8ec3a9e837dbe682df91faecd242b91c6ea3d0319a5` |
| `gsi_gms_arm64-exp-CP4A.261205.010-16984108-9f271aa6.zip` | Google's GSI releases (Android 17, arm64, GMS), see [developer.android.com/topic/generic-system-image/releases](https://developer.android.com/topic/generic-system-image/releases) | `9f271aa6c28a52dcf7a47508a00edfe7cd14af0e6d4a84200f2c7140194d8c39` |

If Radxa's image comes compressed, unpack it first. The script needs these exact files: the patches don't fit any other version.

## 2. Build (Linux or WSL)

You need:
- Python 3 with `cryptography` (`sudo apt install python3-cryptography`);
- about 80 GB of free disk space.

```sh
git clone https://github.com/nayim12/a7z-android17
cd a7z-android17
python3 tools/build_image.py \
  --radxa ~/Downloads/a733_android13_radxa_a7z_20250917_uart0.img \
  --gsi   ~/Downloads/gsi_gms_arm64-exp-CP4A.261205.010-16984108-9f271aa6.zip \
  --key   ~/a7z_avb_key.pem \
  --work  ~/a7z-work \
  --out   ~/a7z-android17.img
```

What the options do:
- `--key`: your AVB signing key, RSA 2048, PEM. If the file doesn't exist, the script creates it. Keep it private, and use the same key for later builds.
- `--userdata-gib N`: the size of the data partition (default 6). The default image is about 27 GiB, so it fits a 32 GB card. On a 64 GB card, use for example `--userdata-gib 35`.

The script checks every input and output against `patches/manifest.json` and stops on any mismatch. It takes 15–30 minutes. Afterwards you can delete the work folder.

On Windows, run it inside WSL (`wsl --install -d Ubuntu`) with the downloads under `/mnt/c/...`.

## 3. Flash

Flash `a7z-android17.img` to a microSD card of 32 GB or larger with balenaEtcher or Rufus (DD mode), or with:

```sh
sudo dd if=a7z-android17.img of=/dev/sdX bs=4M conv=fsync status=progress
```

Put the card in the A7Z and power it on. The first boot takes a few minutes. A USB-UART on UART0 (115200) shows the boot log.

## Repository layout

```
tools/build_image.py   builds the image (unpack, patch, re-sign, lay out the disk)
tools/imagewty.py      reads Allwinner IMAGEWTY (.img) firmware packages
tools/xorpatch.py      block patch format: copy-block / zero / new-metadata / XOR-edit records,
                       checked by sha256 on both ends; holds no data from the original images
patches/               the patches and manifest.json (checksums and layout)
```

## Credits and licences

- **Android GSI:** © Google, under Google's terms. Download it from Google.
- **Android 13 image, kernel, bootloader and vendor files:** © Radxa / Allwinner. Download them from Radxa.
- **This repository's scripts:** MIT licence (see `LICENSE`). The patches contain only the differences made by this project.

Use at your own risk. Flashing erases the card.
