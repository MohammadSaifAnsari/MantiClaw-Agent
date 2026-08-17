# phone-call

Make phone calls or read call history.

- Call Mom
- Dial 555-123-4567
- Who called me recently?

## Usage
`skill:phone-call(<action>:<target>)`

Actions: call, history. Target is a contact name or phone number for call.

## Behavior
1. For call: launch the Phone app, tap the dial pad or search, enter contact/number, tap call
2. For history: launch Phone app, navigate to Recents/Call History tab, read entries
3. End calls by tapping the end call button

## Loop budget
- Up to 8 steps
- Use wait_for_element after launching the phone app

## Notes
- Default phone app varies by OEM (com.android.dialer, com.google.android.dialer, com.samsung.android.dialer)
- Contacts search uses the contacts provider — type name in search bar
- Call history shows incoming/outgoing/missed with timestamps
- Requires CALL_PHONE permission