# 4W7W Recorder

A lightweight Android screen recorder prototype for gameplay.

## Features
- Start Android screen recording through the system MediaProjection consent dialog.
- Persistent foreground notification with a Stop action, so recording can be stopped while inside a game.
- Selectable 720p, 1080p, or 1440p output, 30/60 FPS, and H.264 bitrate presets.
- Optional microphone recording.
- Optional Game-friendly preset (30 FPS / 12 Mbps) to reduce encoder workload.
- Saves MP4 files to Movies/4W7WRecorder.

## Audio note
The microphone switch records sound from the tablet microphone. Capturing internal game audio is not included in this build.

## Build
GitHub Actions builds a debug APK on pushes to the main branch or by manually running the workflow.

## Compatibility
This is an experimental build. Actual supported resolution, frame rate, thermal behavior, and performance depend on the Android device and its hardware encoder. Test the presets on the target tablet before long gameplay sessions.
