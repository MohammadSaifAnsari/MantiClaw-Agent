# social-media-post

Post text, images, or stories to social media apps (Instagram, X/Twitter, Facebook).

- Post "Good morning!" on Instagram
- Share this photo on X
- Tweet about the weather
- Post a story on Instagram

## Usage
`skill:social-media-post(<platform>:<content>)`

Arguments: `<platform>` is instagram, x, twitter, or facebook. `<content>` is the post text.

## Behavior
1. Launch the target app (com.instagram.android, com.twitter.android, com.facebook.katana)
2. Tap the compose/create/post button (use tap_element or tap_element_visual)
3. Type the content into the text field
4. If an image is requested, tap the gallery/attach button and select a photo
5. Tap the send/post/share button
6. Verify the post was published by checking for success indicators

## Loop budget
- Up to 12 steps
- Use wait_for_element after launch to ensure the app is fully loaded

## Notes
- App must be installed and logged in
- Instagram Stories require tapping the camera icon or swiping right
- X/Twitter compose button is usually a floating "+" or feather icon
- Common packages: Instagram=com.instagram.android, X/Twitter=com.twitter.android, Facebook=com.facebook.katana