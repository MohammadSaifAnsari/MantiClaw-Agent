# capcut-creator

Stage gallery photos by theme for video creation.

- Stage my sunset photos for a video
- Gather travel photos for a CapCut video
- Pick out the best food pictures from my gallery

## Usage
`skill:capcut-creator(<theme>)`

The argument is the theme keyword used to filter the gallery (e.g. "sunset", "travel", "food").

## Behavior
1. Call the gallery_stage_theme tool with the theme keyword
2. It filters the gallery by theme and stages matching photos for video creation, returning the staged photo URIs
3. Report how many photos were staged

## Loop budget
- Up to 3 steps
- One staging call per theme; refine the theme only if zero results

## Notes
- Use gallery_search first if you need to confirm photos exist under the theme
- "Stage" means photos are prepared for a CapCut video timeline, not yet exported
- If the theme returns nothing, try a broader synonym before giving up