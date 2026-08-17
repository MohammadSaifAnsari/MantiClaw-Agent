# email-automation

Compose, send, and search emails using Gmail or other email apps.

- Send an email to john@example.com with subject "Meeting" and body "Let's meet at 3pm"
- Search my Gmail for emails from "boss" in the last week
- Forward the latest email from Amazon to my work email

## Usage
`skill:email-automation(<action>:<args>)`

Actions:
- `send:<to>:<subject>:<body>` — compose and send an email
- `search:<query>` — search inbox
- `forward:<query>:<to>` — forward matching email

## Behavior
1. launch("com.google.android.gm") or configured email app
2. Tap compose button (accessibility: "Compose" or view ID)
3. Fill To, Subject, Body fields via type()
4. Tap Send button
5. For search: tap search icon, type query, read results

## Loop budget
- Up to 10 steps
- Fall back to vision if compose button not found via accessibility

## Notes
- Common packages: Gmail=com.google.android.gm, Samsung Email=com.samsung.android.email.provider, Outlook=com.microsoft.office.outlook
- Always confirm before sending sensitive emails

</parameter>
</invoke>