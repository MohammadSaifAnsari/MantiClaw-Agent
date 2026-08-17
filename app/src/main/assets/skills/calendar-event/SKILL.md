# calendar-event

Create, read, or manage calendar events using Google Calendar.

- Create a meeting tomorrow at 2pm called "Team sync"
- What events do I have today?
- Add a reminder for Friday dentist appointment

## Usage
`skill:calendar-event(<action>:<details>)`

Actions: create, read, delete. Details vary by action.

## Behavior
1. Launch Google Calendar (com.google.android.calendar)
2. For create: tap the "+" or create button, fill in title/date/time, save
3. For read: observe the current view and extract event information
4. For delete: find the event, tap it, tap delete/trash icon

## Loop budget
- Up to 10 steps
- Use wait_for_element after navigation steps

## Notes
- Google Calendar package: com.google.android.calendar
- Date/time entry may require typing in specific formats
- Recurring events have additional options
- The create button is usually a floating "+" FAB