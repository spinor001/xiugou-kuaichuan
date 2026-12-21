"""Resolve X posts to the highest resolution combined MP4, then use aria2."""
import os
import sys

import yt_dlp

if __name__ == "__main__":
    source, *args = sys.argv[1:]
    with yt_dlp.YoutubeDL(dict(ignoreconfig=True, noplaylist=True,
                               format="best[protocol=https][ext=mp4]", quiet=True)) as ydl:
        info = ydl.extract_info(source, download=False)
    name = "X-" + str(int(info["id"])) + ".mp4"
    print("TRANSFER", info.get("width"), info.get("height"), flush=True)
    os.execv(args[0], [*args, "-o", name, "--", info["url"]])
