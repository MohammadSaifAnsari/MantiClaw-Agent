# file-manager

Browse, share, and manage files on the device.

- Show my recent downloads
- Share the PDF in Documents
- Find all images in DCIM folder
- Delete old screenshots

## Usage
`skill:file-manager(<action>:<path_or_query>)`

Actions: browse, share, find, delete. Path/query specifies target.

## Behavior
1. Launch Files by Google (com.google.android.apps.nbu.files) or default file manager
2. Navigate to the target directory
3. Perform the requested action (list, share, search, delete)
4. Report results to the user

## Loop budget
- Up to 10 steps
- Use wait_for_element after navigation

## Notes
- Files by Google: com.google.android.apps.nbu.files
- Samsung My Files: com.sec.android.app.myfiles
- Common paths: Downloads, Documents, DCIM, Pictures, Music
- Sharing uses Android's share sheet — tap share icon then select target app
- Deletion should always confirm with the user first