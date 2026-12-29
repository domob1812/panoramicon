# Panoramicon

A simple Android app for viewing spherical panoramic images using the
[PanoramaGL library](https://github.com/hannesa2/panoramagl).

[<img src="https://f-droid.org/badge/get-it-on.png"
     alt="Get it on F-Droid"
     height="80">](https://f-droid.org/packages/eu.domob.panoramicon/)

Or download the latest APK from the [Releases Section](https://github.com/domob1812/panoramicon/releases/latest).

## Features

- View 360° spherical panoramic images
- Touch navigation (pan, zoom)
- Gyroscope/accelerometer support for motion-based navigation
- Manual-control mode for frozen view and panning with a level horizon
- Intent handling for opening/sharing images from other apps and the web
- Fullscreen immersive viewing experience

## Usage

### Opening from other apps
The app registers to handle image viewing intents, so you can:
1. Share an image to Panoramicon from any gallery or file manager
2. Choose "Open with Panoramicon" when viewing images
3. Launch directly from file managers that support intent filtering
4. Share a link to a panorama image from the browser or other apps

### Navigation
- **Touch**: Drag to pan around the panorama
- **Pinch**: Zoom in/out
- **Motion**: Tilt your device to look around (if accelerometer is enabled)

### Manual mode
The app supports an optional **manual-control mode**.  The mode can be toggled
with a button in the upper-right corner (hidden in full-screen mode, tap the
screen to show it).  In manual mode, the view is frozen and the sphere
can be rotated by 2D panning, while the horizon stays level with the
real world: the zenith stays up, and panning is clamped just
short of the poles (yaw continues around them).

## Example Images

If you're looking for example panoramic images to use with the app, Wikimedia Commons
has a large collection of freely licensed spherical panoramas available under
Creative Commons licenses. You can browse and download images from:

- [Spherical panoramas category](https://commons.wikimedia.org/wiki/Category:Spherical_panoramas) - A wide collection of panoramas from various contributors
- [Spherical panoramics by Domob](https://commons.wikimedia.org/wiki/Category:Spherical_panoramics_by_Domob) - Panoramas contributed by the app developer

Simply download any equirectangular panorama image and open it with Panoramicon
to explore it in full 360° view.

## Building

This is a standard Android project. To build:

```bash
./gradlew assembleDebug
```

## Dependencies

- PanoramaGL library (via submodule)
- AndroidX libraries
- Kotlin

## Package

- Package name: `eu.domob.panoramicon`
- Requires Android 13+ (API 33+)

## Notes

The app assumes input images are spherical panoramas in
equirectangular projection (360° x 180°). Regular photos may display but
will not look correct in the viewer.
