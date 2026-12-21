# Recording the Sky Agent demo

The README has a **Demo** placeholder waiting for one 15–25 second clip. Nothing on this page is recorded yet — this is the short recipe to make it.

## What the clip should show (15–25 s, one take if possible)

1. Open Sky Agent and tap **Start** (accept screen sharing) → edge glow appears.
2. Give one natural voice command, for example:
   - *"Open YouTube and play the first lofi video."*
   - *"Turn on dark mode in Settings."*
   - *"Open the clock and set a timer for 5 minutes."*
3. Show the cursor / highlight tapping and scrolling to finish the task, with subtitles answering.

One clean "wow" moment beats a feature tour. Record **two** clips if you can: one for README/X (≤ 25 s) and one vertical 9:16 cut for Reddit/Shorts.

## How to record on the phone

1. Swipe down the quick settings → **Screen recorder** → turn on **Microphone** so the voice command is audible.
2. Start recording, run the scenario above, then stop. The MP4 lands in your gallery.
3. Copy the MP4 to this project (for example `downloads/demo/`).

## Turn it into a README GIF

With `ffmpeg` installed, from the repository root:

```bash
./scripts/make-demo-gif.sh path/to/recording.mp4 docs/assets/demo.gif
```

The script trims to 15 seconds (edit `MAX_SECONDS` to change), scales the width to 600 px, runs at 12 fps and uses a 128-color palette — that lands around 1–3 MB, well under GitHub's 5 MB inline-GIF limit.

Then replace the Demo blockquote in `README.md` (English and Korean) with:

```markdown
<img src="docs/assets/demo.gif" alt="Sky Agent: open the app, give a command, and watch it tap and scroll" width="420">
```

## Using the MP4 directly

If you prefer crisp video over a GIF, drag the MP4 into any GitHub issue or discussion comment, copy the generated `https://user-images.githubusercontent.com/...` URL, and embed it in the README with `<video>` — GitHub plays it inline.
