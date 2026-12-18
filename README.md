# Skullcane HLS Lab: m3u8 test app

A separate app (it installs next to Skullcane and the DASH Lab) for testing HLS (.m3u8) streams, in particular
the ones that answer **403** while others work.

## How to use

1. **Capture link from a page** (best): open the page, let the video play, tap *Captured links*, pick the
   `.m3u8` entry. The Lab copies the link, Referer, user agent, cookies and every header the browser sent
   (including custom tokens set by the page's scripts). The log also shows the key and segment requests the page
   made, and any request the page itself got refused.
2. **Analyze**: shows the master playlist (qualities, codecs, separate audio), the quality playlist (segments,
   container, encryption, hosts) and whether the first segment and the key are accepted.
3. **Find 403 cause**: tests each kind of request separately (playlist, quality playlist, segments at the start,
   middle and end, key, init segment, audio), tries other ways of asking for whichever is refused, then fires
   several segment requests at once to see whether the server limits parallel connections.
4. **Download**: saves the stream (AES-128 supported), joins separate audio, converts to one mp4.
   **Play result** tests it in the app's player.
5. **Share log** or **Copy log** and send it.

The Lab remembers cookies the servers set (like a browser) and says when it does. Secret values are never printed,
only their length.
