#!/usr/bin/env bash
# System packages required to build Spool desktop and run tests on Ubuntu runners.
set -euo pipefail

sudo apt-get update
sudo apt-get install -y \
  libwebkit2gtk-4.1-dev \
  libgtk-3-dev \
  libayatana-appindicator3-dev \
  librsvg2-dev \
  libssl-dev \
  patchelf \
  pkg-config \
  ffmpeg
