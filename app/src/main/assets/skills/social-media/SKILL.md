# social-media

Automate social media apps: post content, like, comment, follow, share, and navigate profiles.

- Post a photo on Instagram with caption "Golden hour vibes 🌅"
- Like the latest 5 posts on my X/Twitter feed
- Follow @elonmusk on Instagram
- Share this meme to my WhatsApp status
- Comment "Great shot!" on the most recent post of @natgeo

## Usage
`skill:social-media(<platform>:<action>[:<target>])`

The argument format is `<platform>:<action>` with an optional `:<target>`:
- platform: instagram | x | twitter | facebook | whatsapp | telegram | tiktok | linkedin | reddit | snapchat
- action: post | like | comment | follow | share | open_profile | open_feed | send_dm | story
- target: username, URL, caption text, or message content (as needed)

Examples:
- `instagram:post:caption=Golden hour` → create a post
- `x:like:latest=5` → like 5 most recent feed posts
- `instagram:follow:@natgeo` → follow a user
- `whatsapp:send_dm:+911234567890:Hello!` → send a direct message

## Behavior
1. launch(package) — open the social app
2. Navigate to the relevant section (feed, profile, composer, DM thread)
3. Perform the action via accessibility taps
4. Verify success by checking for confirmation toast/UI change
5. Report result

### Platform-specific navigation hints

**Instagram** (com.instagram.android):
- Post: tap "+" button (bottom center) → select photo → "Next" → add caption → "Share"
- Like: tap heart icon below post
- Comment: tap speech bubble icon → type → "Post"
- Follow: navigate to profile → tap "Follow" button
- Story: tap camera icon (top-left) or "Your Story" circle

**X / Twitter** (com.twitter.android):
- Post: tap compose button (bottom-right FAB) → type → "Post"
- Like: tap heart icon below tweet
- Retweet: tap retweet icon → "Retweet"
- Follow: navigate to profile → tap "Follow"

**Facebook** (com.facebook.katana):
- Post: tap "What's on your mind?" → type → "Post"
- Like: tap thumbs-up icon
- Comment: tap comment icon → type → "Post"

**WhatsApp** (com.whatsapp):
- Send message: open chat → type in input field → tap send arrow
- Status: tap "Updates" tab → "Add Status"
- Share to status: from media → share icon → "My Status"

**Telegram** (org.telegram.messenger):
- Send message: open chat → type → send
- Channel post: open channel → compose

**TikTok** (com.zhiliaoapp.musically):
- Post: tap "+" (bottom center) → record/upload → "Next" → "Post"
- Like: tap heart on video
- Comment: tap speech bubble → type → "Post"

**LinkedIn** (com.linkedin.android):
- Post: tap "Start a post" → type → "Post"
- Like: tap "Like" reaction
- Comment: tap "Comment" → type → "Post"

## Loop budget
- Up to 20 steps for complex flows (post with media)
- Up to 10 steps for simple actions (like, follow)
- If a confirmation dialog appears, tap "Confirm"/"OK"/"Post"/"Share"

## Notes
- Always verify the action succeeded before reporting done.
- If login screen appears, report "Login required" and stop.
- For posting media, the photo/video must already be in the gallery.
- Rate-limit awareness: avoid rapid-fire actions (>5 likes/sec) that trigger spam detection.
- Common packages: Instagram=com.instagram.android, X/Twitter=com.twitter.android,
  Facebook=com.facebook.katana, WhatsApp=com.whatsapp, Telegram=org.telegram.messenger,
  TikTok=com.zhiliaoapp.musically, LinkedIn=com.linkedin.android,
  Reddit=com.reddit.frontpage, Snapchat=com.snapchat.android