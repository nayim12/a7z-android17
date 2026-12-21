# Android 17 (Google GSI) for the Radxa Cubie A7Z

Build a bootable SD-card image that runs **Google's Android 17 GMS GSI** (with Play Store and Google sign-in) on the **Radxa Cubie A7Z** (Allwinner A733). It uses the kernel, bootloader and vendor files from Radxa's Android 13 image.

This repository holds **no Google or Radxa files**. It holds only:

- the build script;
- small binary patches (`patches/*.xorpatch`), which apply only to the exact original files;
- a checksum list.
ready make
https://drive.google.com/file/d/1OF1P7_fUA_-kkI6XuyPBM6uJfB9I0dwv/view?usp=drive_link
or
You download the two original images yourself, and the script turns them into one `.img` file that you flash with balenaEtcher, Rufus or `dd`.

## What works

| | |
|---|---|
| Boot to the Android 17 home screen from the SD card | yes |
| HDMI video | yes |
| Wi-Fi | yes |
| Bluetooth, including A2DP audio to a speaker | yes |
| Google sign-in, Play Store, WebView | yes |
| 6 GiB system partition (3.7 GiB used), data partition fills the card | yes |
| Audio output default | HDMI (the board has no speaker) |
| HDMI resolution up to the monitor's own mode (e.g. 2560x1440), picked automatically at boot | yes |
| A7Z Controls app: volume and resolution tiles, HDMI resolution screen, A7Z Clock | yes, preinstalled |
| CPU overclock (optional, off by default): small cores up to 2106 MHz, big cores up to 2418 MHz, all at 1.15 V or less | yes, from A7Z Clock |
| First boot: setup screen skipped, Wi-Fi driver restart handled | automatic |

## Known limits

- **Not an official build.** It is signed with your own AVB key, and it has no OTA updates.
- **WebView on first boot.** Google's WebView stub can't unpack itself on this vendor, so about 20 s after the first boot, a one-time job installs WebView from `/system` as a 64-bit app. Wait half a minute before signing in to Google.
- **No speaker.** Without a Bluetooth speaker, the sound goes to HDMI.
- **Two Android ABIs.** The vendor lists 32-bit ABIs too, and they must stay: removing them makes `zygote_secondary` crash in a boot loop.
- **First boot restarts once.** On a fresh card, the Wi-Fi base driver doesn't load during the long first boot. The board service notices this a minute after the home screen and restarts the board once; Wi-Fi works from then on.
- **No Google setup wizard.** Its "Protect your phone" screen can't be passed on this build, so the board service marks setup as done. Add your Google account afterwards in Settings → Accounts.
- **Overclocking is at your own risk.** Every chip is different. On the test board, small cores above 2002 MHz and big cores at 2418 MHz with everything loaded gave wrong results; small 2002 / big 2392 MHz passed. Always run the stability test in A7Z Clock after raising a limit, and use a heatsink: under full load the chip reaches about 88 °C.

## What it changes

The patches make these changes to Google's GSI and Radxa's vendor partition. Everything else is byte-for-byte the original.

**System (GSI)**
- Resized to 6 GiB.
- Init scripts for this board.
- The WebView first-boot fix.
- Re-signed hashtree.

- `heapprofd.rc` stays Google's; a new `/system/etc/init/a7z.rc` holds the board service (source: `board/a7z.rc`). It runs as the shell user and talks to the app through the log (tag `A7ZHDMI`).
- The A7Z Controls app in `/system/app/A7zControls` (source: `apps/a7z-controls`).
- Two SELinux policy lines, each replacing an x86-only line: the shell may list the HDMI modes from the display composer, and init may write the CPU speed limits.
- An init rule that unlocks the extra CPU speed steps when the app sets a limit.

**Boot (Radxa kernel and device tree)**
- Kernel: the big-core clock driver may go up to 2418 MHz (three values in the built-in `ccu-sun60iw2-cpupll` driver).
- `vendor_boot` device tree: extra CPU speed steps, marked "turbo", so they stay locked until A7Z Clock sets a limit. Small cores: 1846–2106 MHz. Big cores: 2054–2418 MHz. All at 1.15 V or less.
- `vbmeta_a`: the new boot and vendor_boot hashes, signed with your key.

**Vendor (Radxa)**
- `audio_policy_configuration.xml`:
  - The Allwinner DSP entries that Android 17 rejects are removed.
  - The non-existent speaker is removed.
  - HDMI is the default output.
- Re-signed hashtree.

**Disk**
- Radxa's partition table with a 7.2 GiB `super` partition (Radxa's vendor files, then the system).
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
- about 30 GB of free disk space.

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
- `--userdata-mib N`: the size of the data partition inside the image (default 100). Keep the default and grow it on the card after flashing (step 4); the image is then about 7.9 GiB.

The script checks every input and output against `patches/manifest.json` and stops on any mismatch. It takes 15–30 minutes. Afterwards you can delete the work folder.

On Windows, run it inside WSL (`wsl --install -d Ubuntu`) with the downloads under `/mnt/c/...`.

## 3. Flash

Flash `a7z-android17.img` to a microSD card of 16 GB or larger with balenaEtcher or Rufus (DD mode), or with:

```sh
sudo dd if=a7z-android17.img of=/dev/sdX bs=4M conv=fsync status=progress
```

Don't boot it yet.

## 4. Grow the data partition (required)

The image has only a 100 MB data partition, which is too small for Android. Before the first boot, stretch it to fill the card (Linux, WSL with the card attached, or another Linux board):

```sh
lsblk                                            # find the card, e.g. /dev/sdX
sudo python3 tools/grow_userdata.py /dev/sdX --dry-run
sudo python3 tools/grow_userdata.py /dev/sdX
```

It only moves the end of the data partition and the backup partition table to the end of the card. It refuses cards that don't carry this image. Android formats the data partition at its full size on the first boot, so run this before that boot: afterwards it no longer helps.

Then put the card in the A7Z and power it on. The first boot takes a few minutes. About a minute after the home screen appears, WebView is set up and Google sign-in works. A USB-UART on UART0 (115200) shows the boot log.

### Or: flash with PhoenixCard (Windows)

`tools/make_phoenixcard.py` turns the built image into an Allwinner firmware package for PhoenixCard. Data partition included, PhoenixCard makes it fill the card, so step 4 isn't needed:

```sh
python3 tools/make_phoenixcard.py --radxa ~/Downloads/a733_android13_radxa_a7z_20250917_uart0.img \
    --image ~/a7z-android17.img --out ~/a7z-android17-phoenixcard.img
```

In PhoenixCard 4.3, choose "Startup" mode. If PhoenixCard crashes while formatting, first give the card one normal exFAT volume (for example with Windows Disk Management) and try again. The burn takes about 6 minutes.

## A7Z Controls app

Preinstalled. It adds:
- **Volume tile** and **Resolution tile** for the quick-settings panel. Add them with the pencil button in the panel.
- **HDMI resolution**: every drawing size up to the monitor's own mode, with its refresh rates. After a change the board restarts; if you don't press Keep within 45 s, the old size comes back. At boot the size follows a newly connected monitor.
- **A7Z Clock**: temperature gauge with history, live load for each of the 8 cores, the speed of both core groups, three editable profiles (Max 2106/2418, Stock 1794/2002, Balanced 2002/2392 MHz) and a 2- or 10-minute stability test. A wrong result lowers that core group by one step; a crash during the test lowers both. The chosen limits are kept and set again at every start.

Build it yourself with `apps/a7z-controls/build.sh` (Ubuntu/WSL: `aapt`, `dalvik-exchange`, `apksigner`, `zipalign`, `android-sdk-platform-23`, a JDK). The preinstalled copy is signed with the author's key, so to replace it with your own build, first uninstall the update or build your own image.

## Repository layout

```
tools/build_image.py   builds the image (unpack, patch, re-sign, lay out the disk)
tools/grow_userdata.py grows the data partition to fill the card after flashing
tools/imagewty.py      reads Allwinner IMAGEWTY (.img) firmware packages
tools/xorpatch.py      block patch format: copy-block / zero / new-metadata / XOR-edit records,
                       checked by sha256 on both ends; holds no data from the original images
tools/make_phoenixcard.py turns the image into a PhoenixCard firmware package
patches/               the patches and manifest.json (checksums and layout)
board/a7z.rc           the board service as it is in /system/etc/init (readable copy)
apps/a7z-controls/     source of the preinstalled A7Z Controls app
```

## Credits and licences

- **Android GSI:** © Google, under Google's terms. Download it from Google.
- **Android 13 image, kernel, bootloader and vendor files:** © Radxa / Allwinner. Download them from Radxa.
- **This repository's scripts:** MIT licence (see `LICENSE`). The patches contain only the differences made by this project.

Use at your own risk. Flashing erases the card.
