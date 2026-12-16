#!/usr/bin/env bash
# Loads the v4l2loopback kernel module for DroidVideo Linux virtual camera.
set -euo pipefail

if ! command -v modprobe >/dev/null 2>&1; then
  echo "modprobe was not found." >&2
  exit 1
fi

if ! modinfo v4l2loopback >/dev/null 2>&1; then
  echo "v4l2loopback kernel module is not installed. Install it first: sudo apt install v4l2loopback-dkms ffmpeg adb (Ubuntu/Debian), sudo pacman -S v4l2loopback-dkms ffmpeg android-tools (Arch), or sudo dnf install v4l2loopback ffmpeg android-tools (Fedora)." >&2
  exit 2
fi

# Check if a virtual video4linux device already exists
for dev in /sys/devices/virtual/video4linux/video*; do
  if [ -e "$dev" ]; then
    echo "v4l2loopback device already active at /dev/$(basename "$dev")."
    exit 0
  fi
done

modprobe v4l2loopback exclusive_caps=1 card_label="DroidVideo Camera" max_buffers=2

# Persist module options so the virtual camera stays available after reboot.
if [ -d /etc/modules-load.d ] && [ -w /etc/modules-load.d ]; then
  printf 'v4l2loopback\n' > /etc/modules-load.d/droidvideo.conf
fi
if [ -d /etc/modprobe.d ] && [ -w /etc/modprobe.d ]; then
  printf 'options v4l2loopback exclusive_caps=1 card_label="DroidVideo Camera" max_buffers=2\n' > /etc/modprobe.d/droidvideo.conf
fi

echo "DroidVideo virtual camera (v4l2loopback) is ready."
