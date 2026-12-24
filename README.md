<p align="center"><img src="assets/readme-banner.png" alt="CinemaEngine" width="720"></p>

<p align="center"><b>Your films. Your server. Your cinema.</b><br>A home-cinema player for Fire TV, built around its own playback engine: it plays the original file from your Plex server and sends the original Dolby or DTS sound to your AV receiver.</p>

<p align="center"><a href="https://github.com/tjsDangermouse/cinemaengine/releases/latest"><b>Download the latest release</b></a></p>

<p align="center"><sub>This software uses code of <a href="https://ffmpeg.org">FFmpeg</a> licensed under the <a href="LICENSES/LGPL-2.1.txt">LGPLv2.1</a>. Its source can be downloaded <a href="https://github.com/tjsDangermouse/cinemaengine/releases/latest/download/CinemaEngine-ffmpeg-source.tar">here</a>.</sub></p>

![Home screen](docs/screenshots/home.jpg)

CinemaEngine plays the films on your **Plex** server with no transcoding: it always plays the original file. It is designed to deliver the original Dolby or DTS bitstream to your receiver, including Dolby TrueHD with Atmos and DTS-HD Master Audio, and it plays Dolby Vision and HDR10.

## Why CinemaEngine?

On a Fire TV Stick, the soundtrack you hear is often not the one in your film. Most apps, including the official Plex app, hand the audio to Fire OS, and Fire OS changes it on the way out: Dolby Digital and Dolby Digital Plus are decoded and sent on as PCM or repackaged as Dolby MAT, and DTS-HD Master Audio is cut down to its basic DTS core. You still hear sound, but your receiver no longer gets the original. Its display shows "PCM" or "Multi Ch In" instead of Dolby or DTS, and it never sees the lossless DTS-HD track at all.

CinemaEngine was made to stop that. It wraps the original audio in the standard HDMI format for compressed sound itself, so Fire OS passes it through untouched, and your receiver decodes it exactly as it would from a Blu-ray player. The same care goes into the picture: the server is never asked for a transcoded or lower-resolution copy, and Dolby Vision and HDR10 films play in Dolby Vision and HDR10.

## Screenshots

| Film page | Library | Player |
|---|---|---|
| ![Film page](docs/screenshots/film-page.jpg) | ![Library](docs/screenshots/library.jpg) | ![Player](docs/screenshots/player.jpg) |
| Backdrop, title logo, ratings, picture and sound tags, cast | Your Plex movies and TV shows, with watched marks | A minimal overlay, with audio, subtitle and info panels |

## Features

- **Original Dolby and DTS bitstream passthrough**, including lossless Dolby TrueHD (with Atmos) and DTS-HD Master Audio. Dolby Digital, Dolby Digital Plus, TrueHD Atmos and DTS-HD Master Audio are confirmed on our test receiver; [other formats](#known-limitations) still need testing. AAC and similar soundtracks are decoded and sent as PCM.
- **Dolby Vision and HDR10**. Profile 7 films from 4K Blu-ray play as Dolby Vision Profile 8.1 where needed, without the extra enhancement layer.
- **Automatic frame-rate matching**: the TV switches to the film's own frame rate, for smooth motion.
- **Your Plex library**: Continue Watching, Recently Added, movies, TV shows, collections and search, with posters, cast and ratings. Sign in with a code, with no password typed on the TV. Your progress and watched status stay in sync with Plex.
- **TV series**: an Up next card at the end credits, then the next episode plays.
- **Subtitles**, including Blu-ray picture subtitles and separate subtitle files on Plex.
- **Chapters, quick seeking, audio and subtitle track choice**, and an audio delay setting if the sound is out of step with the picture.
- Also plays from DLNA/UPnP media servers.

## Requirements

- **An Amazon Fire TV Stick 4K Plus.** It is the only device CinemaEngine has been tested on. Other Fire TV and Android TV devices may work, but no promises.
- **A Plex Media Server on your home network** (or a DLNA/UPnP server). Films stored on the Fire TV itself or on a USB drive aren't supported.
- **An AV receiver** to get the full surround sound.
- **A fast home network.** A 4K Blu-ray copy needs a steady 60-100 Mb/s. Use wired Ethernet (with an adapter) or strong 5 GHz Wi-Fi.

Because CinemaEngine never transcodes, a film in a format the Fire TV can't play won't play. The app tells you why.

## Installing on a Fire TV

CinemaEngine isn't in the Amazon Appstore, so you install it yourself ("sideloading").

1. **Turn on Developer Options**: on the Fire TV go to **Settings > My Fire TV > About** and select the device name 7 times.
2. **Install the Downloader app** from the Amazon Appstore (search for "Downloader").
3. **Allow it to install apps**: **Settings > My Fire TV > Developer Options > Install unknown apps**, and turn on **Downloader**.
4. **Download CinemaEngine**: open Downloader and enter this address:

   ```
   https://github.com/tjsDangermouse/cinemaengine/releases/latest/download/CinemaEngine.apk
   ```

   Then choose **Install**. You can delete the downloaded file afterwards.
5. **Optional**: to put the app on your home screen, find CinemaEngine under **Apps**, press the remote's Menu button and add it to your favourites.

To update, do step 4 again with the same address. Your sign-in and settings are kept.


## First-time setup

1. **Fire TV sound setting**: **Settings > Display & Sounds > Audio > Surround Sound**: choose **Best Available**. Without it, Fire OS may decode the sound itself.
2. **Sign in to Plex**: open CinemaEngine and choose **Sign in to Plex**. On a phone or computer, go to **plex.tv/link** and enter the code shown on the TV. CinemaEngine then finds your servers and opens Home.
   If your server isn't found, add it by its address in **Settings**.

**Settings** has the playback options: frame-rate matching, resolution matching and audio delay.

## Is the sound reaching my receiver untouched?

Look at your receiver's display while a film plays. It should show the film's own format, such as **Dolby Atmos**, **TrueHD** or **DTS-HD MSTR**. If it shows "PCM" or "Multi Ch In", check the Surround Sound setting above.

## Known limitations

- Tested on one Fire TV, one receiver and one TV so far. Other setups may behave differently.
- DTS:X, Dolby Digital Plus with Atmos, basic DTS and TrueHD without Atmos are sent the same way as the confirmed formats, but haven't yet been checked on a receiver.
- Some 4K Blu-ray copies carry an extra Dolby Vision layer that the Fire TV can't use. They still play in Dolby Vision or HDR10, without that layer.
- A Plex server that can only be reached through Plex's Relay (a slow fallback connection) isn't supported.
- Plex music and photo libraries aren't supported.
- Subtitles are shown in a plain style: italic and bold are kept, but fancy colours and fonts are not.

## Privacy

CinemaEngine has no account of its own, no tracking and no adverts. It talks only to Plex (to sign you in and find your servers) and to your own servers. Your Plex sign-in is stored encrypted on the Fire TV. It shows in your Plex account under **Authorized Devices** as "CinemaEngine", where you can remove it at any time.

## Licences and credits

CinemaEngine is free software under the [MIT licence](LICENSE).

CinemaEngine uses [FFmpeg](https://ffmpeg.org) (LGPL v2.1, dynamically linked, built without GPL or non-free parts), [AndroidX Media3 ExoPlayer](https://github.com/androidx/media) and Jetpack Compose (Apache 2.0), and the Poppins font (SIL Open Font License). Details, source links and the full licence texts are in [LICENSES/THIRD_PARTY.md](LICENSES/THIRD_PARTY.md).

CinemaEngine is an independent project, not affiliated with or endorsed by Plex, Amazon, Dolby, DTS or any film studio. Plex is a trademark of Plex, Inc. Dolby, Dolby Vision, Dolby Atmos and Dolby TrueHD are trademarks of Dolby Laboratories. DTS and DTS-HD are trademarks of DTS, Inc. Film posters and artwork in the screenshots belong to their respective owners and are shown only to illustrate the app.

*Developers: see [docs/BUILDING.md](docs/BUILDING.md) to build the app yourself.*
