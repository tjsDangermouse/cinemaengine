#!/usr/bin/env bash
# Builds a test library of real films with real artwork for tools/mock_plex_server.py, from the
# Blender Foundation's open movies (Creative Commons Attribution; see ATTRIBUTION.txt in the output).
#
#   tools/fetch_sample_media.sh test-media/library       (about 1.7 GB downloaded once, into test-media/download)
#   tools/mock_plex_server.py test-media/library
#
# Each film becomes <name>.mkv (streams copied, never re-encoded; a separate 5.1 Dolby Digital
# soundtrack is added as a second audio track where Blender publishes one), plus <name>.json
# (title, year, summary...), <name>-poster.jpg (the film's poster from Wikimedia Commons) and
# <name>-fanart.jpg (a frame from the film). test-media/ is git-ignored.
set -euo pipefail
OUT="${1:?output directory, e.g. test-media/library}"
DL="${DOWNLOAD_DIR:-$(dirname "$OUT")/download}"
mkdir -p "$OUT" "$DL"
command -v ffmpeg >/dev/null || { echo "ffmpeg not found" >&2; exit 1; }
UA="CinemaEngine-test-media/1.0 (test fixture script)"

fetch() { # url file
  [ -s "$DL/$2" ] && return 0
  echo "downloading $2"
  curl -sSL --retry 3 -A "$UA" -o "$DL/$2.part" "$1" && mv "$DL/$2.part" "$DL/$2"
}
unzip_one() { # zip file-inside
  [ -s "$DL/$2" ] || unzip -o -q "$DL/$1" -d "$DL"
}

fetch https://download.blender.org/demo/movies/ToS/tears_of_steel_720p.mov tears_of_steel_720p.mov
fetch "https://download.blender.org/demo/movies/ToS/Surround-TOS_DVDSURROUND-Dolby%205.1.ac3" tos_surround.ac3
fetch https://download.blender.org/ED/elephantsdream-720-h264-st-aac.mov elephantsdream-720-h264-st-aac.mov
fetch https://download.blender.org/ED/ED-ME-5.1-DVD.ac3 ed_surround.ac3
fetch https://download.blender.org/peach/bigbuckbunny_movies/big_buck_bunny_720p_h264.mov.zip big_buck_bunny_720p_h264.mov.zip
fetch https://download.blender.org/durian/movies/Sintel.2010.720p.mkv.zip Sintel.2010.720p.mkv.zip
fetch https://upload.wikimedia.org/wikipedia/commons/7/70/Tos-poster.png poster-tos.png
fetch https://upload.wikimedia.org/wikipedia/commons/0/0c/ElephantsDreamPoster.jpg poster-ed.jpg
fetch https://upload.wikimedia.org/wikipedia/commons/c/c5/Big_buck_bunny_poster_big.jpg poster-bbb.jpg
fetch https://upload.wikimedia.org/wikipedia/commons/8/8f/Sintel_poster.jpg poster-sintel.jpg
unzip_one big_buck_bunny_720p_h264.mov.zip big_buck_bunny_720p_h264.mov
unzip_one Sintel.2010.720p.mkv.zip Sintel.2010.720p.mkv

ff() { ffmpeg -hide_banner -loglevel error -y "$@"; }

# Video is always copied. The default audio track is AAC (the emulator can only play AAC/PCM:
# Dolby and DTS need the Fire TV's HDMI passthrough); the film's surround track follows it.
mux() { # name video-source [separate-surround.ac3]
  local name=$1 src=$2 ac3=${3:-}
  [ -s "$OUT/$name.mkv" ] && return 0
  echo "muxing $name.mkv"
  local acodec
  acodec=$(ffprobe -v error -select_streams a:0 -show_entries stream=codec_name -of csv=p=0 "$DL/$src")
  local stereo=(-c:a:0 copy)
  [ "$acodec" = aac ] || stereo=(-c:a:0 aac -b:a:0 192k -ac:a:0 2)
  if [ -n "$ac3" ]; then
    ff -i "$DL/$src" -i "$DL/$ac3" -map 0:v:0 -map 0:a:0 -map 1:a:0 -c copy "${stereo[@]}" \
      -metadata:s:a:0 language=eng -metadata:s:a:0 title="Stereo" \
      -metadata:s:a:1 language=eng -metadata:s:a:1 title="Surround 5.1" -disposition:a:0 default -disposition:a:1 0 \
      "$OUT/$name.mkv"
  elif [ "$acodec" = aac ]; then
    ff -i "$DL/$src" -map 0:v -map 0:a -map "0:s?" -c copy "$OUT/$name.mkv"
  else
    # Only a Dolby/DTS track: add an AAC stereo downmix first, then the original surround track.
    ff -i "$DL/$src" -map 0:v:0 -map 0:a:0 -map 0:a:0 -map "0:s?" -c copy "${stereo[@]}" \
      -metadata:s:a:0 language=eng -metadata:s:a:0 title="Stereo" -metadata:s:a:1 title="Surround 5.1" \
      -disposition:a:0 default -disposition:a:1 0 "$OUT/$name.mkv"
  fi
}
art() { # name poster-file backdrop-seconds
  local name=$1
  [ -s "$OUT/$name-poster.jpg" ] || ff -i "$DL/$2" -vf "scale=1000:-2" -q:v 3 "$OUT/$name-poster.jpg"
  [ -s "$OUT/$name-fanart.jpg" ] || ff -ss "$3" -i "$OUT/$name.mkv" -frames:v 1 -vf "scale=1920:-2" -q:v 2 "$OUT/$name-fanart.jpg"
}

mux tears_of_steel tears_of_steel_720p.mov tos_surround.ac3
mux elephants_dream elephantsdream-720-h264-st-aac.mov ed_surround.ac3
mux big_buck_bunny big_buck_bunny_720p_h264.mov
mux sintel Sintel.2010.720p.mkv
art tears_of_steel poster-tos.png "${TOS_FRAME:-00:03:41}"
art elephants_dream poster-ed.jpg "${ED_FRAME:-00:06:40}"
art big_buck_bunny poster-bbb.jpg "${BBB_FRAME:-00:01:17}"
art sintel poster-sintel.jpg "${SINTEL_FRAME:-00:06:52}"

cat > "$OUT/tears_of_steel.json" <<'J'
{"title": "Tears of Steel", "year": 2012, "studio": "Blender Foundation",
 "genres": ["Science Fiction", "Action"], "directors": ["Ian Hubert"], "writers": ["Ian Hubert"],
 "cast": [{"name": "Derek de Lint", "role": "Old Thom"}, {"name": "Sergio Hasselbaink", "role": "Barley"},
          {"name": "Rogier Schippers", "role": "Thom"}, {"name": "Vanja Rukavina", "role": "Celia"}],
 "summary": "In a near-future Amsterdam, a group of warriors and scientists gather at the Oude Kerk to stage a crucial event from the past, in a desperate attempt to rescue the world from destructive robots."}
J
cat > "$OUT/elephants_dream.json" <<'J'
{"title": "Elephants Dream", "year": 2006, "studio": "Blender Foundation",
 "genres": ["Animation", "Science Fiction"], "directors": ["Bassam Kurdali"], "writers": ["Pepijn Zwanenberg"],
 "cast": [{"name": "Tygo Gernandt", "role": "Proog (voice)"}, {"name": "Cas Jansen", "role": "Emo (voice)"}],
 "summary": "Two strange characters explore a capricious and seemingly infinite machine. Proog, the elder, acts as tour guide and protector; Emo, his initially curious companion, grows increasingly sceptical."}
J
cat > "$OUT/big_buck_bunny.json" <<'J'
{"title": "Big Buck Bunny", "year": 2008, "studio": "Blender Foundation",
 "genres": ["Animation", "Comedy"], "directors": ["Sacha Goedegebure"], "writers": ["Sacha Goedegebure"],
 "summary": "A large and lovable rabbit deals with three tiny bullies, led by a flying squirrel, who are determined to spoil his happiness."}
J
cat > "$OUT/sintel.json" <<'J'
{"title": "Sintel", "year": 2010, "studio": "Blender Foundation",
 "genres": ["Animation", "Fantasy"], "directors": ["Colin Levy"], "writers": ["Esther Wouda", "Martin Lodewijk"],
 "cast": [{"name": "Halina Reijn", "role": "Sintel (voice)"}, {"name": "Thom Hoffman", "role": "Shaman (voice)", "photo": false}],
 "summary": "A lonely young woman befriends a baby dragon she calls Scales. When he is taken from her, she sets out on a long and dangerous quest to find him."}
J
cat > "$OUT/ATTRIBUTION.txt" <<'J'
Test films and posters: (c) Blender Foundation, www.blender.org. Creative Commons Attribution
(CC BY 3.0 for Big Buck Bunny, Sintel and Tears of Steel; CC BY 4.0 for the Elephants Dream poster;
Elephants Dream itself CC BY 2.5). Posters from Wikimedia Commons; backdrops are frames from the films.
Streams are copied unchanged into MKV; summaries are written for this test library. Cast headshots,
title logos and ratings are made up by tools/mock_plex_server.py (initials, Poppins, test values).
J
echo "Library ready in $OUT:"
ls -1 "$OUT"
