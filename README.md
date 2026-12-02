# 4W7W Recorder (experimental)

This is an early Android screen-recording prototype for testing on-device. It requests Android MediaProjection permission and records MP4/H.264 at 1080p/60 FPS using MediaRecorder.

## Build
GitHub Actions builds a debug APK on push to `main` or when manually started from Actions.

## Important limitations
- Experimental prototype; not performance-tested on Xiaomi Pad 7.
- Audio capture, configurable settings, thermal adaptation, performance mode, and advanced controls are not implemented yet.
- Android may reject unsupported resolution/frame-rate combinations.
- Screen recording requires the Android system capture permission each session.
