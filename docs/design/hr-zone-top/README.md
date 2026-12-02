# Heart rate at the top in its zone colour; centred tiles

Request (2026-12-02): the heart rate at the top of the workout screen is small and plain; make it
a little bigger and colour it by heart rate zone, like the Karoo's own indoor workout screen. Keep
the red heart. And an option to centre the data in the Lap avg and Target tiles.

Built (`mockup.png` was the approved round; `built/` from the real renderer):

- **Top row**: 44 px instead of 34 (heart and value), shrinking back towards 34 only when two wide
  values don't fit between the gear and the pause button. Workout, gauge and start screens.
- **Heart rate in its zone colour** (Settings › Workout screen › Top row, on by default): the
  number sits on a patch of the Karoo's colour for its zone (rider profile zones; for 5 zones
  `#60EEB2 #00B988 #FFF500 #FB8C65 #D60404`), black, as the Karoo's HR field with Zone Color on and
  our free ride HR tile. The patch is 1.32 × the text size tall, its corners and sides 0.32 ×.
  The heart stays red. No zones, no reading, setting off, or a heart-rate step (power at the
  top): as before, a plain number.
- **Centre labels and numbers** (Settings › Tiles, off by default): the two tiles under the watts
  draw the icons and label as one centred line and the number (with a jump's landing) centred.
  Free ride keeps the Karoo's right alignment (it copies the Karoo's own fields).

`built/robolectric-renders.png`, `built/zones.png`: ExampleScreen drawn by Robolectric's native
graphics (no Karoo fonts there, so Roboto stands in for Relative).
