# Changelog

All notable user-visible changes. Format: [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
versions: [SemVer](https://semver.org). Add entries under **Unreleased** as you go;
`scripts/release.sh` turns that section into the release notes.

## [Unreleased]

### Fixed
- YouTube: downloads no longer fail with "Server returned HTTP 403". YouTube now cuts off most plain video files after
  the first megabyte, so the app uses the video's HLS stream (same quality, up to 1080p H.264) and joins its parts.
- Threads: posts that quote another post now download the quoted video or images
  (they used to fail with "this post has no images or videos").
- Threads: links to a repost now download the original post (they used to fail with "couldn't read this post").
- Threads and Instagram: a video whose file is missing from the page is reported as an error instead of saving its cover image.
- Threads: links with an encoded `@` (`%40`), without `@`, or starting with `http://` work.
- Two links pasted right behind each other are no longer read as one broken link.
- One failing item no longer discards the whole post: the other items are saved and the result says how many are missing and why.
- A file that is already downloading survives about 2.5 minutes without a connection (was about 23 seconds), for example when switching from Wi-Fi to mobile data.
- A server that stops supporting partial downloads midway, or answers with an error page, no longer breaks or fakes a download.
- Running out of space or a deleted download folder is reported with a clear message instead of trying the remaining items; temporary files left by a killed app are removed.
- Connection errors are shown in your language instead of raw system text.
- Threads: text posts that show a shared Instagram reel or post inline now download that video or image
  (they used to fail with "this post has no images or videos").
- Video thumbnails in the gallery no longer show up black for videos that fade in from black.

### Changed
- Smoother gallery: thumbnails already loaded appear at once, and deleting a file no longer blocks the screen.
- Sharing a link while notifications are off now says to open the app for the result.
- Renamed to **Universal Video Downloader** with a new app id `io.github.kevin77688.uvd`
  (installs alongside the old "Threads Downloader"; pick the download folder again on first run).
- Default download folder is now `Internal storage/UniversalDownloader`.
- File names start with the platform: `threads_20261124_153012.jpg`. Old un-prefixed files are still recognized as Threads.

### Added
- **X (Twitter)** support (x.com and twitter.com posts): videos in the best MP4 quality, GIFs (saved as MP4) and
  original-size photos, including posts with several items. Public posts only; age-restricted ones need a login.
- **YouTube** support (videos, Shorts, youtu.be, YouTube Music links): best H.264 video plus original audio, merged into one MP4.
- **Bilibili** support (bilibili.com videos incl. multi-part `?p=`, b23.tv short links): video plus audio merged into one MP4.
- Faster downloads: files are split into small parts shared by all connections (no idle connections near the end),
  video and audio download at the same time, and multi-item posts download several items at once.
  Default connections raised from 4 to 8.
- **Instagram** support (posts, reels, carousels): original-size images and videos.
- **Facebook** support (videos and reels).
- A delete button on every gallery item (long-press still works too).
- Gallery filter per platform (with counts), sorting by newest / oldest / platform, and a platform badge on each item.
- Traditional Chinese (繁體中文) UI.
- The download screen shows which platform a pasted link belongs to.

## [1.0.0] - 2026-11-20

### Added
- Threads Downloader: download images, videos and carousels from public Threads posts via the share sheet,
  clipboard detection or paste; segmented downloads with resume; gallery; light/dark theme.
