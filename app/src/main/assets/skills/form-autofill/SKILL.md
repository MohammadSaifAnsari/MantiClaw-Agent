# form-autofill

Auto-populate form fields in the active app from the user's saved profile.

- Fill this registration form for me
- Auto-fill my details on the checkout page
- Populate the signup form with my info

## Usage
`skill:form-autofill()`

No argument — the tool inspects the active app's form fields and fills them from the user profile.

## Behavior
1. Call the auto_fill_form tool
2. It inspects the active app's form fields and auto-populates them with the user's saved profile data
3. Verify the fields were filled; report what was populated

## Loop budget
- Up to 3 steps
- If auto-fill fails (unknown field layout), fall back to manual type actions field by field

## Notes
- Only for the user's OWN profile data — never fill credentials from the vault into other apps
- If a field is skipped, type it manually rather than leaving it empty
- Never submit the form without the user's explicit confirmation