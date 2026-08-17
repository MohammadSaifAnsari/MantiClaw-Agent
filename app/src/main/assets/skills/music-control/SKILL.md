# music-control

Control music playback on Spotify, YouTube Music, or other music apps.

- Play lo-fi beats on Spotify
- Pause the music
- Skip to next song
- Search for "Bohemian Rhapsody" on YouTube Music

## Usage
`skill:music-control(<action>:<query>)`

Actions: play, pause, skip, previous, search. Query is optional for play/search.

## Behavior
1. Launch the music app if not already open
2. For play/search: tap the search bar, type the query, select the result, tap play
3. For pause/skip/previous: tap the corresponding media control button
4. Verify playback state changed

## Loop budget
- Up to 10 steps
- Media controls may be in notification shade — use tap_element_visual if a11y tree is empty

## Notes
- Spotify: com.spotify.music, YouTube Music: com.google.android.apps.youtube.music
- Some apps require premium for certain features
- Media control buttons often have content descriptions like "Play", "Pause", "Next"