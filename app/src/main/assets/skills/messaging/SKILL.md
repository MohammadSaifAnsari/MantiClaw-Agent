# messaging

Send messages via WhatsApp, Telegram, SMS, or other messaging apps.

- Send "Hey!" to Mom on WhatsApp
- Message John on Telegram saying "Meeting at 3pm"
- Send an SMS to 555-1234

## Usage
`skill:messaging(<platform>:<contact>:<message>)`

Arguments: platform (whatsapp/telegram/sms), contact name or number, message text.

## Behavior
1. Launch the messaging app
2. Tap the search bar or new chat button
3. Type the contact name and select from results
4. Type the message in the input field
5. Tap the send button
6. Verify delivery indicator appears

## Loop budget
- Up to 12 steps
- Use wait_for_element between steps for slow-loading apps

## Notes
- Contact must exist in the app's contact list
- WhatsApp: com.whatsapp, Telegram: org.telegram.messenger
- For SMS, use device_action launch with the default SMS app
- The send button is usually a paper plane or arrow icon